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
 * The admission of a bounded parcel call, through the real workflow executor, the real outbox write, the real relay
 * and the real service dispatch over a migrated PostgreSQL database.
 *
 * <p>Every test runs its scenarios on application graphs built by {@link AdmissionRig}, and each scenario first
 * demands positive progress of the visit toward its admission or its elapsed step, so that a node that refuses the
 * call fails with the stored error of the instance and never with a timeout. The scenarios themselves live in the
 * check classes of this package, which share the rig.
 *
 * <p>The database is migrated and emptied before every test, together with the test-only objects an earlier scenario
 * created, so that no graph inherits another graph's catalog, rows or triggers.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 600, unit = TimeUnit.SECONDS)
public class DeadlineAdmissionIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("workflow_deadline_admission_it");

    @BeforeEach
    void prepare() throws SQLException {
        ParcelFixture.migrate(db);
        AdmissionRig.clean(db);
    }

    @Test
    void resumeOffline(Vertx vertx) throws Exception {
        AdmissionTimingChecks.resumeOffline(vertx, db);
    }

    @Test
    void crossCutoff(Vertx vertx) throws Exception {
        org.junit.jupiter.api.Assertions.assertAll(
                () -> AdmissionTimingChecks.crossCutoff(vertx, db),
                AdmissionRecorderChecks::checkRecorder,
                () -> AdmissionCompositionChecks.checkComposition(vertx, db));
    }

    @Test
    void commitAtBoundary(Vertx vertx) throws Exception {
        AdmissionTimingChecks.commitAtBoundary(vertx, db);
    }

    @Test
    void rollbackEveryWrite(Vertx vertx) throws Exception {
        AdmissionRollbackChecks.rollbackEveryWrite(vertx, db);
    }

    @Test
    void capAtReplyBudget(Vertx vertx) throws Exception {
        AdmissionTimingChecks.capAtReplyBudget(vertx, db);
    }

    @Test
    void recoverCommittedVisit(Vertx vertx) throws Exception {
        AdmissionRecoveryChecks.recoverCommittedVisit(vertx, db);
    }
}
