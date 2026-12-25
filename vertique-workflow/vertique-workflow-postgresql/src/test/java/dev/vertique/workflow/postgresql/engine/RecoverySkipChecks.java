// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEntryDisposition;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.SoftAssertions;

/**
 * How an operator counts the expiring rows the outbox settled without sending, and why only the stored reason can say
 * so.
 *
 * <p>One node holds bounded rows of every settlement kind: one delivered, one skipped as closed because its call was
 * cancelled, one skipped as expired by the relay, one skipped as expired by the expiry sweep, one whose skip could not
 * be written, one whose claim was lost to a recovery while its check waited, one whose terminal preparation failure
 * was authorized and so has a failure answer but no skip reason and no send, and one of a custom destination type
 * that was written after its expiry and so was stored already settled as expired. The statement
 * {@link #SETTLED_SKIPS_BY_REASON} is run against the database and compared, row by row and in total, with the calls
 * that reached the target and with what the relay's observers were told.
 */
final class RecoverySkipChecks {

    /*
     * The counters the relay reports cannot establish delivery, and this is the reason the operator query below reads
     * the stored rows instead:
     *
     *  - A skip that the relay settles is reported as one successful published attempt, exactly like a send, so the
     *    attempt and published counts rise for a row that was never sent. The stored attempt count of the row does
     *    not move for a skip, so it cannot show that a row was sent either.
     *  - A skip that the expiry sweep settles is reported to no observer at all, so the counters miss it.
     *  - A settlement that fails or is lost is reported as a failed or unrecorded disposition, and the row is later
     *    settled again; counting reports would count a row twice or not at all.
     *  - A row with no skip reason is not proof of a send: a terminal preparation failure settles as a dead letter
     *    with no reason and never reaches the sender, and a row can be published after a send whose answer was lost.
     *
     * Only the committed skip reason of a settled row, counted within the retention of published rows, is a count of
     * skips. Sends are observed at the target, which is the only place that can see one.
     */

    /**
     * The documented operator query: settled bounded rows skipped without a send, counted by their fixed reason, for
     * a half-open window of the settlement time and within the retention of published rows.
     *
     * <p>Parameters: {@code $1} the start of the window, {@code $2} its end (exclusive), {@code $3} the number of days
     * published rows are kept. A row whose skip is not committed, because its write failed or its claim was lost, has
     * no reason and is not counted; a row settled by the relay and a row settled by the sweep are each counted once.
     * The query filters on the expiry and the reason, not on a destination type, so it counts the rows of every type.
     * The PostgreSQL module reference documents this exact text.
     */
    static final String SETTLED_SKIPS_BY_REASON = """
            SELECT skip_reason, count(*) AS settled
              FROM outbox
             WHERE expires_at IS NOT NULL
               AND state = 'PUBLISHED'
               AND skip_reason IN ('CLOSED', 'EXPIRED')
               AND published_at >= GREATEST($1, now() - make_interval(days => $3::int))
               AND published_at < $2
             GROUP BY skip_reason
             ORDER BY skip_reason
            """;

    /** The module reference of the PostgreSQL outbox, from the directory of this module. */
    private static final Path MODULE_REFERENCE = Path.of("..", "..")
            .resolve("vertique-inbox-outbox/vertique-inbox-outbox-postgresql")
            .resolve("src/main/resources/META-INF/vertique/module.md");

    /** The days published rows are kept, as the statement's retention argument. */
    private static final int RETENTION_DAYS = 30;

    /** A destination type of no handler: the statement counts rows of every type, not the service type alone. */
    private static final DestinationType CUSTOM = DestinationType.of("SKIP_CUSTOM");

    private static final String FAILED_WRITE_TRIGGER = "zz_recovery_refuse_skip";

    /** The visits whose reply budget is short, so that the proof can wait for their cutoff. */
    private static final List<String> SHORT_REFERENCES =
            List.of("skips-swept", "skips-expired", "skips-failed-write", "skips-lost");

