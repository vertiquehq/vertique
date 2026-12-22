// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dev.vertique.context.DurableContextPropagator;
import dev.vertique.core.context.DurableCarrierDescriptor;
import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.context.DurableMetadataHeaderCodec;
import dev.vertique.core.context.DurableTarget;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineWrite;
import dev.vertique.inboxoutbox.DelayedJobControl;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxDeliveryMetadata;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.OutboxRepository;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Default implementation of {@link DeadlineOutbox} backed by an {@link OutboxRepository}.
 *
 * <p>Delegates outbox row insertion to {@link OutboxRepository#insert}, preserving the caller's
 * transaction context so the outbox write and business state change are atomic.
 *
 * <p>Before insert, the service captures the currently bound durable context values (e.g.
 * {@code LocalizationContext}, {@code CorrelationContext}) into a {@link DurableMetadata} document
 * via {@link DurableContextPropagator#mergeCaptured} with the {@code "outbox"} boundary.
 * The captured context is stored in the {@code metadata} JSONB column as
 * {@link OutboxMetadata#context()}, not in the entry's {@code headers} map. Caller-supplied headers
 * are written to the {@code headers} column unchanged.
 *
 * <p><strong>Per-row carrier binding.</strong> A fresh
 * {@code carrierId} {@link UUID} is allocated <em>before</em> {@code mergeCaptured} and threaded into
 * the encode context as a {@link DurableCarrierDescriptor} — {@code carrierId} = this row's carrier
 * id; target {@code (}{@value #OUTBOX_RELAY_TARGET_KIND}{@code , carrierId)}. A durable identity
 * snapshot captured here is thus signed for this exact outbox row and cannot be transplanted onto
 * another. The same id is persisted verbatim into the first-class, {@code NOT NULL UNIQUE}
 * {@code carrier_id} column ({@link OutboxRepository#insert}) — never into the app-writable
 * {@code metadata} JSONB — so the relay can reproduce it from a column it controls rather than from
 * attacker-writable input. The target kind {@value #OUTBOX_RELAY_TARGET_KIND} is the canonical
 * durable-target kind string for the outbox boundary: it matches the
 * {@link dev.vertique.core.context.DeferredExecutionOrigin#kind()} the receive-side relay dispatch
 * binds, so an operator-configured {@code identity.snapshot.carriageRequirements} entry for the
 * outbox uses this one string.
 *
 * <p>Repository failures from {@link OutboxRepository#insert} are wrapped by
 * {@link PgInboxOutboxExceptionMapper} so that callers see {@code InboxOutboxPersistenceException}
 * instead of raw {@link dev.vertique.db.exception.DataAccessException} types.
 *
 * <p>Registered as a singleton by {@code TransactionalMessagingPostgresqlModule}.
 */
@Singleton
class DefaultOutboxService implements DeadlineOutbox {

    private static final String BOUNDARY = dev.vertique.core.context.DispatchBoundary.OUTBOX;

    private static final long NANOS_PER_MICRO = 1_000L;
    private static final long NANOS_PER_MILLI = 1_000_000L;

    /** First instant of the years the database stores exactly: 0001-01-01T00:00:00Z. */
    private static final Instant EARLIEST_CUTOFF = Instant.parse("0001-01-01T00:00:00Z");

    /** First instant after those years: 10000-01-01T00:00:00Z. */
    private static final Instant LATEST_CUTOFF_EXCLUSIVE = Instant.parse("+10000-01-01T00:00:00Z");

    /**
     * Canonical durable-target kind for the outbox row-carrier — matches the
     * {@code "outbox-relay"} kind {@code ServiceOutboxDestinationHandler} binds into
     * {@link dev.vertique.core.context.DeferredExecutionOrigin} on the receive side, so the produce-
     * and consume-side carrier target kinds — and any operator {@code carriageRequirements}
     * configuration keyed on this string — agree.
     */
    private static final String OUTBOX_RELAY_TARGET_KIND = "outbox-relay";

    private final OutboxRepository repository;
    private final DurableContextPropagator propagator;
    private final PgInboxOutboxExceptionMapper exceptionMapper;
    private final OutboxRelayConfig relayConfig;

    /**
     * Creates a new outbox service.
     *
     * @param repository      the outbox repository for entry storage
     * @param propagator      the durable context propagator for capturing ambient context into the
     *                        {@code metadata} document at publish time
     * @param exceptionMapper the exception mapper that translates data-access failures into
     *                        inbox/outbox-domain exceptions at the service boundary
     * @param relayConfig     the relay configuration; its {@code maxAttempts} is the attempt limit
     *                        stored for an entry that sets none
     */
    @Inject
    DefaultOutboxService(
            OutboxRepository repository,
            DurableContextPropagator propagator,
            PgInboxOutboxExceptionMapper exceptionMapper,
            OutboxRelayConfig relayConfig) {
        this.repository = repository;
        this.propagator = propagator;
        this.exceptionMapper = exceptionMapper;
        this.relayConfig = relayConfig;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Captures the currently bound durable context via {@link DurableContextPropagator#mergeCaptured}
     * into an {@link OutboxMetadata} document and delegates to {@link OutboxRepository#insert} within
     * the caller's transaction. The entry's {@code headers} are stored as-is (application/transport
     * headers only — no framework control keys). Headers that cannot be delivered are rejected first:
     * a {@code null} key, a {@code null} value, or a key with the reserved framework prefix
     * ({@link DurableMetadataHeaderCodec#RESERVED_PREFIX}) fails the returned future with an
     * {@link IllegalArgumentException} that names the key (never the value), and nothing is inserted.
     * A {@code null} header map means no headers. A {@code null} or invalid
     * {@link OutboxEntry#scopeKey()} likewise fails the returned future with an
     * {@link IllegalArgumentException} that does not repeat the key, and nothing is inserted; the
     * scope is stored as given and the ambient {@code ScopeContext} does not select it. When the entry carries a {@link DelayedJobControl}
     * snapshot, it is persisted in {@code metadata.delivery.delayedJob}; all other entries receive
     * an empty delivery section.
     *
     * <p><b>Reserved type:</b> an entry of {@link DeadlineOutbox#DESTINATION_TYPE} fails the returned future with an
     * {@link IllegalArgumentException} and nothing is inserted; this service writes such a row only through
     * {@link #publishBefore}. The table constraint refuses a row of that type whose timing or reply control is
     * inconsistent; it does not check how the row was admitted.
     *
     * <p><b>Expiry:</b> an entry that carries {@code expiresAt}, {@code timeToLive} or both is written by the guarded
     * write of {@link OutboxRepository#insert}: {@link OutboxAdmission.Admitted} when the effective expiry has not
     * passed at the write, {@link OutboxAdmission.Expired} when it has, in which case the row is stored already
     * settled as expired and is never sent. Before any database work the future fails with an
     * {@link IllegalArgumentException} for a {@code timeToLive} that is not positive, an {@code expiresAt} outside the
     * years 0001 to 9999 UTC, or a {@code scheduledAt} at or after {@code expiresAt}; a {@code scheduledAt} at or
     * after the end of the {@code timeToLive} fails the same way and leaves no row. Both limits are cut down to whole
     * microseconds, the database precision, so the stored expiry is never later than asked. Given a {@link Pool}, an
     * entry with expiry is written in a transaction of its own and gives no atomicity with other work; on a connection
     * with no open transaction it fails with a database error and writes nothing. The service also checks the
     * repository's answer: an entry with expiry that comes back {@code Admitted} with no expiry or with one later than
     * its own {@code expiresAt}, or {@code Expired} with no expiry, fails the future with an
     * {@link IllegalStateException}, so a repository that ignores expiry never yields an admission. A database error is
     * never reported as {@code Expired}.
     *
     * <p><b>Attempt limit:</b> an entry that set its own {@code maxAttempts} keeps it; an entry that
     * set none is stored with {@code inboxOutbox.relay.maxAttempts}.
     *
     * <p><b>Durable-context contract:</b> the propagated context is ALWAYS the ambient context bound
     * in the holder at publish time — there is intentionally no caller-supplied context field on
     * {@link OutboxEntry}. To publish under a specific context, bind it (e.g. via
     * {@code ContextHolder.bind}) before calling {@code publish}; the capture picks it up. This
     * differs from the delayed-job path, which threads {@code premergedMetadata} for deferred
     * execution — the outbox relay instead re-reads {@code metadata.context} from the persisted row,
     * so no pre-merge is needed here.
     *
     * <p><b>Per-row carrier binding (see class javadoc):</b> a fresh {@code carrierId} is
     * allocated before {@code mergeCaptured} so any durable identity snapshot captured here is signed
     * for this exact row, and is persisted into the first-class {@code carrier_id} column via
     * {@link OutboxRepository#insert}.
     *
     * <p>Any {@link dev.vertique.db.exception.DataAccessException} from the repository is translated
     * to an {@link dev.vertique.inboxoutbox.exception.InboxOutboxPersistenceException} via
     * {@link PgInboxOutboxExceptionMapper#translate} so that callers see typed inbox/outbox failures.
     */
    @Override
    public Future<OutboxAdmission> publish(SqlClient tx, OutboxEntry entry) {
        // This service writes the reserved type only through publishBefore. The table constraint refuses a row without
        // consistent timing, but it cannot tell how a row was admitted, so this check refuses the type before any work.
        if (DeadlineOutbox.DESTINATION_TYPE.equals(entry.destinationType())) {
            return Future.failedFuture(new IllegalArgumentException(
                    "Destination type " + DeadlineOutbox.DESTINATION_TYPE + " is reserved and cannot be published"));
        }
        IllegalArgumentException invalid = invalidEntry(entry);
        if (invalid == null) {
            invalid = invalidExpiry(entry);
        }
        if (invalid != null) {
            return Future.failedFuture(invalid);
        }
        PreparedEntry prepared = prepare(entry);
        return repository
                .insert(prepared.stored(), prepared.metadata(), prepared.carrierId(), tx)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox publish")))
                .compose(admission -> checkExpiry(entry, admission));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Validates the entry as {@link #publish} does and requires {@link DeadlineOutbox#DESTINATION_TYPE}
     * and an immediate {@link OutboxReplyControl} with a canonical handle. It refuses entries with
     * {@code scheduledAt}, {@code availableAt} or delayed-job control. The
     * cutoff must be a whole number of microseconds in the years 0001 to 9999 UTC, and the budget a positive
     * whole number of milliseconds that fits a {@code long}. Each refusal fails the returned future with an
     * {@link IllegalArgumentException} (a {@link NullPointerException} for a missing argument) before the
     * database is touched.
     *
     * <p>The row's carrier, durable context, scope, headers and attempt limit are produced exactly as for
     * {@link #publish}; then {@link OutboxRepository#insertBefore} runs the guarded write on the caller's
     * transaction: a provisional insert, then a conditional rewrite of the admission time and expiry from a second
     * clock reading taken after every wait of the insert. An elapsed cutoff at either reading rolls the write back
     * and returns empty. A failure of the write, including a database error, fails the returned future and is never
     * reported as an elapsed cutoff.
     */
    @Override
    public Future<Optional<DeadlineWrite>> publishBefore(
            SqlClient tx, OutboxEntry entry, Instant deadline, Duration budget) {
        long budgetMillis;
        PreparedEntry prepared;
        try {
            Objects.requireNonNull(tx, "tx");
            Objects.requireNonNull(entry, "entry");
            requireCutoff(deadline);
            budgetMillis = requireBudgetMillis(budget);
            requireGuardable(entry);
            IllegalArgumentException invalid = invalidEntry(entry);
            if (invalid != null) {
                throw invalid;
            }
            prepared = prepare(entry);
        } catch (RuntimeException refused) {
            return Future.failedFuture(refused);
        }
        return repository
                .insertBefore(prepared.stored(), prepared.metadata(), prepared.carrierId(), deadline, budgetMillis, tx)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox publishBefore")));
    }

    /** What a prepared row needs besides its entry: the entry with its attempt limit, its metadata and its carrier. */
    private record PreparedEntry(OutboxEntry stored, OutboxMetadata metadata, UUID carrierId) {}

    /**
     * Finds the first reason an entry cannot be stored while the caller's transaction can still roll back: an
     * undeliverable header, or an invalid scope. The row's scope is chosen by the entry alone; the ambient
     * {@code ScopeContext} never selects it.
     */
    private static IllegalArgumentException invalidEntry(OutboxEntry entry) {
        // Reject headers no destination can deliver while the caller's transaction can still roll
        // back; found at relay time they would dead-letter the entry after the business commit.
        IllegalArgumentException undeliverable = undeliverableHeader(entry.headers());
        if (undeliverable != null) {
            return undeliverable;
        }
        try {
            ScopeKey.requireValid(entry.scopeKey());
        } catch (IllegalArgumentException e) {
            return e;
        }
        return null;
    }

    /**
     * Builds what both write paths store with a validated entry. Row binding: the carrier id is allocated up front
     * so the durable snapshot this call captures is signed for THIS row, and the same id is persisted into the
     * first-class column by the repository.
     */
    private PreparedEntry prepare(OutboxEntry entry) {
        UUID carrierId = UUID.randomUUID();
        DurableCarrierDescriptor carrier = new DurableCarrierDescriptor(
                carrierId.toString(),
                new DurableTarget(OUTBOX_RELAY_TARGET_KIND, carrierId.toString(), Optional.empty()));
        DurableMetadata context = propagator.mergeCaptured(DurableMetadata.empty(), BOUNDARY, carrier);
        OutboxDeliveryMetadata delivery = new OutboxDeliveryMetadata(
                Optional.empty(), Optional.ofNullable(entry.delayedJob()), Optional.ofNullable(entry.reply()));
        return new PreparedEntry(
                entry.withDefaultMaxAttempts(relayConfig.maxAttempts()),
                new OutboxMetadata(context, delivery),
                carrierId);
    }

    /** Refuses a cutoff the database cannot store exactly: a sub-microsecond instant or a year outside 0001 to 9999. */
    private static void requireCutoff(Instant deadline) {
        Objects.requireNonNull(deadline, "deadline");
        if (deadline.getNano() % NANOS_PER_MICRO != 0) {
            throw new IllegalArgumentException("Deadline must be a whole number of microseconds");
        }
        if (deadline.isBefore(EARLIEST_CUTOFF) || !deadline.isBefore(LATEST_CUTOFF_EXCLUSIVE)) {
            throw new IllegalArgumentException("Deadline must be in the years 0001 to 9999 UTC");
        }
    }

    /** Returns the budget in whole milliseconds, refusing zero, a negative value, a fraction and an overflow. */
    private static long requireBudgetMillis(Duration budget) {
        Objects.requireNonNull(budget, "budget");
        if (budget.isZero() || budget.isNegative()) {
            throw new IllegalArgumentException("Budget must be positive");
        }
        if (budget.getNano() % NANOS_PER_MILLI != 0) {
            throw new IllegalArgumentException("Budget must be a whole number of milliseconds");
        }
        try {
            return budget.toMillis();
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Budget is too large", overflow);
        }
    }

    /**
     * Finds the first reason an entry's expiry cannot be written, naming the rule and never a value: a lifetime that is
     * not positive, a cutoff outside the years 0001 to 9999 UTC, or a schedule at or after the cutoff. An entry without
     * expiry has none.
     */
    private static IllegalArgumentException invalidExpiry(OutboxEntry entry) {
        Instant expiresAt = entry.expiresAt();
        Duration timeToLive = entry.timeToLive();
        if (timeToLive != null && (timeToLive.isZero() || timeToLive.isNegative())) {
            return new IllegalArgumentException("timeToLive must be positive");
        }
        if (expiresAt == null) {
            return null;
        }
        if (expiresAt.isBefore(EARLIEST_CUTOFF) || !expiresAt.isBefore(LATEST_CUTOFF_EXCLUSIVE)) {
            return new IllegalArgumentException("expiresAt must be in the years 0001 to 9999 UTC");
        }
        Instant scheduledAt = entry.scheduledAt();
        if (scheduledAt != null && !scheduledAt.isBefore(expiresAt.truncatedTo(ChronoUnit.MICROS))) {
            return new IllegalArgumentException("scheduledAt must be before expiresAt");
        }
        return null;
    }

    /**
     * Fails an answer that ignores the entry's expiry: {@code Admitted} with no expiry or with one later than the
     * entry's own cutoff, or {@code Expired} with no expiry. An entry without expiry passes unchanged.
     */
    private static Future<OutboxAdmission> checkExpiry(OutboxEntry entry, OutboxAdmission admission) {
        if (entry.expiresAt() == null && entry.timeToLive() == null) {
            return Future.succeededFuture(admission);
        }
        Instant expiresAt = admission.expiresAt();
        boolean ignored = expiresAt == null
                || (admission instanceof OutboxAdmission.Admitted
                        && entry.expiresAt() != null
                        && expiresAt.isAfter(entry.expiresAt()));
        return ignored
                ? Future.failedFuture(new IllegalStateException("The outbox store ignored the expiry of the entry"))
                : Future.succeededFuture(admission);
    }

    /** Refuses an entry a deadline row cannot be built from, naming the rule and never a value. */
    private static void requireGuardable(OutboxEntry entry) {
        if (!DeadlineOutbox.DESTINATION_TYPE.equals(entry.destinationType())) {
            throw new IllegalArgumentException(
                    "A deadline entry must have destination type " + DeadlineOutbox.DESTINATION_TYPE);
        }
        OutboxReplyControl reply = entry.reply();
        if (reply == null || reply.completesLater() || reply.handle().isBlank()) {
            throw new IllegalArgumentException("A deadline entry needs an immediate reply control with a handle");
        }
        if (!DeadlineControl.canonicalHandle(reply.handle())) {
            throw new IllegalArgumentException("A deadline entry needs a canonical reply handle");
        }
        if (entry.scheduledAt() != null || entry.availableAt() != null || entry.delayedJob() != null) {
            throw new IllegalArgumentException("A deadline entry cannot be scheduled, delayed or deferred");
        }
    }

    /**
     * Finds the first header that cannot be delivered: a {@code null} key, a {@code null} value, or a
     * key that starts with the prefix reserved for framework headers
     * ({@link DurableMetadataHeaderCodec#RESERVED_PREFIX}).
     *
     * <p>The returned exception names the offending key and never the header value, which may be
     * sensitive. The key is shown through {@link OutboxHeaderKeys#forDisplay(String)}: control
     * characters replaced and cut to a maximum length, so a caller-supplied key can neither forge a
     * log line nor flood one.
     *
     * @param headers the entry's application headers; {@code null} means no headers
     * @return the exception to fail {@code publish} with, or {@code null} when every header can be
     *     delivered
     */
    private static IllegalArgumentException undeliverableHeader(Map<String, String> headers) {
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String key = header.getKey();
            if (key == null) {
                return new IllegalArgumentException("Outbox entry header key must not be null");
            }
            if (header.getValue() == null) {
                return new IllegalArgumentException(
                        "Outbox entry header '" + OutboxHeaderKeys.forDisplay(key) + "' must not have a null value");
            }
            if (DurableMetadataHeaderCodec.isReservedHeader(key)) {
                return new IllegalArgumentException("Outbox entry header '" + OutboxHeaderKeys.forDisplay(key)
                        + "' uses the reserved framework prefix '" + DurableMetadataHeaderCodec.RESERVED_PREFIX + "'");
            }
        }
        return null;
    }
}
