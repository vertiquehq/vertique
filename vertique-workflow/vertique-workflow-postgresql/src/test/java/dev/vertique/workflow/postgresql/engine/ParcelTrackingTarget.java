// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.core.context.DeferredExecutionOrigin;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.TransactionalMessageContext;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.Environment;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.Parcel;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.Receipt;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.Track;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.TransientFault;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * The parcel service of the example application: it records one tracking scan of a parcel per operation and stores the
 * outcome, so that a repeat of the operation returns the stored result instead of scanning twice.
 *
 * <p>A late or forged request must never change a parcel or read its stored result, so the service guards its own
 * effect. Every attempt, including each internal retry, runs the same steps in a fresh transaction:
 *
 * <ol>
 *   <li><b>Authorize the caller.</b> The principal of the security context must be the service identity configured for
 *       the relay, and the deferred origin must be the relay's origin for this exact operation. The request must carry
 *       the typed {@link DispatchDeadline}. Nothing is trusted from headers, from the person who started the call, from
 *       workflow attribution or from a scope label. A missing or incomplete context is denied.
 *   <li><b>Resolve the tenant from the parcel.</b> The parcel is read with {@code FOR UPDATE}, and its stored tenant is
 *       the tenant of the operation. The issuer must be granted the operation for that tenant, and a tenant the
 *       request claims must match it. All of this happens before any stored outcome is read.
 *   <li><b>Deduplicate.</b> Stored outcomes are keyed by the trusted issuer, the authorized tenant, the operation and
 *       the operation id. A repeat returns the stored result and changes nothing.
 *   <li><b>Change atomically.</b> One statement changes the parcel only while it is open and while the database clock,
 *       read by that statement, is before the expiry of the typed bounds. The change and its stored outcome commit
 *       together; otherwise the request is refused and nothing is written.
 * </ol>
 *
 * <p>A refusal is a failed future with one constant message, so that it reveals no tenant, operation id or time. The
 * guard assumes the in-deployment event bus is trusted to carry the context the framework binds, and that the expiry
 * and the database share one clock authority. It guarantees nothing beyond this guarded operation: a call that fails or
 * is refused here may still have effects elsewhere.
 */
final class ParcelTrackingTarget implements Parcel {

    private static final String REFUSED = "The request is refused";

    private static final String SYSTEM_REASON = "system.reason";

    private final Environment environment;

    ParcelTrackingTarget(Environment environment) {
        this.environment = environment;
    }

    @Override
    public Future<Receipt> track(
            Track request, TransactionalMessageContext context, DispatchDeadline deadline, SecurityContext security) {
        // The ambient context is only bound until the first asynchronous step, so read it now.
        DeferredExecutionOrigin origin =
                environment.holder().current(DeferredExecutionOrigin.class).orElse(null);
        return attempt(request, new Caller(origin, security, deadline), 1);
    }

    /** What the request proved about its caller and its bounds, as read from the dispatch context. */
    private record Caller(DeferredExecutionOrigin origin, SecurityContext security, DispatchDeadline deadline) {}

    /**
     * Makes the attempt, and makes another one, from the start, when it failed transiently. Any other failure, such as
     * a database error whose detail could name a key, becomes the same constant refusal.
     */
    private Future<Receipt> attempt(Track request, Caller caller, int attempt) {
        if (!authorized(caller)) return refusal();
        return environment
                .hooks()
                .beforeEffect(request.reference(), attempt)
                .compose(ready ->
                        environment.pool().withTransaction(tx -> apply(tx, request, caller.deadline(), attempt)))
                .recover(failure ->
                        failure instanceof TransientFault && attempt < ParcelDeadlineEffectGraph.MAX_EFFECT_ATTEMPTS
                                ? attempt(request, caller, attempt + 1)
                                : refusal());
    }