    private static final List<String> REFERENCES = List.of(
            "skips-sent",
            "skips-closed",
            "skips-prepared",
            "skips-swept",
            "skips-expired",
            "skips-failed-write",
            "skips-lost");

    private RecoverySkipChecks() {}

    /**
     * Settles a bounded row of every kind, runs the operator query and compares it with the target and the observers.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void countSettledSkips(Vertx vertx, PostgresContainer db) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(documented())
                .as("the PostgreSQL module reference documents the operator query byte for byte")
                .contains(SETTLED_SKIPS_BY_REASON);
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
            node.pauseRelay();
            Instant windowStart = node.now();

            // Given a bounded row of every kind, written while the relay is down
            Map<String, WorkflowInstanceId> visits = new LinkedHashMap<>();
            for (String reference : List.of("skips-sent", "skips-closed", "skips-prepared")) {
                visits.put(
                        reference,
                        node.start(RecoveryGraph.BOUNDED_LONG, reference, node.ahead(Duration.ofMinutes(10))));
            }
            WorkflowInstanceId closed = visits.get("skips-closed");
            AdmissionRig.until("the closed visit to wait", () -> "WAITING".equals(node.status(closed)));
            node.cancel(closed);
            AdmissionRig.until("the cancelled visit to close its wait", () -> node.rows(
                            "SELECT 1 FROM workflow_signal_waits WHERE instance_id = $1", closed.value())
                    .isEmpty());
            // each short visit is admitted before the next starts, so that their cutoffs are in this order
            for (String reference : SHORT_REFERENCES) {
                WorkflowInstanceId id =
                        node.start(RecoveryGraph.BOUNDED_SHORT, reference, node.ahead(Duration.ofMinutes(10)));
                visits.put(reference, id);
                AdmissionRig.until("the outbox row of " + reference, () -> node.outbox(id) != null);
            }
            for (WorkflowInstanceId id : visits.values()) {
                AdmissionRig.until("the outbox row of " + id, () -> node.outbox(id) != null);
            }
            node.pauseExecutor();

            // And a preparation that cannot succeed on its last attempt, a skip write that fails, and a held lock
            WorkflowInstanceId prepared = visits.get("skips-prepared");
            node.exec(
                    "UPDATE outbox SET payload = '{\"reference\": {\"secret\": \"x\"}}'::jsonb, max_attempts = 1"
                            + " WHERE id = $1",
                    node.entryId(prepared));
            node.exec("CREATE FUNCTION " + FAILED_WRITE_TRIGGER + "() RETURNS trigger LANGUAGE plpgsql AS $$"
                    + " BEGIN IF NEW.payload->>'reference' = 'skips-failed-write' AND NEW.state = 'PUBLISHED'"
                    + " THEN RAISE EXCEPTION 'skip write refused'; END IF; RETURN NEW; END $$");
            node.exec("CREATE TRIGGER " + FAILED_WRITE_TRIGGER + " BEFORE UPDATE ON outbox FOR EACH ROW EXECUTE"
                    + " FUNCTION " + FAILED_WRITE_TRIGGER + "()");

            // And every cutoff E is behind the database clock
            Instant lastExpiry = SHORT_REFERENCES.stream()
                    .map(visits::get)
                    .map(id -> AdmissionRig.instant(node.outbox(id), "expires_at"))
                    .max(Instant::compareTo)
                    .orElseThrow();
            node.untilDatabaseReaches(lastExpiry.plusMillis(200));

            // When the sweep retires the expired row that is due first
            Instant beforeSweep = node.now();
            Integer swept = AdmissionRig.await(node.graph.outboxRepository().sweepExpired(1));
            Instant afterSweep = node.now();
            softly.assertThat(swept).as("the sweep retired one row").isEqualTo(1);
            WorkflowInstanceId sweptVisit = visits.get("skips-swept");
            softly.assertThat(node.outbox(sweptVisit).getString("skip_reason"))
                    .as("the swept row carries its fixed reason")
                    .isEqualTo("EXPIRED");

            // And the relay settles the rest, while the row of the lost claim is not yet available to it
            WorkflowInstanceId lost = visits.get("skips-lost");
            long lostEntry = node.entryId(lost);
            node.exec("UPDATE outbox SET available_at = NOW() + interval '1 hour' WHERE id = $1", lostEntry);
            node.resumeRelay();
            try {
                AdmissionRig.until("the relay to settle what it can", () -> settledByRelay(node, visits));
            } catch (AssertionError timedOut) {
                throw new AssertionError(timedOut.getMessage() + " " + describe(node, visits), timedOut);
            }

            // And the claim of the last row waits for the wait it reads while a recovery gives the claim away
            UUID firstClaim;
            try (RecoveryNode.Gate gate = node.waitTableGate()) {
                node.exec("UPDATE outbox SET available_at = NOW() WHERE id = $1", lostEntry);
                AdmissionRig.until("the relay to claim the row behind the lock", () -> claimed(node, lostEntry));
                firstClaim = node.outbox(lost).getUUID("claim_token");

                // And lease recovery gives the waiting claim away, so that the row is claimed again
                AdmissionRig.await(node.graph.outboxRepository().reclaimStale(Duration.ZERO));
                AdmissionRig.until("the row to be claimed again by a new generation", () -> {
                    UUID generation = node.outbox(lost).getUUID("claim_token");
                    return generation != null && !generation.equals(firstClaim);
                });
            }
            AdmissionRig.until(
                    "the row of the lost claim to be settled once", () -> "PUBLISHED".equals(node.rowState(lost)));
            AdmissionRig.until(
                    "the settlement of that row to be reported",
                    () -> !node.graph.observed().forEntry(lostEntry).isEmpty());

            // And a row of a custom destination type is written after its expiry, so it is stored settled as expired
            OutboxEntry late = OutboxEntry.builder()
                    .aggregateType("Custom")
                    .aggregateId("skips-custom")
                    .eventType("custom.event")
                    .destinationType(CUSTOM)
                    .destination("custom.target")
                    .payload(Map.of("reference", "skips-custom"))
                    .expiresAt(node.now().minusSeconds(60))
                    .build();
            OutboxAdmission written = AdmissionRig.await(
                    node.pool.withTransaction(tx -> node.graph.outboxService().publish(tx, late)));
            softly.assertThat(written)
                    .as("the entry written after its expiry is stored settled")
                    .isInstanceOf(OutboxAdmission.Expired.class);
            Instant windowEnd = node.now().plusSeconds(1);

            // Then the stored reasons are what the statement counts
            Map<String, Long> counts = skips(node, windowStart, windowEnd, RETENTION_DAYS);
            softly.assertThat(counts)
                    .as("the settled skips by reason: one closed, and the swept, the relay's, the recovered and the"
                            + " custom-type expired")
                    .containsExactly(Map.entry("CLOSED", 1L), Map.entry("EXPIRED", 4L));

            // And the window bounds the count: the sweep alone settled inside its own bracket
            softly.assertThat(skips(node, beforeSweep, afterSweep, RETENTION_DAYS))
                    .as("the window of the sweep counts the sweep only")
                    .containsExactly(Map.entry("EXPIRED", 1L));
            softly.assertThat(skips(node, windowEnd, windowEnd.plusSeconds(60), RETENTION_DAYS))
                    .as("a window after every settlement counts nothing")
                    .isEmpty();

            // And what each row shows, with the calls that reached the target counted separately
            softly.assertThat(row(node, visits, "skips-sent").getString("skip_reason"))
                    .as("a delivered row has no reason")
                    .isNull();
            softly.assertThat(row(node, visits, "skips-closed").getString("skip_reason"))
                    .as("the cancelled call is skipped as closed")
                    .isEqualTo("CLOSED");
            softly.assertThat(row(node, visits, "skips-expired").getString("skip_reason"))
                    .as("the expired call is skipped as expired")
                    .isEqualTo("EXPIRED");
            softly.assertThat(row(node, visits, "skips-lost").getString("skip_reason"))
                    .as("the recovered claim settles the row once, as expired")
                    .isEqualTo("EXPIRED");
            Row failedWrite = row(node, visits, "skips-failed-write");
            softly.assertThat(failedWrite.getString("skip_reason"))
                    .as("a skip whose write failed has no reason")
                    .isNull();
            softly.assertThat(failedWrite.getString("state"))
                    .as("and is not settled")
                    .isNotEqualTo("PUBLISHED");
            Row preparedRow = row(node, visits, "skips-prepared");
            softly.assertThat(preparedRow.getString("state"))
                    .as("an authorized preparation failure is a dead letter")
                    .isEqualTo("DEAD_LETTER");
            softly.assertThat(preparedRow.getString("skip_reason"))
                    .as("with no skip reason")
                    .isNull();
            softly.assertThat(node.signals(prepared))
                    .as("and a failure answer recorded for its wait")
                    .hasSize(1);
            for (String reference : REFERENCES) {
                softly.assertThat(row(node, visits, reference).getInteger("attempt"))
                        .as(reference + ": no attempt is charged by any skip")
                        .isZero();
            }
            Map<String, Integer> sends = new LinkedHashMap<>();
            for (String reference : REFERENCES) {
                sends.put(reference, node.service().calls(reference).size());
            }
            softly.assertThat(sends)
                    .as("the calls that reached the target: only the delivered row was sent")
                    .containsEntry("skips-sent", 1)
                    .containsEntry("skips-closed", 0)
                    .containsEntry("skips-prepared", 0)
                    .containsEntry("skips-swept", 0)
                    .containsEntry("skips-expired", 0)
                    .containsEntry("skips-failed-write", 0)
                    .containsEntry("skips-lost", 0);
            long sent = sends.values().stream().mapToInt(Integer::intValue).sum();
            // the custom-type row is not one of the visits' rows
            long counted = counts.values().stream().mapToLong(Long::longValue).sum() - 1;
            softly.assertThat(node.count("SELECT count(*) FROM outbox WHERE expires_at IS NOT NULL"
                            + " AND state = 'PUBLISHED' AND skip_reason IS NULL"))
                    .as("the rows published with no reason are the rows the target saw")
                    .isEqualTo(sent);
            softly.assertThat(counted + sent + 2)
                    .as("every bounded row is a counted skip, a send, the dead letter or the unsettled skip")
                    .isEqualTo(REFERENCES.size());

            // And the relay's own reports cannot tell a skip from a send, and miss the sweep
            long reportedPublished = 0;
            for (String reference : REFERENCES) {
                List<OutboxPublishCompletedEvent> events =
                        node.graph.observed().forEntry(node.entryId(visits.get(reference)));
                reportedPublished += events.stream()
                        .filter(RecoverySkipChecks::publishedAndRecorded)
                        .count();
            }
            softly.assertThat(reportedPublished)
                    .as("published reports: the send and the closed, expired and recovered skips; not the sweep")
                    .isEqualTo(sent + 3);
            softly.assertThat(node.graph.observed().forEntry(node.entryId(sweptVisit)))
                    .as("the sweep reports to no observer")
                    .isEmpty();
            softly.assertThat(node.graph.observed().forEntry(lostEntry))
                    .as("the lost claim writes and reports nothing: only the recovering claim's skip is reported")
                    .hasSize(1)
                    .allMatch(OutboxPublishCompletedEvent::dispositionRecorded);
            softly.assertThat(node.graph.observed().forEntry(node.entryId(visits.get("skips-failed-write"))).stream()
                            .filter(event -> !event.dispositionRecorded()))
                    .as("the failed skip write is reported as not recorded")
                    .isNotEmpty();

            // And retention: a row older than the retention is neither counted nor kept by the cleanup
            node.exec(
                    "UPDATE outbox SET published_at = now() - interval '40 days' WHERE id = $1",
                    node.entryId(sweptVisit));
            softly.assertThat(skips(node, windowStart.minus(Duration.ofDays(60)), windowEnd, RETENTION_DAYS))
                    .as("a settlement older than the retention is not counted")
                    .containsExactly(Map.entry("CLOSED", 1L), Map.entry("EXPIRED", 3L));
            Integer removed = AdmissionRig.await(node.graph.outboxRepository().cleanupPublished(RETENTION_DAYS, 100));
            softly.assertThat(removed).as("the cleanup removes only that row").isEqualTo(1);
            softly.assertThat(skips(node, windowStart.minus(Duration.ofDays(60)), windowEnd, RETENTION_DAYS))
                    .as("the count is the same once the row is gone")
                    .containsExactly(Map.entry("CLOSED", 1L), Map.entry("EXPIRED", 3L));

            // And the answers are applied by the engine once the executor runs: the prepared failure took its route
            node.resumeExecutor();
            AdmissionRig.until("the prepared visit to complete", () -> "COMPLETED".equals(node.status(prepared)));
            softly.assertThat(node.result(prepared))
                    .as("the failure answer of the authorized preparation failure is applied")
                    .isEqualTo("failed:RETRIES_EXHAUSTED:1");
        }
        softly.assertAll();
    }

    private static String documented() throws IOException {
        return Files.readString(MODULE_REFERENCE);
    }

    private static boolean publishedAndRecorded(OutboxPublishCompletedEvent event) {
        return event.dispositionRecorded()
                && event.outcome() == OutboxPublishOutcome.SUCCESS
                && event.disposition() == OutboxEntryDisposition.PUBLISHED;
    }

    private static Row row(RecoveryNode node, Map<String, WorkflowInstanceId> visits, String reference) {
        return node.outbox(visits.get(reference));
    }

    /** Whether the relay settled the rows it can settle at once and every other row is still unsettled. */
    private static boolean settledByRelay(RecoveryNode node, Map<String, WorkflowInstanceId> visits) {
        return "PUBLISHED".equals(node.rowState(visits.get("skips-sent")))
                && "PUBLISHED".equals(node.rowState(visits.get("skips-closed")))
                && "PUBLISHED".equals(node.rowState(visits.get("skips-expired")))
                && "DEAD_LETTER".equals(node.rowState(visits.get("skips-prepared")))
                && !node.graph
                        .observed()
                        .forEntry(node.entryId(visits.get("skips-failed-write")))
                        .isEmpty();
    }

