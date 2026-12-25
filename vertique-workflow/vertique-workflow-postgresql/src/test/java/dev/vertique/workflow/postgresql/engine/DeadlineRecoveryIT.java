// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Recovery, compatibility and rollout of a bounded parcel call, through the real workflow executor, the real outbox
 * write, the real relay and the real service dispatch over a migrated PostgreSQL database.
 *
 * <p>Every test runs its scenarios on application graphs built by {@link RecoveryNode}, and observes the database rows,
 * the actual sends at the target and the effects independently. The scenarios themselves live in the check classes of
 * this package. The database is migrated and emptied before every test, together with the test-only objects an
 * earlier scenario created, so that no graph inherits another graph's catalog, rows or triggers.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 600, unit = TimeUnit.SECONDS)
public class DeadlineRecoveryIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("workflow_deadline_recovery_it");

    @BeforeEach
    void prepare() throws SQLException {
        ParcelFixture.migrate(db);
        AdmissionRig.clean(db);
    }

    @Test
    void recoverFailedReducer(Vertx vertx) throws Exception {
        RecoveryReplyChecks.recoverFailedReducer(vertx, db);
    }

    @Test
    void recoverMissedNotification(Vertx vertx) throws Exception {
        RecoveryPollingChecks.recoverMissedNotification(vertx, db);
    }

    @Test
    void replayScopedVersions(Vertx vertx) throws Exception {
        RecoveryVersionChecks.replayScopedVersions(vertx, db);
    }

    @Test
    void migrateWaitingProbe(Vertx vertx) throws Exception {
        RecoveryMigrationChecks.migrateWaitingProbe(vertx, db);
    }

    @Test
    void checkRolloutAndRollback(Vertx vertx) throws Exception {
        RecoveryRolloutChecks.checkRolloutAndRollback(vertx, db);
    }

    @Test
    void deliverCustomDestination(Vertx vertx) throws Exception {
        RecoveryDestinationChecks.deliverCustomDestination(vertx, db);
    }

    @Test
    void countSettledSkips(Vertx vertx) throws Exception {
        RecoverySkipChecks.countSettledSkips(vertx, db);
    }
}
