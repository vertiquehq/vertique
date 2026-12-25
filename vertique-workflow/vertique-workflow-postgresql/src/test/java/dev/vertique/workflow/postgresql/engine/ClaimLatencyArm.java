// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.AdmissionRig.await;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.postgresql.CommitHintFixture;
import dev.vertique.workflow.postgresql.engine.ClaimLatencyReportValidator.Decision;
import dev.vertique.workflow.postgresql.engine.ClaimPathNode.Seed;
import dev.vertique.workflow.postgresql.engine.ClaimPathNode.Settings;
import dev.vertique.workflow.postgresql.engine.ClaimPathNode.Written;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The per-arm entry point of the claim-path experiment on a configured deployment.
 *
 * <p>The experiment runs one arm of one pair of one cell per invocation, so that every fork stays within its time
 * limit. It runs only when the system property {@value #PROPERTY} is {@code arm}; the ordinary test run never enters it.
 * When it is requested the integration test runs this entry point instead of the short control.
 */
final class ClaimLatencyArm {

    /** The system property that requests the arm run. */
    static final String PROPERTY = "parcel.benchmark";

    /** The value of {@link #PROPERTY} that requests it. */
    static final String REQUESTED = "arm";

    private ClaimLatencyArm() {}

    /** Whether the arm run is requested by the system property. */
    static boolean requested() {
        return REQUESTED.equals(System.getProperty(PROPERTY));
    }

    /**
     * Runs one bounded arm: one warm-up, one measured sample and one drain, within 1,200 seconds, and writes the
     * record of the run into the report directory.
     *
     * <p>The arm, the cell, the pair, the topology and the report directory come from the environment variables
     * {@code PARCEL_ARM} ({@code A} or {@code B}), {@code PARCEL_CELL}, {@code PARCEL_PAIR} (1 to 6),
     * {@code PARCEL_TOPOLOGY} (the path of the deployment file) and {@code PARCEL_REPORT_DIR}. A missing or invalid
     * variable fails the run before any load. The record has the members {@link ClaimLatencyReportValidator}
     * documents, with the actual versions, topology, clock offset, effective settings, seed and commit of the run
     * stored beside it, and a raw record of every sample kept for the archive. Arm B installs the commit hint fixture
     * on the writer node; arm A runs the production relay unchanged. Production code and defaults are never changed.
     *
     * @param vertx the Vert.x instance of the run
     * @param db    the database of the configured deployment
     * @throws Exception if the run cannot complete
     */
    static void run(Vertx vertx, PostgresContainer db) throws Exception {
        Instant started = Instant.now();
        Instant limit = started.plus(RUN_LIMIT);
        Environment env = Environment.read(System::getenv);
        Plan plan = Plan.of(env.cell());
        Path runFile = env.reportDir().resolve(name("run", env) + ".json");
        Path rawFile = env.reportDir().resolve(name("raw", env) + ".json");
        for (Path file : List.of(runFile, rawFile)) {
            if (Files.exists(file)) {
                throw new IllegalStateException("The record file " + file
                        + " already exists; refusing to overwrite it. Remove it or use a" + " new report directory");
            }
        }
        String revision = env.revision();

        Map<String, Object> versions = new HashMap<>();
        Vertx rivalVertx = plan.rival() ? Vertx.vertx() : null;
        Settings settings = new Settings(POLL_MS, BATCH, true, true);
        try (ClaimPathNode node = new ClaimPathNode(vertx, db, settings);
                ClaimPathNode rival = plan.rival()
                        ? new ClaimPathNode(rivalVertx, db, new Settings(POLL_MS, BATCH, false, false))
                        : null) {
            Run run = new Run(env, plan, node, rival, limit, new Random(env.seed()));
            versions.put(
                    "postgresql", node.rows("SHOW server_version").getFirst().getString(0));
            versions.put("java", Runtime.version().toString());
            run.execute();
            JsonObject record = run.record(revision, versions, started);
            writeNew(runFile, record);
            writeNew(rawFile, run.raw());
            if (!run.drained()) {
                throw new IllegalStateException("The arm did not drain every row within " + RUN_LIMIT.toSeconds()
                        + " s (" + run.undrainedReason()
                        + "); its record was written with drained=false and will be rejected");
            }
        } finally {
            if (rivalVertx != null) await(rivalVertx.close());
        }
        decideIfLast(env, revision);
    }

    // --- Settings of the run ---

    private static final Duration RUN_LIMIT = Duration.ofSeconds(1_200);
    private static final long POLL_MS = 1_000L;
    private static final int BATCH = 32;
    private static final int INFLIGHT = 256;
    private static final int WRITERS = 5;
    private static final double ORDINARY_SHARE = 0.10;
    private static final long DEFAULT_BOOTSTRAP_SEED = 20_260_101L;
    private static final int EXPECTED_RECORDS = 76;

    /** What the cell asks of a run. */
    private record Plan(
            String cell,
            double rate,
            int burst,
            Duration warmup,
            Duration sample,
            boolean fault,
            boolean listenerLoss,
            boolean writerDeath,
            boolean rival,
            boolean expired,
            boolean rolledBack) {

        static Plan of(String cell) {
            Duration longWarmup = Duration.ofMinutes(2);
            Duration longSample = Duration.ofMinutes(10);
            Duration faultWarmup = Duration.ofSeconds(60);
            Duration faultSample = Duration.ofMinutes(2);
            return switch (cell) {
                case "steady-50" ->
                    new Plan(cell, 50, 0, longWarmup, longSample, false, false, false, false, false, false);
                case "steady-500" ->
                    new Plan(cell, 500, 0, longWarmup, longSample, false, false, false, false, false, false);
                case "burst-10000" ->
                    new Plan(
                            cell,
                            0,
                            10_000,
                            Duration.ofSeconds(20),
                            Duration.ZERO,
                            false,
                            false,
                            false,
                            false,
                            false,
                            false);
                case "listener-disconnected" ->
                    new Plan(cell, 200, 0, faultWarmup, faultSample, true, true, false, false, false, false);
                case "writer-death" ->
                    new Plan(cell, 200, 0, faultWarmup, faultSample, true, false, true, false, false, false);
                case "third-relay" ->
                    new Plan(cell, 200, 0, faultWarmup, faultSample, true, false, false, true, false, false);
                case "expired" ->
                    new Plan(cell, 0, 100, Duration.ZERO, Duration.ZERO, false, false, false, false, true, false);
                case "rolled-back" ->
                    new Plan(cell, 0, 100, Duration.ZERO, Duration.ZERO, false, false, false, false, false, true);
                default -> throw new IllegalArgumentException("Unknown cell " + cell);
            };
        }
    }

    /** The validated environment of one invocation. */
    private record Environment(
            String arm, String cell, int pair, Path topologyFile, JsonObject topology, Path reportDir) {

        static Environment read(Function<String, String> env) {
            List<String> problems = new ArrayList<>();
            String arm = env.apply("PARCEL_ARM");
            if (!"A".equals(arm) && !"B".equals(arm)) problems.add("PARCEL_ARM must be A or B, got " + quote(arm));
            String cell = env.apply("PARCEL_CELL");
            List<String> known = new ArrayList<>(ClaimLatencyReportValidator.HEALTHY_CELLS);
            known.addAll(ClaimLatencyReportValidator.FAULT_CELLS);
            known.addAll(ClaimLatencyReportValidator.CONTROL_CELLS);
            if (cell == null || !known.contains(cell)) {
                problems.add("PARCEL_CELL must be one of " + known + ", got " + quote(cell));
            }
            int pair = 0;
            String rawPair = env.apply("PARCEL_PAIR");
            try {
                pair = Integer.parseInt(rawPair == null ? "" : rawPair.trim());
                int most = cell != null && ClaimLatencyReportValidator.CONTROL_CELLS.contains(cell)
                        ? 1
                        : ClaimLatencyReportValidator.PAIRS;
                if (pair < 1 || pair > most) problems.add("PARCEL_PAIR must be 1 to " + most + ", got " + pair);
            } catch (NumberFormatException failure) {
                problems.add("PARCEL_PAIR must be a number from 1 to " + ClaimLatencyReportValidator.PAIRS + ", got "
                        + quote(rawPair));
            }
            Path topologyFile = null;
            JsonObject topology = null;
            String rawTopology = env.apply("PARCEL_TOPOLOGY");
            if (rawTopology == null || rawTopology.isBlank()) {
                problems.add("PARCEL_TOPOLOGY must name the deployment file");
            } else {
                topologyFile = Path.of(rawTopology);
                try {
                    topology = new JsonObject(Files.readString(topologyFile, StandardCharsets.UTF_8));
                    if (!(topology.getValue("clockUncertaintyMs") instanceof Number)) {
                        problems.add("the topology file lacks the number clockUncertaintyMs");
                    }
                } catch (IOException | RuntimeException failure) {
                    problems.add("PARCEL_TOPOLOGY " + quote(rawTopology) + " is not a readable JSON object: "
                            + failure.getClass().getSimpleName());
                }
            }
            Path reportDir = null;
            String rawDir = env.apply("PARCEL_REPORT_DIR");
            if (rawDir == null || rawDir.isBlank()) {
                problems.add("PARCEL_REPORT_DIR must name the report directory");
            } else {
                reportDir = Path.of(rawDir);
                if (!Files.isDirectory(reportDir))
                    problems.add("PARCEL_REPORT_DIR " + quote(rawDir) + " is not a directory");
            }
            if (!problems.isEmpty()) {
                throw new IllegalStateException(
                        "The claim-path arm cannot start, invalid environment: " + String.join("; ", problems));
            }
            return new Environment(arm, cell, pair, topologyFile, topology, reportDir);
        }

        long seed() {
            return topology.getLong("seed", DEFAULT_BOOTSTRAP_SEED) + pair * 31L;
        }

        long bootstrapSeed() {
            return topology.getLong("bootstrapSeed", DEFAULT_BOOTSTRAP_SEED);
        }

        double uncertaintyMs() {
            return topology.getDouble("clockUncertaintyMs");
        }

        String revision() {
            String declared = topology.getString("sourceRevision");
            if (declared != null && !declared.isBlank()) return declared;
            try {
                String dirty = git("status", "--porcelain");
                if (dirty != null && !dirty.isEmpty()) {
                    throw new IllegalStateException("The working tree is dirty, so its revision does not describe the"
                            + " build; commit or clean it, or set sourceRevision in the topology file");
                }
                String out = git("rev-parse", "HEAD");
                if (out != null && !out.isEmpty() && dirty != null) return out;
            } catch (IOException | InterruptedException failure) {
                if (failure instanceof InterruptedException)
                    Thread.currentThread().interrupt();
            }
            throw new IllegalStateException(
                    "The source revision is unknown: set sourceRevision in the topology file or run inside the checkout");
        }

        private static String git(String... arguments) throws IOException, InterruptedException {
            List<String> command = new ArrayList<>(List.of("git"));
            command.addAll(List.of(arguments));
            Process process =
                    new ProcessBuilder(command).redirectErrorStream(true).start();
            String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return process.waitFor() == 0 ? out : null;
        }

        private static String quote(String value) {
            return value == null ? "nothing" : "'" + value + "'";
        }
    }

    private static String name(String kind, Environment env) {
        return kind + "-" + env.cell() + "-" + env.pair() + "-" + env.arm();
    }

    /** One row the arm committed. */
    private record Tracked(String reference, long entryId, Instant committedBefore, boolean ordinary) {}

    // --- One run ---

    private static final class Run {
        private final Environment env;
        private final Plan plan;
        private final ClaimPathNode node;
        private final ClaimPathNode rival;
        private final Instant limit;
        private final Random random;
        private final CommitHintFixture fixture;
        private final ConcurrentLinkedQueue<Tracked> rows = new ConcurrentLinkedQueue<>();
        private final AtomicInteger offered = new AtomicInteger();
        private final AtomicInteger counter = new AtomicInteger();
        private final AtomicLong stray = new AtomicLong();
        private final Semaphore inflight = new Semaphore(INFLIGHT);
        private final ExecutorService writers = Executors.newFixedThreadPool(WRITERS);
        private Instant sampleStart;
        private Instant sampleEnd;
        private long backlogAt60s;
        private boolean drained;
        private double[] databaseCounters;
        private double[] databaseDelta;
        private List<RowOutcome> outcomes = List.of();
        private String undrainedReason;

        Run(Environment env, Plan plan, ClaimPathNode node, ClaimPathNode rival, Instant limit, Random random) {
            this.env = env;
            this.plan = plan;
            this.node = node;
            this.rival = rival;
            this.limit = limit;
            this.random = random;
            this.fixture = env.arm().equals("B") ? new CommitHintFixture(node.relay, BATCH) : null;
        }

        boolean drained() {
            return drained;
        }

        String undrainedReason() {
            return undrainedReason;
        }

        /** Thrown when the run passes its time limit; the run still writes its record. */
        private static final class RunLimitExceeded extends RuntimeException {
            RunLimitExceeded(String message) {
                super(message);
            }
        }

        private Duration remaining(String stage) {
            Duration left = Duration.between(Instant.now(), limit);
            if (left.isNegative() || left.isZero()) {
                throw new RunLimitExceeded("the " + RUN_LIMIT.toSeconds() + " s limit passed during " + stage);
            }
            return left;
        }

        void execute() throws Exception {
            try {
                try {
                    measure();
                } catch (RunLimitExceeded exceeded) {
                    drained = false;
                    undrainedReason = exceeded.getMessage();
                }
                if (databaseCounters == null) databaseCounters = new double[2];
                if (databaseDelta == null) databaseDelta = delta(databaseCounters, databaseCounters());
                outcomes = outcomes();
                if (!drained && undrainedReason == null) {
                    undrainedReason = "rows were still unsettled when the limit passed";
                }
            } finally {
                writers.shutdownNow();
            }
        }

        private void measure() throws Exception {
            {
                warmUp();
                databaseCounters = databaseCounters();
                sampleStart = node.databaseNow();
                if (plan.listenerLoss()) node.suspendNotifications();
                if (plan.burst() > 0) {
                    submitAll(plan.burst());
                } else {
                    openLoop(plan.sample());
                }
                awaitWriters();
                sampleEnd = node.databaseNow();
                if (backlogAt60s < 0) backlogAt60s = unentered();
                drained = drain();
                databaseDelta = delta(databaseCounters, databaseCounters());
            }
        }

        private void warmUp() throws Exception {
            if (plan.warmup().isZero()) return;
            if (plan.burst() > 0) {
                for (int index = 0; index < 200; index++) submitOne(false);
            } else {
                openLoopWarmup(plan.warmup());
            }
            awaitWriters();
            rows.clear();
            offered.set(0);
            node.drain();
            backlogAt60s = -1;
        }

        private void openLoopWarmup(Duration length) throws InterruptedException {
            long gap = (long) (1_000_000_000L / plan.rate());
            long begin = System.nanoTime();
            long end = begin + length.toNanos();
            for (long next = begin; next < end; next += gap) {
                remaining("the warmup");
                pause(next);
                if (inflight.tryAcquire()) submitTask(false);
            }
        }

        private void openLoop(Duration length) throws InterruptedException {
            long gap = (long) (1_000_000_000L / plan.rate());
            long begin = System.nanoTime();
            long end = begin + length.toNanos();
            for (long next = begin; next < end; next += gap) {
                remaining("the sample");
                pause(next);
                offered.incrementAndGet();
                if (inflight.tryAcquire()) submitTask(true);
                if (backlogAt60s < 0 && System.nanoTime() - begin >= 60_000_000_000L) backlogAt60s = unentered();
            }
        }

        private void submitAll(int count) throws InterruptedException {
            for (int index = 0; index < count; index++) {
                offered.incrementAndGet();
                acquireSlot("the burst");
                submitTask(true);
            }
        }

        private void submitOne(boolean track) throws InterruptedException {
            acquireSlot("the warmup");
            submitTask(track);
        }

        private void acquireSlot(String stage) throws InterruptedException {
            if (!inflight.tryAcquire(remaining(stage).toMillis(), TimeUnit.MILLISECONDS)) {
                throw new RunLimitExceeded("the " + RUN_LIMIT.toSeconds() + " s limit passed during " + stage);
            }
        }

        private void awaitWriters() throws InterruptedException {
            if (!inflight.tryAcquire(
                    INFLIGHT, remaining("the wait for the writers").toMillis(), TimeUnit.MILLISECONDS)) {
                throw new RunLimitExceeded(
                        "the " + RUN_LIMIT.toSeconds() + " s limit passed while the writers were still running");
            }
            inflight.release(INFLIGHT);
        }

        private static void pause(long untilNanos) throws InterruptedException {
            long wait = untilNanos - System.nanoTime();
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
        }

        private void submitTask(boolean track) {
            boolean ordinary = random.nextDouble() < ORDINARY_SHARE;
            String reference = "arm-" + env.cell() + "-" + counter.incrementAndGet();
            writers.submit(() -> {
                try {
                    writeOne(reference, ordinary, track);
                } catch (RuntimeException failure) {
                    stray.incrementAndGet();
                } finally {
                    inflight.release();
                }
            });
        }

        private void writeOne(String reference, boolean ordinary, boolean track) {
            remaining("seeding");
            node.script(reference, false);
            if (rival != null) rival.script(reference, false);
            Seed seed = node.seed(reference);
            boolean hinted = fixture != null && !ordinary && !plan.writerDeath();
            CommitHintFixture.Write write =
                    await(hinted ? fixture.begin(node.pool) : CommitHintFixture.beginUnhinted(node.pool));
            Duration budget = plan.expired() ? Duration.ofSeconds(1) : Duration.ofSeconds(10);
            Written written = node.writeBounded(write, seed, budget);
            if (plan.rolledBack()) {
                await(write.rollback());
                return;
            }
            if (plan.expired())
                node.untilDatabaseReaches(written.write().expiresAt().plusMillis(200));
            await(write.commit());
            if (track) {
                rows.add(new Tracked(reference, written.write().entryId(), write.databaseTimeBeforeCommit(), ordinary));
            }
        }

        // --- Measuring ---

        private long unentered() {
            return rows.stream().filter(row -> entered(row.reference()) == null).count();
        }

        private Instant entered(String reference) {
            Instant first = node.enteredAt(reference);
            Instant other = rival == null ? null : rival.enteredAt(reference);
            if (first == null) return other;
            return other == null || first.isBefore(other) ? first : other;
        }

        private int calls(String reference) {
            return node.calls(reference) + (rival == null ? 0 : rival.calls(reference));
        }

        private long effects(String reference) {
            return node.effects(reference) + (rival == null ? 0 : rival.effects(reference));
        }

        private boolean drain() {
            node.wake();
            while (Instant.now().isBefore(limit)) {
                if (node.unclassified() == 0) return true;
                node.wake();
                try {
                    TimeUnit.MILLISECONDS.sleep(50);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return node.unclassified() == 0;
        }

        private double[] databaseCounters() {
            Row row = node.rows("""
                            SELECT xact_commit + xact_rollback AS transactions,
                                   tup_returned + tup_fetched + tup_inserted + tup_updated + tup_deleted AS tuples
                            FROM pg_stat_database WHERE datname = current_database()
                            """).getFirst();
            return new double[] {row.getLong("transactions"), row.getLong("tuples")};
        }

        private static double[] delta(double[] before, double[] after) {
            return new double[] {after[0] - before[0], after[1] - before[1]};
        }

        /** What the database says of one committed row, joined with what the target saw. */
        private record RowOutcome(
                Tracked row,
                String state,
                String skipReason,
                Instant claimedAt,
                Instant entered,
                int calls,
                long effects) {}

        private List<RowOutcome> outcomes() {
            Map<Long, Row> byId = new HashMap<>();
            node.rows(
                            "SELECT id, state, skip_reason, claimed_at FROM outbox WHERE destination_type = $1"
                                    + " AND expires_at IS NOT NULL",
                            ClaimPathNode.BOUNDED_TYPE)
                    .forEach(row -> byId.put(row.getLong("id"), row));
            List<RowOutcome> result = new ArrayList<>();
            for (Tracked tracked : rows) {
                Row found = byId.get(tracked.entryId());
                result.add(new RowOutcome(
                        tracked,
                        found == null ? "MISSING" : found.getString("state"),
                        found == null ? null : found.getString("skip_reason"),
                        found == null || found.getOffsetDateTime("claimed_at") == null
                                ? null
                                : found.getOffsetDateTime("claimed_at").toInstant(),
                        entered(tracked.reference()),
                        calls(tracked.reference()),
                        effects(tracked.reference())));
            }
            return result;
        }

        private static double ms(Instant from, Instant to) {
            return Duration.between(from, to).toNanos() / 1_000_000.0;
        }

        private static JsonObject percentiles(double[] values) {
            double[] sorted = values.clone();
            Arrays.sort(sorted);
            return new JsonObject()
                    .put("p50", rank(sorted, 0.50))
                    .put("p95", rank(sorted, 0.95))
                    .put("p99", rank(sorted, 0.99));
        }

        private static double rank(double[] sorted, double quantile) {
            if (sorted.length == 0) return 0;
            int index = (int) Math.ceil(quantile * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
        }

        JsonObject record(String revision, Map<String, Object> versions, Instant started) {
            List<Double> authorization = new ArrayList<>();
            List<Double> sender = new ArrayList<>();
            List<Double> ordinary = new ArrayList<>();
            int completed = 0;
            int suppressed = 0;
            int unclaimed = 0;
            int ordinaryCompleted = 0;
            long duplicates = 0;
            long distinct = 0;
            long unsafe = 0;
            long lost = 0;
            long negative = 0;
            long skewed = 0;
            double oldest = 0;
            double ordinaryOldest = 0;
            double span = Math.max(1, Duration.between(started, Instant.now()).toSeconds());
            Instant now = node.databaseNow();
            for (RowOutcome outcome : outcomes) {
                Tracked row = outcome.row();
                boolean sent =
                        outcome.calls() > 0 && "PUBLISHED".equals(outcome.state()) && outcome.skipReason() == null;
                boolean skipped = "PUBLISHED".equals(outcome.state()) && outcome.skipReason() != null;
                if (sent) completed++;
                else if (skipped) suppressed++;
                else unclaimed++;
                duplicates += Math.max(0, outcome.calls() - 1);
                distinct += outcome.effects();
                if (outcome.effects() > 1) unsafe++;
                if ("MISSING".equals(outcome.state())) lost++;
                if (outcome.entered() != null) {
                    double toSender = ms(row.committedBefore(), outcome.entered());
                    Instant claim = outcome.claimedAt() == null ? outcome.entered() : outcome.claimedAt();
                    double toClaim = ms(row.committedBefore(), claim);
                    if (toSender < 0 || toClaim < 0) negative++;
                    if (toSender > span * 1_000) skewed++;
                    if (!skipped && toSender >= 0) {
                        (row.ordinary() ? ordinary : sender).add(toSender);
                        if (!row.ordinary()) authorization.add(Math.max(0, toClaim));
                    }
                    if (toSender >= 0) {
                        oldest = Math.max(oldest, toSender);
                        if (row.ordinary()) ordinaryOldest = Math.max(ordinaryOldest, toSender);
                    }
                } else if (!skipped) {
                    double age = ms(row.committedBefore(), now);
                    oldest = Math.max(oldest, age);
                    if (row.ordinary()) ordinaryOldest = Math.max(ordinaryOldest, age);
                }
                if (row.ordinary() && sent) ordinaryCompleted++;
            }
            int committed = outcomes.size();
            if (plan.rolledBack()) {
                long leaked = node.rows(
                                "SELECT count(*) AS n FROM outbox WHERE destination_type = $1 AND expires_at IS NOT NULL",
                                ClaimPathNode.BOUNDED_TYPE)
                        .getFirst()
                        .getLong("n");
                unsafe += leaked;
                if (fixture != null) unsafe += fixture.queued() + fixture.dropped();
            }
            double sampleSeconds = sampleStart == null || sampleEnd == null
                    ? span
                    : Math.max(0.001, Duration.between(sampleStart, sampleEnd).toNanos() / 1e9);
            double rows = Math.max(1, committed);
            JsonObject json = new JsonObject()
                    .put("sourceRevision", revision)
                    .put("cell", env.cell())
                    .put("pair", env.pair())
                    .put("arm", env.arm())
                    .put("order", env.pair() % 2 == 1 ? "AB" : "BA")
                    .put("offered", plan.rolledBack() ? offered.get() : Math.max(offered.get(), committed))
                    .put("committed", committed)
                    .put("suppressed", suppressed)
                    .put("unclaimed", unclaimed)
                    .put("completed", completed)
                    .put("drained", drained)
                    .put(
                            "latencyMs",
                            new JsonObject()
                                    .put("authorization", percentiles(toArray(authorization)))
                                    .put("senderEntry", percentiles(toArray(sender))))
                    .put("throughputPerSecond", completed / sampleSeconds)
                    .putNull("dbCpuPerCommittedRow")
                    .put("queriesPerRow", databaseDelta[0] / rows)
                    .putNull("ordinaryP99Ms")
                    .putNull("ordinaryCompleted")
                    .putNull("ordinaryOldestAgeMs")
                    .put("oldestBacklogMs", oldest)
                    .put("recoveryBacklogAfter60s", Math.max(0, backlogAt60s))
                    .put("duplicateAttempts", duplicates)
                    .put("distinctEffects", distinct)
                    .put(
                            "failures",
                            new JsonObject()
                                    .put("safety", unsafe)
                                    .put("loss", lost)
                                    .putNull("capacity")
                                    .putNull("fairness")
                                    .putNull("ordering"))
                    .put(
                            "clock",
                            new JsonObject()
                                    .put("uncertaintyMs", env.uncertaintyMs())
                                    .put("negativeSamples", negative)
                                    .put("skewedSamples", skewed));
            JsonObject settings = new JsonObject()
                    .put("pollingIntervalMs", POLL_MS)
                    .put("batchSize", BATCH)
                    .put("slots", BATCH)
                    .put("relays", plan.rival() ? 2 : 1)
                    .put("leaseTimeoutMs", 600_000)
                    .put("hintCapacity", fixture == null ? 0 : fixture.capacity())
                    .put("hintsQueued", fixture == null ? 0 : fixture.queued())
                    .put("hintsDropped", fixture == null ? 0 : fixture.dropped())
                    .put("ordinaryShare", ORDINARY_SHARE)
                    .put("writerShortfall", stray.get());
            JsonObject context = new JsonObject()
                    .put("versions", new JsonObject(new HashMap<>(versions)))
                    .put("topology", env.topology())
                    .put("clockOffsetMs", env.topology().getValue("clockOffsetMs"))
                    .put("effectiveSettings", settings)
                    .put("seed", env.seed())
                    .put("sourceRevision", revision)
                    .put("warmupSeconds", plan.warmup().toSeconds())
                    .put("elapsedSeconds", span)
                    .put("undrainedReason", undrainedReason)
                    .put(
                            "approximations",
                            new JsonArray()
                                    .add("commit time is the database clock read just before COMMIT")
                                    .add("unmeasured, written as null: dbCpuPerCommittedRow (needs host CPU of the"
                                            + " database host; tuple operations per row were observed but are not CPU)")
                                    .add("queriesPerRow is a proxy: transactions per committed row from"
                                            + " pg_stat_database, not statements")
                                    .add("unmeasured, written as null: ordinaryP99Ms, ordinaryCompleted,"
                                            + " ordinaryOldestAgeMs (no separate ordinary traffic is generated)")
                                    .add("unmeasured, written as null: failures.capacity, failures.fairness,"
                                            + " failures.ordering")
                                    .add("observed only, not a threshold input: tuple operations per committed row = "
                                            + (databaseDelta[1] / rows)));
            return json.put("context", context);
        }

        JsonObject raw() {
            JsonArray samples = new JsonArray();
            for (RowOutcome outcome : outcomes) {
                samples.add(new JsonObject()
                        .put("reference", outcome.row().reference())
                        .put("entryId", outcome.row().entryId())
                        .put("ordinary", outcome.row().ordinary())
                        .put("committedBefore", outcome.row().committedBefore().toString())
                        .put(
                                "claimedAt",
                                outcome.claimedAt() == null
                                        ? null
                                        : outcome.claimedAt().toString())
                        .put(
                                "enteredAt",
                                outcome.entered() == null
                                        ? null
                                        : outcome.entered().toString())
                        .put("state", outcome.state())
                        .put("skipReason", outcome.skipReason())
                        .put("calls", outcome.calls())
                        .put("effects", outcome.effects()));
            }
            return new JsonObject()
                    .put("cell", env.cell())
                    .put("pair", env.pair())
                    .put("arm", env.arm())
                    .put("rows", samples);
        }

        private static double[] toArray(List<Double> values) {
            return values.stream().mapToDouble(Double::doubleValue).toArray();
        }

        private static double[] sorted(List<Double> values) {
            double[] array = toArray(values);
            Arrays.sort(array);
            return array;
        }
    }

    // --- Records and the decision ---

    /** Writes a record that must not exist yet, so no earlier record is ever replaced. */
    private static void writeNew(Path file, JsonObject json) throws IOException {
        try {
            Files.writeString(file, json.encodePrettily(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        } catch (FileAlreadyExistsException exists) {
            throw new IllegalStateException(
                    "The record file " + file + " already exists; refusing to overwrite it", exists);
        }
    }

    private static void write(Path file, JsonObject json) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, json.encodePrettily(), StandardCharsets.UTF_8);
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    /** When the directory holds a complete report this was the last invocation: validate it and write the decision. */
    private static void decideIfLast(Environment env, String revision) throws IOException {
        List<JsonObject> records = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        int present = 0;
        try (Stream<Path> files = Files.list(env.reportDir())) {
            for (Path file : files.filter(path -> path.getFileName().toString().matches("run-.*\\.json"))
                    .sorted()
                    .toList()) {
                present++;
                try {
                    records.add(new JsonObject(Files.readString(file, StandardCharsets.UTF_8)));
                } catch (RuntimeException unparsable) {
                    unreadable.add(file.getFileName() + " is not a JSON object");
                }
            }
        }
        if (present < EXPECTED_RECORDS) return;
        Decision decision = ClaimLatencyReportValidator.decide(records, revision, env.bootstrapSeed());
        List<String> problems = new ArrayList<>(unreadable);
        problems.addAll(decision.problems());
        if (!unreadable.isEmpty()) {
            decision = new Decision(
                    ClaimLatencyReportValidator.Outcome.REJECTED, java.util.Set.of(), List.copyOf(problems));
        }
        JsonObject json = new JsonObject()
                .put("outcome", decision.outcome().name())
                .put(
                        "failed",
                        new JsonArray(decision.failed().stream()
                                .map(Enum::name)
                                .sorted()
                                .toList()))
                .put("problems", new JsonArray(decision.problems()))
                .put("retained", decision.retained().name())
                .put("records", present)
                .put("sourceRevision", revision)
                .put("note", "Passing permits a review only. Nothing is enabled and the default is unchanged.");
        write(env.reportDir().resolve("decision.json"), json);
    }
}