    /** The state, reason and attempt of every row, and what the relay reported for it, for a failure message. */
    private static String describe(RecoveryNode node, Map<String, WorkflowInstanceId> visits) {
        StringBuilder text = new StringBuilder();
        visits.forEach((reference, id) -> {
            Row row = node.outbox(id);
            text.append("\n  ")
                    .append(reference)
                    .append(": ")
                    .append(row.getString("state"))
                    .append(" reason=")
                    .append(row.getString("skip_reason"))
                    .append(" attempt=")
                    .append(row.getInteger("attempt"))
                    .append(" reports=")
                    .append(node.graph.observed().forEntry(row.getLong("id")).size());
        });
        return text.toString();
    }

    private static boolean claimed(RecoveryNode node, long entry) {
        return node.count("SELECT count(*) FROM outbox WHERE id = $1 AND state = 'PROCESSING'", entry) == 1;
    }

    /** Runs the operator query for a window and returns the counts by reason, in the statement's order. */
    private static Map<String, Long> skips(RecoveryNode node, Instant from, Instant to, int retentionDays) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Row row : node.rows(
                SETTLED_SKIPS_BY_REASON,
                OffsetDateTime.ofInstant(from, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(to, ZoneOffset.UTC),
                retentionDays)) {
            counts.put(row.getString("skip_reason"), row.getLong("settled"));
        }
        return counts;
    }
}
