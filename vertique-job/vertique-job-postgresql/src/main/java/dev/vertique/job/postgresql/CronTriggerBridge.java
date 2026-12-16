// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import jakarta.annotation.Nullable;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>Delivery deduplication behind manual cron admission. It names no messaging type, so a component that binds no
 * bridge loads without the messaging classes. {@link CronTriggerPostgresqlModule} binds the implementation.
 *
 * <p>Both operations run on the caller's open transaction and never begin, commit or roll back.
 */
public interface CronTriggerBridge {

    /**
     * Checks that the transaction's connection can read the deduplication table including its result reference, insert
     * a claim and update the reference. Changes no row.
     *
     * @param tx the caller's open transaction
     * @return a future that completes if the access is available and fails otherwise
     */
    Future<Void> verifyAccess(SqlClient tx);

    /**
     * Claims a command key within the caller's transaction. A new claim runs {@code work} once and records the
     * execution id it produces; a key that is already claimed runs nothing.
     *
     * @param messageId the command key within the bridge's configured source namespace
     * @param tx        the caller's open {@code READ COMMITTED} transaction
     * @param work      the admission to run on a new claim; its failure fails the returned future
     * @return the claim outcome; after a failed future the caller must roll the transaction back
     */
    Future<Claim> processOnce(String messageId, SqlClient tx, Supplier<Future<UUID>> work);

    /** Outcome of {@link CronTriggerBridge#processOnce}. */
    sealed interface Claim {

        /**
         * This call claimed the key and ran the work. Provisional until the caller's commit is confirmed.
         *
         * @param executionId the execution id the work produced
         */
        record Created(UUID executionId) implements Claim {}

        /**
         * The key was claimed earlier and no work ran.
         *
         * @param resultId the recorded reference as stored, or {@code null} if the claim has none
         */
        record Recorded(@Nullable String resultId) implements Claim {}
    }
}
