// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.sideeffect;

import io.vertx.core.Future;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * A {@link WorkflowSideEffectRecorder} that can also record an intent only while a deadline has
 * not passed.
 *
 * <p>The ordinary {@link #record(WorkflowSideEffectIntent, Object)} behavior is unchanged.
 * {@link #recordBefore(WorkflowSideEffectIntent, Instant, Duration, Object)} adds an atomic
 * admission decision: the record is written only if the recorder's own clock observation is
 * earlier than the deadline, and the same observation fixes the expiry returned to the caller.
 * Like every recorder, an implementation must not make live downstream calls.
 *
 * <p>The engine requires this capability from the recorder that owns {@link IntentKind#SERVICE}
 * before it dispatches a deadline-guarded call, and treats a recorder that lacks it, or a kind that
 * has no recorder, as unsupported. It never records such an intent through {@code record}, never
 * skips it for an optional kind and never retries it unbounded, so an implementation must be
 * genuinely able to admit before the deadline and must not merely inherit the ordinary behavior.
 *
 * <p>The decision runs in the caller's transaction. An admitted record, and everything the engine
 * writes after it, commits or rolls back with that transaction; the elapsed result writes nothing.
 * An admission made before the deadline can become visible after it, so the result must never be
 * inferred from commit time.
 *
 * @param <TX> the transaction context type (e.g., {@code SqlClient} in the PostgreSQL stack)
 */
public interface DeadlineRecorder<TX> extends WorkflowSideEffectRecorder<TX> {

    /**
     * Records a durable side-effect intent within the caller's transaction if it can be admitted
     * before {@code deadline}.
     *
     * <p>An empty result means exclusively that the deadline had already been reached or passed when
     * the recorder observed its clock; nothing was written and the caller takes the elapsed path.
     * It does not describe an admitted record whose delivery was later skipped because the reply
     * wait had closed or the expiry had passed.
     * Every other outcome, including an unavailable clock or a database error, fails the returned
     * {@link Future} so the caller's transaction rolls back. A failure is never an elapsed
     * decision.
     *
     * @param intent the side-effect intent to record
     * @param deadline the instant before which the intent must be admitted; never null
     * @param budget the time allowed after admission for the intent to be delivered and answered;
     *     the resulting expiry never exceeds {@code deadline}; never null
     * @param tx the active transaction context; all writes must use this context
     * @return a {@link Future} that completes with the {@link Admission} when the intent was
     *     recorded, or with an empty {@link Optional} when the deadline had already been reached
     */
    Future<Optional<Admission>> recordBefore(WorkflowSideEffectIntent intent, Instant deadline, Duration budget, TX tx);
}
