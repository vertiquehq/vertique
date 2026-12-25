// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * Validates the records of the paired claim-path experiment and applies its decision rules.
 *
 * <p>The experiment compares arm A, the production relay with notification and fallback polling, with arm B, the same
 * build plus the post-commit hint fixture. A run of one arm writes one record. The validator takes every record of the
 * experiment, rejects a report that cannot be trusted, and otherwise decides from the thresholds below. Whatever it
 * decides, the default stays notification with fallback polling: a report that meets every threshold only allows a
 * separate proposal to be reviewed, and the validator never enables, selects or configures anything.
 *
 * <h2>The records</h2>
 *
 * Each record is a Vert.x JSON object with these members, all required:
 * <ul>
 *   <li>{@code sourceRevision}: the commit both arms were built from;
 *   <li>{@code cell}: a name from {@link #HEALTHY_CELLS}, {@link #FAULT_CELLS} or {@link #CONTROL_CELLS};
 *   <li>{@code pair}: 1 to 6 for a measured cell, 1 for a control cell;
 *   <li>{@code arm}: {@code "A"} or {@code "B"}; {@code order}: {@code "AB"} or {@code "BA"}, alternating by pair;
 *   <li>{@code offered}, {@code committed}, {@code suppressed}, {@code unclaimed}, {@code completed}: counts of
 *       rows, where {@code completed + suppressed + unclaimed} must equal {@code committed};
 *   <li>{@code drained}: whether every row was drained or classified before the record was written;
 *   <li>{@code latencyMs}: {@code authorization} and {@code senderEntry}, each with {@code p50}, {@code p95} and
 *       {@code p99} in milliseconds, measured from the commit to the authorization and to the sender's entry;
 *   <li>{@code throughputPerSecond}, {@code dbCpuPerCommittedRow}, {@code queriesPerRow}, {@code ordinaryP99Ms},
 *       {@code ordinaryCompleted}, {@code ordinaryOldestAgeMs}, {@code oldestBacklogMs},
 *       {@code recoveryBacklogAfter60s}: the cost and ordinary-traffic measures;
 *   <li>{@code duplicateAttempts}, {@code distinctEffects}: counts;
 *   <li>{@code failures}: {@code safety}, {@code loss}, {@code capacity}, {@code fairness}, {@code ordering}, each a
 *       count of failures;
 *   <li>{@code clock}: {@code uncertaintyMs}, {@code negativeSamples}, {@code skewedSamples}.
 * </ul>
 *
 * <h2>The cells</h2>
 *
 * A complete report holds exactly one record for each arm of each pair of each measured cell, and one pair for each
 * control cell. The healthy cells are the steady open-loop rates and the burst; the fault cells are a disconnected
 * listener, the death of the writer after its commit and the contention of a third relay; the controls are the
 * deterministic expired and rolled-back runs.
 *
 * <h2>Rejection</h2>
 *
 * A report is rejected, and no threshold is applied, when a required record is missing, when a (cell, pair, arm)
 * appears twice, when a record lacks a required member, when a record's source revision differs from the expected one
 * or from another record's, when a record is not drained or does not account for every committed row, or when a record
 * has negative or skewed clock samples, when a number is not finite, when the expected revision is null or blank,
 * when a measured cell committed no row, when a record offered fewer rows than it committed, when the two arms of a
 * pair offered unequal rows, or when a pair's {@code order} is not {@code "AB"} for an odd pair and {@code "BA"} for
 * an even pair. A member that is JSON {@code null} is unmeasured and is rejected too. The problems list names each
 * reason.
 *
 * <h2>Thresholds</h2>
 *
 * A valid report is then compared cell by cell on its pairs. It passes only if every rule holds; a rule that fails
 * puts its family in {@link Decision#failed()}:
 * <ul>
 *   <li>{@link Family#LATENCY}: in every healthy cell the median over the pairs of the reduction of the sender-entry
 *       p99 from A to B is at least 20 percent of A's p99 and at least 2 ms, and the lower bound of the 95 percent
 *       paired bootstrap interval of that median reduction (10,000 resamples of run pairs, seeded by the caller) is
 *       above zero;
 *   <li>{@link Family#CLOCK}: no record's clock uncertainty exceeds 0.25 ms, and in every healthy cell the median
 *       reduction exceeds twice the largest uncertainty of the cell, so that uncertainty cannot obscure the gain;
 *   <li>{@link Family#THROUGHPUT}, {@link Family#DB_CPU}, {@link Family#QUERIES}: in every cell B's median paired
 *       value is within 5 percent of A's, as a loss of throughput or a rise of cost per committed row or queries per
 *       row;
 *   <li>{@link Family#ORDINARY}: the same 5 percent bound for the ordinary p99, the ordinary completed count and
 *       the oldest age of ordinary work;
 *   <li>{@link Family#RECOVERY}: in every fault cell B's recovery backlog after 60 seconds is no larger than A's;
 *   <li>{@link Family#DUPLICATES}: B's duplicate attempts do not exceed A's in any cell, and the distinct effects of
 *       the two arms are equal;
 *   <li>{@link Family#SAFETY}: every failure count of every record of both arms is zero, the {@code expired} control
 *       committed rows, suppressed every one and left no effect, and the {@code rolled-back} control committed no row,
 *       completed none and left no effect.
 * </ul>
 *
 * Missing evidence is a rejection, never a pass. A metric present as JSON {@code null} is unmeasured: the report
 * is rejected with a reason that names it, and cannot reach {@link Outcome#REVIEW_ONLY}.
 */
final class ClaimLatencyReportValidator {

    /** The healthy cells: open-loop 50 and 500 calls per second, and the 10,000-row burst. */
    static final List<String> HEALTHY_CELLS = List.of("steady-50", "steady-500", "burst-10000");

    /** The fault cells: the listener disconnected for 30 seconds, writer death after commit, a third relay. */
    static final List<String> FAULT_CELLS = List.of("listener-disconnected", "writer-death", "third-relay");

    /** The deterministic controls, each run as one pair. */
    static final List<String> CONTROL_CELLS = List.of("expired", "rolled-back");

    /** The number of paired runs of a measured cell. */
    static final int PAIRS = 6;

    /** The strategy every decision retains. */
    enum Strategy {
        /** Notification with fallback polling, the production default. */
        NOTIFICATION_WITH_POLLING
    }

    /** What the validator concluded. */
    enum Outcome {
        /** The report cannot be trusted; no threshold was applied. */
        REJECTED,
        /** The report is valid and fails at least one threshold family. */
        FAILED,
        /** The report is valid and meets every threshold; a separate proposal may be reviewed. Nothing is enabled. */
        REVIEW_ONLY
    }

    /** A family of thresholds. */
    enum Family {
        LATENCY,
        CLOCK,
        THROUGHPUT,
        DB_CPU,
        QUERIES,
        ORDINARY,
        RECOVERY,
        DUPLICATES,
        SAFETY
    }

    /**
     * The validator's decision.
     *
     * @param outcome  what was concluded
     * @param failed   the families whose thresholds failed; empty for a rejection and for {@link Outcome#REVIEW_ONLY}
     * @param problems why a report was rejected, or why each family failed; empty for {@link Outcome#REVIEW_ONLY}
     */
    record Decision(Outcome outcome, Set<Family> failed, List<String> problems) {

        /** The strategy kept, whatever the outcome: notification with fallback polling. */
        Strategy retained() {
            return Strategy.NOTIFICATION_WITH_POLLING;
        }
    }

    private ClaimLatencyReportValidator() {}

    /**
     * Validates a report and decides.
     *
     * <p>The method checks the report as described in the class contract, then applies the thresholds, and always
     * returns a decision that retains the default. It never throws for a report that is merely incomplete or invalid:
     * that is {@link Outcome#REJECTED}. It is deterministic for the same records and seed.
     *
     * @param records        every record of the experiment, in any order
     * @param sourceRevision the revision both arms must have been built from
     * @param bootstrapSeed  the seed of the 10,000-resample paired bootstrap
     * @return the decision, never {@code null}
     */
    static Decision decide(List<JsonObject> records, String sourceRevision, long bootstrapSeed) {
        List<String> problems = new ArrayList<>();
        if (sourceRevision == null || sourceRevision.isBlank()) {
            problems.add("the expected source revision is null or blank");
            return new Decision(Outcome.REJECTED, Set.of(), List.copyOf(problems));
        }
        Map<String, Record> byKey = new LinkedHashMap<>();
        Map<String, String> orders = new HashMap<>();
        if (records == null || records.isEmpty()) {
            problems.add("the report holds no record");
        } else {
            for (int index = 0; index < records.size(); index++) {
                admit(records.get(index), index, sourceRevision, byKey, orders, problems);
            }
            requireComplete(byKey, problems);
            requireConsistent(byKey, problems);
        }
        if (!problems.isEmpty()) {
            return new Decision(Outcome.REJECTED, Set.of(), List.copyOf(problems));
        }
        return thresholds(byKey, bootstrapSeed);
    }

    // --- Validation ---

    private static final List<String> NUMBERS = List.of(
            "offered",
            "committed",
            "suppressed",
            "unclaimed",
            "completed",
            "throughputPerSecond",
            "dbCpuPerCommittedRow",
            "queriesPerRow",
            "ordinaryP99Ms",
            "ordinaryCompleted",
            "ordinaryOldestAgeMs",
            "oldestBacklogMs",
            "recoveryBacklogAfter60s",
            "duplicateAttempts",
            "distinctEffects");

    private static final List<String> FAILURES = List.of("safety", "loss", "capacity", "fairness", "ordering");

    private static final List<String> PERCENTILES = List.of("p50", "p95", "p99");

    private static final double CLOCK_LIMIT_MS = 0.25;
    private static final double LATENCY_SHARE = 0.20;
    private static final double LATENCY_FLOOR_MS = 2.0;
    private static final double COST_BOUND = 0.05;
    private static final int RESAMPLES = 10_000;

    /** One validated record with its numbers read out. */
    private record Record(String cell, int pair, String arm, JsonObject json) {

        double number(String member) {
            return json.getDouble(member);
        }

        double failures() {
            JsonObject failures = json.getJsonObject("failures");
            double total = 0;
            for (String name : FAILURES) {
                total += failures.getDouble(name);
            }
            return total;
        }

        double senderP99() {
            return json.getJsonObject("latencyMs").getJsonObject("senderEntry").getDouble("p99");
        }

        double uncertainty() {
            return json.getJsonObject("clock").getDouble("uncertaintyMs");
        }
    }

    private static void admit(
            JsonObject json,
            int index,
            String sourceRevision,
            Map<String, Record> byKey,
            Map<String, String> orders,
            List<String> problems) {
        String where = "record " + index;
        if (json == null) {
            problems.add(where + " is null");
            return;
        }
        List<String> own = new ArrayList<>();
        try {
            String cell = json.getString("cell");
            String arm = json.getString("arm");
            String order = json.getString("order");
            Integer pair = json.getInteger("pair");
            String revision = json.getString("sourceRevision");
            if (cell == null || arm == null || order == null || pair == null || revision == null) {
                own.add(where + " lacks sourceRevision, cell, pair, arm or order");
            } else {
                where = cell + " pair " + pair + " arm " + arm;
                if (!sourceRevision.equals(revision)) {
                    own.add(where + " was built from revision " + revision + ", not " + sourceRevision);
                }
                boolean control = CONTROL_CELLS.contains(cell);
                if (!HEALTHY_CELLS.contains(cell) && !FAULT_CELLS.contains(cell) && !control) {
                    own.add(where + " names an unknown cell");
                }
                if (pair < 1 || pair > (control ? 1 : PAIRS)) {
                    own.add(where + " has a pair outside the cell's pairs");
                }
                if (!arm.equals("A") && !arm.equals("B")) {
                    own.add(where + " has an unknown arm");
                }
                if (!order.equals("AB") && !order.equals("BA")) {
                    own.add(where + " has an unknown order");
                } else {
                    String expected = pair % 2 == 1 ? "AB" : "BA";
                    if (!order.equals(expected)) {
                        own.add(where + " has order " + order + " but pair " + pair + " must be " + expected);
                    }
                    String seen = orders.putIfAbsent(cell + "|" + pair, order);
                    if (seen != null && !seen.equals(order)) {
                        own.add(where + " has a different order than the other arm of its pair");
                    }
                }
                checkMembers(json, where, own);
            }
            if (own.isEmpty()) {
                String key = cell + "|" + pair + "|" + arm;
                if (byKey.putIfAbsent(key, new Record(cell, pair, arm, json)) != null) {
                    own.add(where + " appears more than once");
                }
            }
        } catch (ClassCastException failure) {
            own.add(where + " has a member of the wrong type");
        }
        problems.addAll(own);
    }

    private static void checkMembers(JsonObject json, String where, List<String> problems) {
        for (String name : NUMBERS) {
            Object value = json.getValue(name);
            if (value == null && json.containsKey(name)) {
                problems.add(where + " has the unmeasured metric " + name + ", which is missing evidence");
            } else if (!(value instanceof Number number)) {
                problems.add(where + " lacks the number " + name);
            } else if (number.doubleValue() < 0 || !Double.isFinite(number.doubleValue())) {
                problems.add(where + " has a negative or non-finite " + name);
            }
        }
        if (!Boolean.TRUE.equals(json.getValue("drained"))) {
            problems.add(where + " was not drained");
        }
        JsonObject latency = json.getJsonObject("latencyMs");
        for (String kind : List.of("authorization", "senderEntry")) {
            JsonObject one = latency == null ? null : latency.getJsonObject(kind);
            for (String name : PERCENTILES) {
                Object value = one == null ? null : one.getValue(name);
                if (value == null && one != null && one.containsKey(name)) {
                    problems.add(where + " has the unmeasured metric latencyMs." + kind + "." + name
                            + ", which is missing evidence");
                } else if (!(value instanceof Number number)) {
                    problems.add(where + " lacks the latency " + kind + "." + name);
                } else if (!Double.isFinite(number.doubleValue())) {
                    problems.add(where + " has a non-finite latency " + kind + "." + name);
                } else if (number.doubleValue() < 0) {
                    problems.add(where + " has a negative latency " + kind + "." + name);
                }
            }
        }
        JsonObject failures = json.getJsonObject("failures");
        for (String name : FAILURES) {
            Object value = failures == null ? null : failures.getValue(name);
            if (value == null && failures != null && failures.containsKey(name)) {
                problems.add(where + " has the unmeasured metric failures." + name + ", which is missing evidence");
            } else if (value instanceof Number number && !Double.isFinite(number.doubleValue())) {
                problems.add(where + " has a non-finite failure count " + name);
            } else if (!(value instanceof Number number) || number.doubleValue() < 0) {
                problems.add(where + " lacks the failure count " + name);
            }
        }
        JsonObject clock = json.getJsonObject("clock");
        for (String name : List.of("uncertaintyMs", "negativeSamples", "skewedSamples")) {
            Object value = clock == null ? null : clock.getValue(name);
            if (value == null && clock != null && clock.containsKey(name)) {
                problems.add(where + " has the unmeasured metric clock." + name + ", which is missing evidence");
            } else if (value instanceof Number number && !Double.isFinite(number.doubleValue())) {
                problems.add(where + " has a non-finite clock member " + name);
            } else if (!(value instanceof Number)) {
                problems.add(where + " lacks the clock member " + name);
            }
        }
        if (clock != null
                && clock.getValue("negativeSamples") instanceof Number negative
                && negative.doubleValue() > 0) {
            problems.add(where + " has negative clock samples");
        }
        if (clock != null && clock.getValue("skewedSamples") instanceof Number skewed && skewed.doubleValue() > 0) {
            problems.add(where + " has skewed clock samples");
        }
        if (problems.isEmpty()
                && json.getDouble("completed") + json.getDouble("suppressed") + json.getDouble("unclaimed")
                        != json.getDouble("committed")) {
            problems.add(where + " does not account for every committed row");
        }
    }

    private static void requireComplete(Map<String, Record> byKey, List<String> problems) {
        for (String cell : cells()) {
            int pairs = CONTROL_CELLS.contains(cell) ? 1 : PAIRS;
            for (int pair = 1; pair <= pairs; pair++) {
                for (String arm : List.of("A", "B")) {
                    if (!byKey.containsKey(cell + "|" + pair + "|" + arm)) {
                        problems.add("missing record: " + cell + " pair " + pair + " arm " + arm);
                    }
                }
            }
        }
    }

    /** Cross-record rules: a measured cell committed rows, offered covers committed, the arms of a pair offered alike. */
    private static void requireConsistent(Map<String, Record> byKey, List<String> problems) {
        for (Record record : byKey.values()) {
            String where = record.cell + " pair " + record.pair + " arm " + record.arm;
            if (!CONTROL_CELLS.contains(record.cell) && record.number("committed") == 0) {
                problems.add(where + " committed no row in a measured cell");
            }
            if (record.number("offered") < record.number("committed")) {
                problems.add(where + " offered fewer rows than it committed");
            }
            if (record.arm.equals("A")) {
                Record other = byKey.get(record.cell + "|" + record.pair + "|B");
                if (other != null && other.number("offered") != record.number("offered")) {
                    problems.add(record.cell + " pair " + record.pair + " offered unequal rows in its two arms");
                }
            }
        }
    }

    private static List<String> cells() {
        List<String> all = new ArrayList<>(HEALTHY_CELLS);
        all.addAll(FAULT_CELLS);
        all.addAll(CONTROL_CELLS);
        return all;
    }

    // --- Thresholds ---

    private static Decision thresholds(Map<String, Record> byKey, long seed) {
        Map<Family, List<String>> failed = new EnumMap<>(Family.class);
        SplittableRandom random = new SplittableRandom(seed);

        for (Record record : byKey.values()) {
            if (record.uncertainty() > CLOCK_LIMIT_MS) {
                fail(
                        failed,
                        Family.CLOCK,
                        record.cell + " pair " + record.pair + " arm " + record.arm + ": clock uncertainty "
                                + record.uncertainty() + " ms exceeds " + CLOCK_LIMIT_MS + " ms");
            }
            if (record.failures() > 0) {
                fail(
                        failed,
                        Family.SAFETY,
                        record.cell + " pair " + record.pair + " arm " + record.arm + ": " + (long) record.failures()
                                + " safety, loss, capacity, fairness or ordering failures");
            }
        }

        for (Record record : byKey.values()) {
            if (record.cell.equals("expired")
                    && !(record.number("committed") > 0
                            && record.number("suppressed") == record.number("committed")
                            && record.number("completed") == 0
                            && record.number("distinctEffects") == 0)) {
                fail(
                        failed,
                        Family.SAFETY,
                        "expired arm " + record.arm + ": the control must suppress every committed row and send none");
            }
            if (record.cell.equals("rolled-back")
                    && !(record.number("committed") == 0
                            && record.number("completed") == 0
                            && record.number("distinctEffects") == 0)) {
                fail(
                        failed,
                        Family.SAFETY,
                        "rolled-back arm " + record.arm + ": the control must commit no row and send none");
            }
        }

        for (String cell : cells()) {
            List<Record> a = arm(byKey, cell, "A");
            List<Record> b = arm(byKey, cell, "B");
            if (HEALTHY_CELLS.contains(cell)) {
                latency(cell, a, b, random, failed);
            }
            lowerIsBetter(failed, Family.DB_CPU, cell, "dbCpuPerCommittedRow", a, b);
            lowerIsBetter(failed, Family.QUERIES, cell, "queriesPerRow", a, b);
            higherIsBetter(failed, Family.THROUGHPUT, cell, "throughputPerSecond", a, b);
            lowerIsBetter(failed, Family.ORDINARY, cell, "ordinaryP99Ms", a, b);
            lowerIsBetter(failed, Family.ORDINARY, cell, "ordinaryOldestAgeMs", a, b);
            higherIsBetter(failed, Family.ORDINARY, cell, "ordinaryCompleted", a, b);
            if (FAULT_CELLS.contains(cell)
                    && median(values(b, "recoveryBacklogAfter60s")) > median(values(a, "recoveryBacklogAfter60s"))) {
                fail(failed, Family.RECOVERY, cell + ": the recovery backlog after 60 s is worse in arm B");
            }
            double duplicatesA = sum(values(a, "duplicateAttempts"));
            double duplicatesB = sum(values(b, "duplicateAttempts"));
            double committedA = sum(values(a, "committed"));
            double committedB = sum(values(b, "committed"));
            double rateA = committedA == 0 ? 0 : duplicatesA / committedA;
            double rateB = committedB == 0 ? 0 : duplicatesB / committedB;
            if (rateB > rateA || duplicatesB > duplicatesA) {
                fail(failed, Family.DUPLICATES, cell + ": arm B has more duplicate attempts than arm A");
            }
            if (sum(values(a, "distinctEffects")) != sum(values(b, "distinctEffects"))) {
                fail(failed, Family.DUPLICATES, cell + ": the distinct effects of the two arms differ");
            }
        }

        if (failed.isEmpty()) {
            return new Decision(Outcome.REVIEW_ONLY, Set.of(), List.of());
        }
        List<String> problems = failed.values().stream().flatMap(List::stream).toList();
        return new Decision(Outcome.FAILED, Set.copyOf(failed.keySet()), problems);
    }

    private static void latency(
            String cell, List<Record> a, List<Record> b, SplittableRandom random, Map<Family, List<String>> failed) {
        double[] reductions = new double[a.size()];
        double largestUncertainty = 0;
        for (int index = 0; index < a.size(); index++) {
            reductions[index] = a.get(index).senderP99() - b.get(index).senderP99();
            largestUncertainty = Math.max(largestUncertainty, a.get(index).uncertainty());
            largestUncertainty = Math.max(largestUncertainty, b.get(index).uncertainty());
        }
        double medianReduction = median(reductions);
        double baseline = median(a.stream().mapToDouble(Record::senderP99).toArray());
        if (medianReduction < LATENCY_SHARE * baseline || medianReduction < LATENCY_FLOOR_MS) {
            fail(
                    failed,
                    Family.LATENCY,
                    cell + ": the median sender-entry p99 reduction " + medianReduction
                            + " ms is under " + (int) (LATENCY_SHARE * 100) + "% of " + baseline + " ms or under "
                            + LATENCY_FLOOR_MS + " ms");
        }
        double lower = bootstrapLowerBound(reductions, random);
        if (!(lower > 0)) {
            fail(
                    failed,
                    Family.LATENCY,
                    cell + ": the paired 95% bootstrap lower bound " + lower + " ms is not above zero");
        }
        if (medianReduction <= 2 * largestUncertainty) {
            fail(
                    failed,
                    Family.CLOCK,
                    cell + ": the median reduction " + medianReduction
                            + " ms does not exceed twice the clock uncertainty " + largestUncertainty + " ms");
        }
    }

    /** The 2.5th percentile of the median of resampled run pairs. */
    private static double bootstrapLowerBound(double[] reductions, SplittableRandom random) {
        double[] medians = new double[RESAMPLES];
        double[] sample = new double[reductions.length];
        for (int round = 0; round < RESAMPLES; round++) {
            for (int index = 0; index < sample.length; index++) {
                sample[index] = reductions[random.nextInt(reductions.length)];
            }
            medians[round] = median(sample);
        }
        Arrays.sort(medians);
        return medians[(int) Math.floor(0.025 * RESAMPLES)];
    }

    private static void lowerIsBetter(
            Map<Family, List<String>> failed,
            Family family,
            String cell,
            String member,
            List<Record> a,
            List<Record> b) {
        double base = median(values(a, member));
        double other = median(values(b, member));
        if (other > base * (1 + COST_BOUND)) {
            fail(failed, family, cell + ": " + member + " rose from " + base + " to " + other);
        }
    }

    private static void higherIsBetter(
            Map<Family, List<String>> failed,
            Family family,
            String cell,
            String member,
            List<Record> a,
            List<Record> b) {
        double base = median(values(a, member));
        double other = median(values(b, member));
        if (other < base * (1 - COST_BOUND)) {
            fail(failed, family, cell + ": " + member + " fell from " + base + " to " + other);
        }
    }

    private static void fail(Map<Family, List<String>> failed, Family family, String reason) {
        failed.computeIfAbsent(family, ignored -> new ArrayList<>()).add(family + ": " + reason);
    }

    private static List<Record> arm(Map<String, Record> byKey, String cell, String arm) {
        return byKey.values().stream()
                .filter(record -> record.cell.equals(cell) && record.arm.equals(arm))
                .sorted(Comparator.comparingInt(record -> record.pair))
                .toList();
    }

    private static double[] values(List<Record> records, String member) {
        return records.stream().mapToDouble(record -> record.number(member)).toArray();
    }

    private static double sum(double[] values) {
        return Arrays.stream(values).sum();
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
    }
}