    /** Whether the caller is the configured relay identity, for the relay's origin of this operation, with bounds. */
    private boolean authorized(Caller caller) {
        if (caller.deadline() == null || caller.origin() == null || caller.security() == null) return false;
        if (!ParcelDeadlineEffectGraph.ORIGIN_KIND.equals(caller.origin().kind())
                || !environment.operation().equals(caller.origin().reference())) {
            return false;
        }
        var identity = caller.security().identity();
        if (identity == null || identity.subject().isPresent()) return false;
        PrincipalRef actor = identity.actor();
        return actor.type() == PrincipalType.SYSTEM
                && ParcelDeadlineEffectGraph.ISSUER_PRINCIPAL.equals(actor.id())
                && environment.issuer().equals(actor.attributes().get(SYSTEM_REASON));
    }

    private Future<Receipt> apply(SqlConnection tx, Track request, DispatchDeadline deadline, int attempt) {
        return tx.preparedQuery(
                        "SELECT tenant FROM " + ParcelDeadlineEffectGraph.PARCELS + " WHERE reference = $1 FOR UPDATE")
                .execute(Tuple.of(request.reference()))
                .compose(parcels -> {
                    if (!parcels.iterator().hasNext()) return refusal();
                    String tenant = parcels.iterator().next().getString("tenant");
                    String claimed = request.tenant();
                    boolean conflicting = claimed != null && !claimed.isBlank() && !claimed.equals(tenant);
                    if (conflicting
                            || !environment.grants().permits(environment.issuer(), tenant, environment.operation())) {
                        return refusal();
                    }
                    return stored(tx, tenant, deadline)
                            .compose(result -> result != null
                                    ? Future.succeededFuture(new Receipt(request.reference(), result))
                                    : change(tx, request, tenant, deadline, attempt));
                });
    }

    /** The stored result of the operation for the trusted issuer and the authorized tenant, or {@code null}. */
    private Future<String> stored(SqlConnection tx, String tenant, DispatchDeadline deadline) {
        return tx.preparedQuery("SELECT result FROM " + ParcelDeadlineEffectGraph.DEDUP
                        + " WHERE issuer = $1 AND tenant = $2 AND operation = $3 AND operation_id = $4")
                .execute(Tuple.of(
                        environment.issuer(),
                        tenant,
                        environment.operation(),
                        deadline.operationId().toString()))
                .map(rows -> rows.iterator().hasNext() ? rows.iterator().next().getString("result") : null);
    }

    /**
     * Changes the parcel and stores the outcome in the transaction. The statement itself checks that the parcel is
     * open and that the database clock, read when it runs, is before the expiry; it changes nothing otherwise.
     */
    private Future<Receipt> change(
            SqlConnection tx, Track request, String tenant, DispatchDeadline deadline, int attempt) {
        String operationId = deadline.operationId().toString();
        String result = ParcelDeadlineEffectGraph.APPLIED + ":" + request.reference();
        return tx.preparedQuery("UPDATE " + ParcelDeadlineEffectGraph.PARCELS
                        + " AS p SET scans = p.scans + 1, changed_at = c.now, last_operation = $2"
                        + " FROM (SELECT pg_catalog.clock_timestamp() AS now) AS c"
                        + " WHERE p.reference = $1 AND p.status = '" + ParcelDeadlineEffectGraph.OPEN + "'"
                        + " AND c.now < $3")
                .execute(Tuple.of(
                        request.reference(),
                        operationId,
                        OffsetDateTime.ofInstant(deadline.expiresAt(), ZoneOffset.UTC)))
                .compose(updated -> {
                    if (updated.rowCount() != 1) return refusal();
                    environment.hooks().duringEffect(request.reference(), attempt);
                    return tx.preparedQuery("INSERT INTO " + ParcelDeadlineEffectGraph.DEDUP
                                    + " (issuer, tenant, operation, operation_id, outcome, result)"
                                    + " VALUES ($1, $2, $3, $4, $5, $6)")
                            .execute(Tuple.of(
                                    environment.issuer(),
                                    tenant,
                                    environment.operation(),
                                    operationId,
                                    ParcelDeadlineEffectGraph.APPLIED,
                                    result));
                })
                .map(inserted -> new Receipt(request.reference(), result));
    }

    private static <T> Future<T> refusal() {
        return Future.failedFuture(REFUSED);
    }
}
