<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Job Cron Module

> **Status:** Stable
> **Package:** `dev.vertique.job.cron`
> **Artifact:** `vertique-job-cron`
> **Depends on:** job-core, core, context, services, deploy, logging

Timer-based cron scheduler for recurring jobs. Parses 6-field cron expressions, registers self-rescheduling Vert.x timers, and dispatches executions via fire-and-report over the event bus to service operation handlers (the reply-address delivery mode documented in `vertique-services`'s module reference). Jobs are discovered at startup by scanning service implementations for `@CronJob` annotations. Config-only jobs (without annotations) can be registered via the `cron.jobs` config subtree. Supports both in-memory (`CronModule`) and DB-backed (`CronPersistenceModule`) operation. `SINGLE_INSTANCE` mode uses INSERT ON CONFLICT leader election for cluster-wide singletons. Misfire recovery fires executions missed while all nodes were down.

---

## Execution attribution

Scheduled and catch-up ticks record SCHEDULED with the SYSTEM actor `system:scheduledJob`. A custom handler identity leaves this initiator unchanged. Manual triggers record MANUAL and capture the actor and any delegated subject from the optional ContextHolder before scheduler handoff. Without a caller the kind remains available. Cron handlers still receive no caller credentials.

## Key Classes

### `@CronJob`

Method-level annotation that marks a service implementation method as a recurring cron job. Place on the implementation method, not the contract interface.

The contract method must carry `@ServiceOperation`. Cron resolves a job to a **stable service target**, and only an annotated operation has one — registration fails at startup otherwise.

```java
@ServiceContract(namespace = "maintenance", value = "cleanup-service")
public interface CleanupService {

    @ServiceOperation("cleanup-expired")
    Future<Void> cleanupExpired();

    @ServiceOperation("daily-report")
    Future<Void> generateDailyReport();
}

public class CleanupServiceImpl implements CleanupService {

    @CronJob(id = "cleanup-expired", cron = "0 0 2 * * *", overlapPolicy = OverlapPolicy.SKIP)
    @Override
    public Future<Void> cleanupExpired() {
        return repository.deleteExpiredRecords();
    }

    @CronJob(
        id = "daily-report",
        cron = "0 0 8 * * *",
        mode = ExecutionMode.SINGLE_INSTANCE,
        timezone = "Europe/Helsinki",
        tracked = "true",
        misfirePolicy = MisfirePolicy.FIRE_NOW
    )
    @Override
    public Future<Void> generateDailyReport() {
        return reportService.generate();
    }
}
```

| Attribute | Required | Default | Description |
|-----------|----------|---------|-------------|
| `id` | Yes | — | Unique job identifier (used as config override key) |
| `cron` | Yes | — | Cron expression in 6-field format |
| `mode` | No | `EVERY_INSTANCE` | Execution mode; `SINGLE_INSTANCE` requires `CronPersistenceModule` |
| `timezone` | No | `"UTC"` | IANA timezone ID for evaluating the cron expression |
| `overlapPolicy` | No | `SKIP` | What to do when the previous execution is still running |
| `tracked` | No | `""` (use global) | `"true"`, `"false"`, or `""` (use `cron.tracked` config; default `true`) |
| `misfirePolicy` | No | `FIRE_NOW` for `SINGLE_INSTANCE`, `SKIP` for `EVERY_INSTANCE` | How to handle fires missed while the app was down. The annotation's own default is `FIRE_NOW`; for `EVERY_INSTANCE` jobs, an unset (or explicit — the two are indistinguishable) `FIRE_NOW` is rewritten to `SKIP` at registration so the mode-based default applies. See **`EVERY_INSTANCE` + `FIRE_NOW` rewrite** below. |

**Cron never retries.** A failed execution is recorded `FAILED` and the next scheduled fire is the retry; there is no attempt limit to configure on a job, a `CronJobDefinition` or a `CronJobSchedule`, and every execution record carries `maxAttempts` `1`. An application that needs a failed run retried enqueues a delayed job from the cron handler (`vertique-job-delayed`), which owns retry, backoff and dead-lettering.

**Cron expression format (6 fields):**

```
second  minute  hour  day-of-month  month  day-of-week
  0       0      8        *           *         *        → daily at 08:00 UTC
  0      */15    *        *           *         *        → every 15 minutes
  0       0      9        *           *         1        → every Monday at 09:00
  0/30    *      *        *           *         *        → every 30 seconds
  0       0      0       15           *         *        → 15th of each month at midnight
```

Supported syntax: `*` (all), `N` (specific), `A-B` (range), `A,B,C` (list), `*/N` (every N from min), `A-B/N` (every N in range), `A/N` (every N from A to the field maximum). Day-of-week: 0 = Sunday, 1 = Monday, …, 6 = Saturday (7 is also accepted as Sunday). For day matching, when both day-of-month and day-of-week are restricted, the job fires when either field matches (OR). If either field is a wildcard, the other field controls.

### `CronExpression`

6-field cron expression parser that computes next fire times. Parses into a `TreeSet<Integer>` per field for fast lookup.

| Method | Description |
|--------|-------------|
| `CronExpression(String)` | Parse; throws `IllegalArgumentException` on invalid expression |
| `computeNextFireTime(Instant from, ZoneId zone)` | Returns the next `Instant` strictly after `from`; searches up to 4 years |
| `computeFireTimesBetween(Instant from, Instant to, ZoneId zone, int maxResults)` | Returns all fire instants in `(from, to]`; used for misfire detection |
| `expression()` | Returns the raw expression string |

### `ExecutionMode`

| Constant | Description |
|----------|-------------|
| `EVERY_INSTANCE` | The job fires independently on each instance with per-instance jobs enabled. Tracking is best effort. If a coordinated worker has no heartbeat row, the job still runs without persisted history |
| `SINGLE_INSTANCE` | Eligible nodes compete for one execution per cluster per fire time; uses INSERT ON CONFLICT leader election; requires `JobRepository`, `CronRepository` and `SKIP` overlap policy |

### `OverlapPolicy`

| Constant | Description |
|----------|-------------|
| `SKIP` | Drop the fire if the previous execution is still running; warns once per contention streak for `SINGLE_INSTANCE` (default) |
| `QUEUE_ONE` | Queue one missed fire to run immediately after the current execution; only the most recent skipped time is queued (earlier fires are replaced). Only supported with `EVERY_INSTANCE`. |

### `MisfirePolicy`

Applied at startup during misfire recovery, which runs only for `SINGLE_INSTANCE` jobs. Requires the persistence-backed repositories and a persisted schedule with `last_fired_at` data; jobs without repositories or with `tracked=false` always behave as `SKIP`.

Live status and managed recovery use `CronRepository.findSchedule(jobId, timeout)` to read one `CronJobSchedule` within two seconds. A missing row or null revision makes status unavailable. For a selected job, recovery skips a failed or late read, a missing or unmanaged row, a paused job or a stopped scheduler. Otherwise missed ticks start after the later of `last_fired_at` and `resumed_at`. Ordinary recovery uses only the last fire time. That read only plans the catch-up: every tick is checked again for pause and resume boundary under the row lock when it is admitted.

A missed fire waits up to two seconds for local contention. While another worker owns the job or local heartbeat confirmation has lapsed, it retries with backoff and fresh admission for up to `nodeHeartbeatTimeoutMs + 2 × scanIntervalMs` (120 seconds by default). The wait uses local settings and can end before a slower peer expires. Align the timing settings if catch-up must span that peer’s recovery window. An attempt started before expiry keeps its own deadline. Expiry warns once and drops that job’s remaining catch-up. Stop cancels the wait. A raw message already handed to the bus may still reach its consumer after the worker learns it lost ownership. Live ticks skip immediately. The first catch-up waits for local heartbeat confirmation. A lapse during recovery keeps the same missed fire pending within the remaining budget. The worker checks membership again after resolving the target. The store also defers that fire before insertion if the locked heartbeat is missing, expired or has no published timeout. A transient connection failure or timeout before tick admission work starts also returns `NOT_READY`. After reserving the job, the store checks freshness again. Expiry during a lock wait rolls back the insert and reservation and reports the same refusal for the tick or manual call. PostgreSQL reserves the final tenth of the tick budget for reporting a pool or setup delay. If admission has not started when this timer fires, a late connection cannot start it. If the scheduler times out after invoking the store without receiving a definite refusal, it treats admission as uncertain and does not retry.

| Constant | Description |
|----------|-------------|
| `FIRE_NOW` | Execute the most recent missed fire immediately (only one, even if multiple ticks were missed). Default for `SINGLE_INSTANCE`. |
| `SKIP` | Ignore missed fires; wait for the next scheduled tick. Default for `EVERY_INSTANCE`. |
| `FIRE_ALL` | Execute every missed fire in sequence, oldest to newest. Capped at `CronScheduler.MAX_MISFIRE_FIRES` (100). |

**`EVERY_INSTANCE` + `FIRE_NOW` rewrite.** `@CronJob.misfirePolicy()` defaults to `FIRE_NOW`, so `CronJobRegistrar` cannot distinguish "user explicitly wrote `FIRE_NOW`" from "user left the default." For an `EVERY_INSTANCE` job, an annotation value of `FIRE_NOW` (explicit or defaulted — indistinguishable) is therefore rewritten to `SKIP` before registration. This gives the intended UX — `EVERY_INSTANCE` defaults to `SKIP`, `SINGLE_INSTANCE` defaults to `FIRE_NOW` — but means an `EVERY_INSTANCE` job cannot select `FIRE_NOW` via the annotation. The `cron.jobs.<id>.misfirePolicy` config override takes precedence and is applied verbatim, but it does not change the outcome: misfire recovery skips every job that is not `SINGLE_INSTANCE` (an `EVERY_INSTANCE` job fires on every node independently and has no shared tracking state), so an `EVERY_INSTANCE` job never recovers missed fires, whatever its policy.

### `CronTargetReference`

Sealed interface representing where a cron job dispatches. Two variants:

| Variant | Scheme | Description |
|---------|--------|-------------|
| `ServiceTarget` | `service:{stableServiceTargetId}` | Resolved via `ServiceTargetResolver` once per fire, so the persisted reference outlives any change to the transport address |
| `EventBusTarget` | `eventbus:{eventBusAddress}` | Dispatched directly to the supplied event bus address |

```java
CronTargetReference target = CronTargetReference.parse("service:maintenance.cleanup-service.cleanup-expired");
// → ServiceTarget("maintenance.cleanup-service.cleanup-expired")

CronTargetReference direct = CronTargetReference.parse("eventbus:integrations/legacy/reconcile");
// → EventBusTarget("integrations/legacy/reconcile")
```

For annotated `@CronJob` methods on service implementations, the target is derived automatically from the service contract metadata. Config-only jobs require the `target` field.

### `CronScheduler`

Manages timer registrations and job dispatches. Each locally eligible job has its own one-shot Vert.x timer. The scheduler arms the next timer before dispatching the current fire.

**Concurrency controls:**

- **Per-job overlap** — `OverlapPolicy` per job definition. `SKIP` drops fires when the previous execution is in progress. `QUEUE_ONE` stores the most-recent skipped time and dispatches it after the current execution completes.
- **Global concurrency** — `maxConcurrentJobs` (default: 10, `CronScheduler.DEFAULT_MAX_CONCURRENT_JOBS`) limits total concurrent jobs across all definitions. Excess dispatches are queued in a `ConcurrentLinkedQueue` and run as slots open.

**`SINGLE_INSTANCE` leader election:** Nodes with cluster jobs enabled race to insert a `JobExecution` row for the same `(jobId, scheduledAt)` via `CronRepository.electTick()`, or, for a job selected for administration, via `CronRepository.admitManagedTick()`, which first checks pause and the resume boundary under the schedule row lock. The `idx_job_executions_cron_dedup` unique index ensures only one node wins a tick. Both calls answer with a `CronRepository.TickOutcome` and only `ELECTED` is dispatched.

**Per-execution features:**

- **Consumer timeout:** When `executionTimeoutMs > 0`, a local Vert.x timer signals cooperative cancellation, marks a tracked execution `ABANDONED` and releases the concurrency slot if no reply arrives in time. Zero disables the deadline and its repeating blocked-work warning.
- **Cooperative cancellation:** Each dispatched execution registers a consumer on `job.cancel.<executionId>`. When a cancel message arrives, `DefaultJobContext.setCancelled(true)` is called. Handlers should poll `ctx.isCancelled()` and exit gracefully.
- **Progress flush:** When `progressFlushIntervalMs > 0` and a repository is available, a periodic timer writes changed `ProgressSnapshot` values to the repository.
- **Job log flush:** A per-execution `JobLogFlusher` (`dev.vertique:vertique-job-core`) drains the execution's buffered `JobLogger` entries to `job_logs`. It flushes on the same periodic tick as progress — unconditionally, since log entries change independently of the progress snapshot — and on every path that ends the execution: completion, timeout, and `stop()`. The periodic tick calls `flush()`; every ending site calls `drain()`, which awaits a write still outstanding from the tick and re-flushes while entries remain, bounded at 4 rounds. That bound matters because the ending site has just cancelled the tick that would otherwise have retried: entries still unpersisted when the rounds are spent are lost, and reported at WARN. `job.coordinator.progressFlushIntervalMs` (default `10000`) governs only the *periodic* flush; `0` disables the tick, but the ending-site drains still run. An **untracked** fire (`tracked=false`, or no repository bound) is given a flusher built with a `null` execution id and never flushes — it has no `job_executions` row, and `job_logs.execution_id` is a foreign key onto that table. The final `stop()` drain is a bounded cutoff snapshot, not a guaranteed final flush: an in-flight execution's handler is not interrupted, so entries it logs after the snapshot are lost.
- **Scope:** Cron executions always run in the `default` scope. The fire's `JobContext.scopeKey()`, its `JobDispatchContext.scopeKey()` and the persisted execution row all report `default`, even when a `ScopeContext` is bound where the scheduler starts; the scheduler neither reads nor binds one. A cron handler that serves tenants should enqueue a scoped delayed job per tenant (see `dev.vertique:vertique-job-delayed`), binding the `ScopeContext` at enqueue if the delayed handler should see one. A handler that partitions data chooses one source for the scope, compares the other when both are present and fails on a mismatch, and authorizes access itself, because scope is not checked at enqueue, by execution id, or under a service principal.
- **Deferred-execution provenance:** `CronJobDispatcher` binds a `DeferredExecutionOrigin` (`kind = "cron"`, `reference` = the job id) into the dispatch context, proving the dispatch is deferred execution for the opt-in identity-snapshot reconstruction initializer.

**Breaking change for persistent schedulers.** Drain existing handlers before upgrade or rollback. Older schedulers ignore ownership. A service operation with a retry policy now enters at most once per single-instance execution. Schedule another execution for a fresh attempt. A later nominal tick can be skipped while an earlier handler is still running on a different node.

**`SINGLE_INSTANCE` ownership:** At most one execution of a `SINGLE_INSTANCE` job owns the job in the cluster, whether it came from a timer, misfire recovery or a manual trigger, and whether or not the job is selected for administration. The admission reserves ownership under the execution id in the same commit as the execution row; only `TickOutcome.ELECTED`, or an admitted manual run, is dispatched. `BUSY` means another execution owns the job: a timer tick is skipped, a manual trigger fails with `BUSY`, and a missed fire retries within the startup budget above.

A reservation expires after 60 seconds unless it is activated, so an admitted fire that waits longer than that for a concurrency slot or for its handler to be reached does not run. An activated owner has no independent lease. Normal release follows actual completion.

- **Service target:** the scheduler activates the reservation when a service invocation requests entry inside the operation's resilience policies. A busy worker can queue a grant. Closing the guard before entry returns that unused grant. Policy settlement closes any pending entry before error recovery. The method is invoked at most once per execution: a policy retry does not invoke it again. Ownership is released when the method's returned future settles or the method throws. Once the method enters, a policy timeout, the execution timeout, cancellation and `stop()` leave its ownership intact.
- **Event bus target:** the reservation is activated before the single send. The sender checks its grant again after dispatch interceptors, immediately before the local write. A confirmed loss during preparation prevents delivery. A definite no-handler rejection fails the run and releases ownership. Ambiguous delivery leaves the job owned. Never forward the dispatch metadata or the reply address to another operation. The address must have one consumer, which must reply to the envelope's reply address only after all of its work has ended. That reply releases ownership, including a reply that arrives after the execution timeout. If the address belongs to a service operation, its method settling releases ownership instead of the reply.

**Automatic recovery and possible overlap.** All persistent `SINGLE_INSTANCE` jobs require an enabled coordinator with the scheduler’s node ID. Each process needs a unique identity. Startup catch-up waits for the first successful heartbeat. Without current confirmation a live tick skips and a manual call fails as unavailable. After a worker stops heartbeating, a healthy peer can reclaim its jobs using the timeout published by that worker. The peer must first sustain confirmed heartbeats for the longer of the two timeouts. With defaults a qualified peer normally detects expiry about 60–90 seconds after the last heartbeat. Startup, a shared outage, lock contention and unavailable peers can extend that delay. Reclamation allows another eligible run. It never resends the interrupted execution.

A long process pause, network partition, pool starvation or handler surviving shutdown can leave a live invocation on a worker declared dead. It may keep running or even enter after takeover. On confirmed loss the returning scheduler requests cancellation and refuses another local invocation until the old work settles. Cancellation is cooperative. **Fence or deduplicate irreversible effects** because overlap can be unbounded. Drain all old handlers and upgrade every coordinator using this Jobs schema, including delayed-only workers, before enabling new runs.

The scheduler logs its node ID on startup and warns once per job when local work, cluster ownership or a heartbeat lapse causes a live tick to skip. A win or a loss of the nominal tick election ends the cluster contention streak. Keep the returned future pending until all work ends. Detached work is outside this guarantee. A handler that never completes or a lost reply can block the job while the worker keeps heartbeating. The scheduler retries a failed release with the same execution ID across service redeployments. Undeploying the scheduler can end direct retries. A running coordinator still handles releases that were already authorized. A reply that arrives after the scheduler's verticle has been undeployed is not received and does not release ownership.

**Ownership deadlines.** The scheduler waits two seconds for an ordinary tick election. On timeout it skips that tick and requests revocation of its reservation. A late win prompts another revocation. An ordinary timeout logs `unconfirmed-timeout` and can leave a `PROCESSING` execution. Follow the unconfirmed scheduled admission procedure below. A missed fire can retry a definite refusal within its recovery window. An unknown election outcome never authorizes a retry or dispatch. Election and recovery callbacks from custom stores return to the scheduler context and check that the same scheduler run is still active.

The scheduler gives the store two seconds to confirm activation. On expiry the guard permanently bars entry and sending and releases the token. A timely service grant can wait in a busy worker’s queue. The worker must still claim the grant before invoking the method. A policy timeout, stop or confirmed ownership loss can prevent that entry. No activation deadline ends running work.

After work ends or entry is ruled out, a failed or unanswered release retries with backoff. Each attempt gets two seconds. The scheduler limits unanswered direct calls to three per job across runs. Only an actual answer frees a place.

Once a safe release has gone unconfirmed for two seconds, each heartbeat carries the job and execution ID for cleanup. This works even if all three direct calls stay silent or the scheduler stops while its coordinator continues. A successful direct release or confirmed absence of the token ends retries. A locked row or an unknown cleanup result leaves the release pending. If cleanup keeps failing, check database locks and connectivity. Never clear a running owner solely because its execution timed out.

**Target resolution:** The event bus address a fire dispatches to is resolved once per fire, immediately after the job is admitted past the overlap guard and before any execution record is written. A `ServiceTarget` is resolved through `ServiceTargetResolver`; an `EventBusTarget` uses its stored address. Both are then checked for a non-blank result, so a cron execution never records a blank handler.

A `service:` target that cannot be resolved — the resolver rejects the stable target id, or it resolves to a blank address — **skips that one fire**: no execution record is written, no message is sent, and the job is retried on its next scheduled tick. The job is not stalled, unregistered, or left holding a concurrency slot.

**Whether it ever recovers depends on the resolver, and with the built-in one it does not.** `ServiceTargetResolver`'s default implementation snapshots the service registry when it is constructed, so an operation that was absent at startup stays absent for the process lifetime — an unresolvable target id (a typo, or an operation that lives in a different deployment unit) means the job retries and fails forever until the application is restarted with the target resolvable. Only a custom resolver that reloads could make it recover in place.

Because that failure is effectively permanent while the retry is per-tick, the report is throttled: the **first** failure per job logs at `ERROR` with the cause and the sanitized job id and target; subsequent failures for that same job log at `DEBUG` until it resolves again (raise `dev.vertique.job.cron` to `DEBUG` to see them). Without the throttle, one mistyped target on a one-second cron would write an `ERROR` and a stack trace every second, indefinitely, on every node. Treat that single `ERROR` as a configuration alarm, not a transient blip.

Overlap handling is decided before resolution, so a `QUEUE_ONE` tick that arrives while an execution is running is still queued even if resolution would have failed. One caveat: if resolution fails at the moment the *queued* fire is taken, that queued tick is discarded rather than re-queued.

**Synchronous failures cannot strand a job.** A fire holds two guards: a per-job in-flight entry and one of `maxConcurrentJobs` global concurrency slots. Both are released by the execution's completion callback, so anything that threw *synchronously* before that callback could run used to hold them for the process lifetime — and because a job's own in-flight entry is what blocks its next tick, the symptom was a job that simply stopped, silently, after one error. A burned slot also permanently reduced how many jobs could run at once.

Every synchronous throw is now contained and both guards are released, so the fire is skipped and the job is retried on its next tick. This covers a custom `JobRepository` or `CronRepository` that throws instead of returning a failed future, or returns `null` (both are application-implementable SPIs, and the framework's `onFailure` handling only catches a failed future); a failure constructing the dispatch envelope, including in an application-registered context encoder; and a failure on the event-bus send. It also covers a throw while persisting the terminal state on the completion and timeout paths, which previously ended the execution with the guards still held and nothing left able to release them. A tracked execution that failed this way is marked `FAILED` on a best-effort basis, and its buffered log entries are still drained.

One behavior worth knowing: a job whose handler or repository fails on every fire now logs once per fire rather than falling permanently silent after the first. That is louder, and truthful — the previous silence was the bug.

**Interceptor failures are isolated.** A `JobInterceptor` that throws from `onDispatch` or `onComplete` is logged and ignored; the fire is still dispatched and completed.

**Interceptor asymmetry.** On a synchronous dispatch failure `JobInterceptor.onDispatch` may already have run while `onComplete` never does, because there is no reply to complete. An interceptor that pairs the two — counting in-flight work, for instance — should treat a missing `onComplete` as possible rather than assume symmetry.

**Tracked executions:** When `tracked=true` and a repository is available, a `JobExecution` is persisted before dispatch and updated on completion. `SINGLE_INSTANCE` jobs are always tracked. The execution's `handler` column records the address resolved for that fire, so `job_executions.handler` always equals the address the job was actually dispatched to.

| Method | Description |
|--------|-------------|
| `register(CronJobDefinition)` | Registers a job definition |
| `start()` | Arms timers and runs misfire recovery only for locally eligible jobs |
| `stop()` | Cancels timers and missed fires waiting for a running job, unregisters reply consumers (except those whose reply must still release `SINGLE_INSTANCE` ownership) and takes a bounded cutoff drain of in-flight job logs. In parallel, allow up to two seconds for pending ownership releases and raw replies. Within that same deadline, the drain waits for terminal writes and scheduled fire-time updates from raw replies. Manual replies never advance the schedule. Persistent application shutdown runs this drain before service teardown, coordinator shutdown and pool closure. The deadline leaves uncertain ownership intact. Across managed and unmanaged jobs, a timer, recovery read, election or save that finishes after stop cannot dispatch through a later start. A write already in progress may still commit. |

### `CronJobRegistrar`

Scans all entries in `ServiceContractRegistry` for implementation methods annotated with `@CronJob`. Also registers config-only jobs (jobs with a `target` field in `cron.jobs.*` but no matching annotation). Called once at startup via `scan()`. All violations are collected before throwing `CronRegistrationException` (extends `CronConfigurationException` → core `ConfigurationException`) so the application fails fast with a complete error list. `service:` targets are stored as a stable `CronTargetReference.ServiceTarget` with a `null` `handlerAddress` and resolved to an event bus address once per fire via `ServiceTargetResolver` (not at registration) so the durable reference never pins a transport address. Note the built-in resolver snapshots the registry at construction, so "once per fire" bounds when the address is *read*, not how fresh it is.

**Validation checks:**

- `@CronJob` is not placed on the contract interface method
- Job ID is not blank and not duplicated
- Cron expression is valid and parseable
- Timezone ID is valid (`ZoneId.of()` succeeds)
- Execution mode is recognized
- Overlap policy is recognized
- `SINGLE_INSTANCE` is only used when the persistence-backed repositories are available and overlap policy is `SKIP`
- Implementation method corresponds to a registered operation in the service registry

**Config resolution precedence (highest to lowest):**

1. Per-job config (`cron.jobs.<id>.*`)
2. Annotation value
3. Mode-based default (`SINGLE_INSTANCE` → `FIRE_NOW`; `EVERY_INSTANCE` → `SKIP`)

After registering all jobs, `scan()` persists schedule definitions to `job_schedules` via `CronRepository.saveSchedule()` (best-effort, fire-and-forget). Jobs selected for administration do not depend on that save: the scheduler initializes their rows with `CronRepository.provision()` and does not start if that fails.

### `CronRegistrationException`

Thrown by `CronJobRegistrar.scan()` when validation collects one or more registration violations; the scheduler is left untouched. Extends `CronConfigurationException`, the module's configuration-failure root, which in turn extends the core `ConfigurationException`.

| Method | Description |
|--------|-------------|
| `violations()` | Returns the unmodifiable list of individual violation messages |

### `CronJobDefinition`

Immutable record describing a registered job:

| Field | Type | Description |
|-------|------|-------------|
| `id` | `String` | Unique job identifier |
| `cronExpression` | `CronExpression` | Parsed expression |
| `target` | `CronTargetReference` | Target reference (`ServiceTarget` or `EventBusTarget`); persisted in `job_schedules.target` |
| `handlerAddress` | `String` | Event bus address for an `EventBusTarget` job. Always `null` for a `ServiceTarget` job — that address is resolved per fire from `target`, never at startup |
| `mode` | `ExecutionMode` | Execution mode |
| `timezone` | `ZoneId` | Timezone for cron evaluation |
| `payload` | `Object` | Static payload included in dispatch (may be `null`) |
| `overlapPolicy` | `OverlapPolicy` | Overlap handling policy |
| `tracked` | `boolean` | Whether to persist execution records |
| `parameters` | `Map<String,Object>` | Static key-value metadata for the handler (immutable) |
| `misfirePolicy` | `MisfirePolicy` | Misfire handling policy |

---

### Cron administration (`dev.vertique.job.cron.admin`)

Pause, resume and manually run selected cron jobs from application code. Nothing is exposed unless the application
[includes the administration module](#cronadministrationmodule-opt-in-postgresql) and selects jobs.

| Method on `CronAdministration` | Result | Effect |
|---|---|---|
| `get(jobId)` | `Future<CronControl>` | Reads `paused`, `revision`, `resumedAt` and `triggerEnabled` |
| `pause(jobId, expectedRevision)` | `Future<CronControl>` | Stops new timer, misfire and manual admissions on every node and returns the resulting state |
| `resume(jobId, expectedRevision)` | `Future<CronControl>` | Admits ticks strictly after the recorded `resumedAt` and returns the resulting state |
| `trigger(jobId)` | `Future<UUID>` | Admits and dispatches one tracked run on this node and returns the id of the admitted execution |

**Outcomes.** Failures are reported through the returned future. The three `CronControl*Exception` types are in
`dev.vertique.job.cron.exception`:

| Failure | Meaning |
|---|---|
| `ValidationException` | Malformed job id or negative revision |
| `CronControlNotFoundException` | The job is not selected for administration |
| `CronControlConflictException` with `reason()` `STALE` | `expectedRevision` is not the current revision. Read again and decide again |
| ... `PAUSED` | A manual run was requested for a paused job |
| ... `DISABLED` | The owner has disabled manual runs or this node has cluster jobs disabled |
| ... `BUSY` | This node is already running the job or has no free concurrency slot, which is decided before the pause state is read, or the store reports that another execution owns the job. Manual runs never queue |
| `CronControlUnavailableException` | The scheduler is not running, the target cannot be resolved, or the store failed, or the admission did not complete within 2 seconds (for a manual run this includes target resolution) |

**Revisions.** A pause or resume that changes the job's state advances the revision by one. Asking for the state a
job already has, at the current revision, succeeds with the unchanged state and does not advance it. A successful
command therefore changed the job exactly when the returned `revision` differs from `expectedRevision`. Manual runs
do not change the revision.

**What pause does not do.** Executions admitted before the pause keep running; pause does not cancel or interrupt
them. Ticks that fall into the paused period are not caught up after `resume`, whatever the misfire policy.

**Local trigger permission.** The `triggerEnabled` flag returned by `get`, `pause` and `resume` is true
only when the owner allows triggers and the responding node has cluster jobs enabled. Inspection,
pause and resume remain available on nodes that exclude cluster jobs. A trigger there fails with
`DISABLED` before reservation or admission. Route manual requests to an eligible host. The scheduler
does not forward them. Caller authorization, pause state and capacity still apply.

**Manual runs.** A manual run is a `CRON` execution with no `scheduledAt`, the job's configured target, payload and
parameters, and one attempt. It does not occupy a nominal tick and does not move the schedule's fire times.
`JobDispatchContext.scheduledAt()` of the run is the database time of its admission.

**Unconfirmed admission.** Every `trigger` call is a new request; calling it again can admit another run. A run is
dispatched only after its admission is known to have committed, within the deadline, while the scheduler is still
running. If the commit answer is lost or late, `trigger` fails as unavailable and nothing is dispatched, although the
admission may have committed and left a `PROCESSING` execution behind. The scheduler logs the job id and candidate
execution id at `ERROR`. To recover:

1. Look up the logged execution id. Check the execution, scheduler logs, dispatcher telemetry and the handler's own
   side effects. A missing execution cannot establish whether the handler ran, because executions can be purged.
2. Before calling `trigger` again, establish that the work is still needed and that the earlier run had no
   unaccounted side effects, and resolve any orphaned execution through the application's normal procedure for stuck
   executions.

**Unconfirmed scheduled admission.** A selected job's timer and misfire admissions have the same 2-second limit,
measured from the start of the admission and including target resolution. A tick whose admission times out, fails,
answers late or is still pending at `stop()` is not dispatched, although it may have committed and left a `PROCESSING`
execution behind. The scheduler logs `Scheduled cron admission was not dispatched` with the job id, candidate execution
id, node, nominal tick and an outcome such as `unconfirmed-timeout` or `late-answer-admitted`. One admission can produce
two records: the timeout first and the store's late answer after it. A won tick that was still waiting for a
concurrency slot at `stop()` is logged the same way, as `admitted-discarded-on-stop`. Recover as for an unconfirmed
manual run. A recovery read that times out or fails skips the job's catch-up and logs one `WARN` with the job id,
category and duration.

**Authorization.** The API takes no principal and performs no access check. Code that exposes it (a REST resource,
a console) authorizes the caller first.

## Configuration

### Global settings

```json
{
  "cron": {
    "tracked": true,
    "jobs": { ... }
  }
}
```

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `cron.tracked` | boolean | `true` | Global default for whether executions are persisted |
| `cron.perInstanceJobs.enabled` | boolean | `true` | Run `EVERY_INSTANCE` jobs on this node |
| `cron.clusterJobs.enabled` | boolean | `true` | Compete for `SINGLE_INSTANCE` jobs and allow owner-approved manual triggers here |

### Local execution

Choose each category at startup. The same application build supports all four combinations.

| Per-instance jobs | Cluster jobs | Local behavior |
|---|---|---|
| On | Off | Run local tasks such as cache refresh on each API replica |
| Off | On | Compete for cluster tasks on dedicated schedulers |
| Off | Off | Keep registrations and controls without running cron jobs here |
| On | On | Run both categories, the default |

The scheduler uses each registered job’s effective mode after overrides. A disabled category
takes precedence over an enabled job, including direct registrations. Enabling a category
cannot restore a job disabled by ID. Excluded jobs have no local timer, catch-up or election.
The scheduler still starts, validates registrations and coordinator requirements, and provisions
managed schedules. Keep the same management selections on all hosts.

Delayed polling, outbox delivery and workflow execution have their own settings. For example,
a worker can run consumers with both cron categories off. Keep a cluster-enabled host for
outbox lease recovery and cleanup. Roll out compatible builds before changing settings, then
restart and verify eligible hosts. Older versions can ignore these keys.

### Per-job overrides

Override or disable any annotation-defined job without code changes:

```json
{
  "cron": {
    "jobs": {
      "cleanup-expired": {
        "enabled": true,
        "cron": "0 0 3 * * *",
        "timezone": "Europe/Helsinki",
        "mode": "EVERY_INSTANCE",
        "overlapPolicy": "QUEUE_ONE",
        "tracked": false,
        "misfirePolicy": "SKIP"
      },
      "daily-report": {
        "enabled": false
      }
    }
  }
}
```

| Key | Type | Description |
|-----|------|-------------|
| `enabled` | boolean | `false` to skip the job entirely (default: `true`) |
| `cron` | string | Override the cron expression |
| `timezone` | string | Override the timezone (IANA zone ID) |
| `mode` | string | Override execution mode (`EVERY_INSTANCE` or `SINGLE_INSTANCE`) |
| `overlapPolicy` | string | Override overlap policy (`SKIP` or `QUEUE_ONE`) |
| `tracked` | boolean | Override whether executions are persisted |
| `misfirePolicy` | string | Override misfire policy (`FIRE_NOW`, `SKIP`, `FIRE_ALL`) |
| `executionTimeoutMs` | long | Persistent cron reply deadline in milliseconds. Omit to inherit `job.coordinator.executionTimeoutMs` (120000 by default). Zero disables the timer. |

### Long-running jobs

**Before upgrading**, review jobs that check `JobContext.isCancelled()`. A reply timeout now
asks them to stop. The inherited limit is 120 seconds by default. Allow time for the complete
maintenance cycle, especially for jobs that rescan from the beginning after cancellation.

Give a maintenance job more time without changing other cron or delayed jobs.

```yaml
cron:
  jobs:
    database-maintenance:
      executionTimeoutMs: 14400000
```

This example allows four hours for a reply. Apply it on every scheduler that can run this job.
A negative value fails configuration. Registering an explicit override with the in-memory
`CronModule` fails even if the override is zero. Existing constructors inherit the scheduler default.

The timer starts during dispatch, before delivery. A shorter service policy can reply first and
end tracking while the method continues. A long reply budget also occupies a local slot longer.
The default scheduler has ten slots. An elected job can lose its 60-second reservation while queued.

If the deadline wins, the dispatcher calls `JobContext.setCancelled(true)` before removing the
cancel listener. Check `isCancelled()` between batches and await work already started. This records
`ABANDONED` for a tracked run and frees local capacity. It never writes `CANCELLED` or interrupts a
thread. A later `EVERY_INSTANCE` dispatch can overlap. A running `SINGLE_INSTANCE` handler still owns
its job. The scheduler warns every minute about outstanding timed-out work until the work ends,
ownership is lost or the scheduler stops. A handler that ignores cancellation can block a job
indefinitely on a healthy worker. Investigate the named execution and bound individual operations.
Never remove a running owner solely because its deadline elapsed.

Tracked jobs write changed progress and drain buffered logs every
`job.coordinator.progressFlushIntervalMs` (10000 by default). Reporting a status or a count is
optional. A quiet interval does not establish a stall. A reply or timeout includes the latest local
progress snapshot and drains logs even when periodic flushing is disabled. Reporting after tracking
ends does not update that result.

### Config-only jobs

Register jobs without an annotation by specifying a `target` field:

```json
{
  "cron": {
    "jobs": {
      "weekly-report": {
        "target": "service:reporting.reports.generate-weekly-report",
        "cron": "0 0 9 * * 1",
        "timezone": "Europe/Helsinki",
        "mode": "SINGLE_INSTANCE",
        "parameters": {
          "days": 30,
          "format": "pdf"
        }
      },
      "legacy-bridge": {
        "target": "eventbus:integrations/legacy/reconcile",
        "cron": "0 15 * * * *"
      }
    }
  }
}
```

Config-only jobs support all the same per-job keys as annotation overrides, plus `target` and `parameters`. Use `target: "eventbus:{address}"` for direct event bus dispatch or `target: "service:{stableTargetId}"` for service contract operations.

---

## Dagger Wiring

Choose exactly one cron module:

### `CronModule` (in-memory, no DB)

Neither `JobRepository` nor `CronRepository` is required. `SINGLE_INSTANCE` mode is not available, and
jobs selected for administration are rejected. Execution records are never persisted. `ServiceTargetResolver` must be provided (bound from the `services` module) for
`service:` target resolution. This flavor omits `JobCoordinatorModule`, so there is no execution
timeout and no progress flush — both intervals are effectively `0`.

```java
@Component(modules = {VertxModule.class, DispatchModule.class, CronModule.class})
public interface AppComponent {
    VerticleDeploymentManager verticleDeploymentManager();
}
```

### `CronPersistenceModule` (DB-backed)

Requires a `JobRepository` **and** a `CronRepository` binding; `JobPostgresqlModule` (with `DbPostgresqlModule`) provides both. Custom or hand-wired repositories must be paired over the same store, schema placement and node identity as the scheduler; nothing checks this at startup. Enables `SINGLE_INSTANCE` mode, execution tracking, and misfire recovery. Also includes `JobCoordinatorModule`, whose `job-coordinator` deployment starts the `JobCoordinator` before the cron scheduler deploys and stops it after the scheduler drains and before the database pool closes. The scheduler stamps tracked executions' `locked_by` with the `@JobNodeId` value the coordinator heartbeats under, so a surviving node marks a dead node's in-flight cron executions `ABANDONED`. When constructing a persistent `CronScheduler` by hand, start the matching `JobCoordinator`, call `scheduler.enableOwnershipRecovery(coordinator)` before scheduler startup, and pass `JobRepository` followed by `CronRepository` and supply the coordinator identity as `nodeId`. Pass the same `CronRepository` to `CronJobRegistrar` as its last argument. **Breaking change:** cron persistence moved from `JobRepository` to `CronRepository`; see `dev.vertique:vertique-job-core` for the migration. Separately, the six- and nine-argument constructors, which generated an identity no coordinator shared, are removed without a deprecation cycle; the in-memory `CronModule` scheduler now takes the `@JobNodeId` binding too.

```java
@Component(modules = {
    VertxModule.class,
    DispatchModule.class,
    DbPostgresqlModule.class,
    DbFlywayModule.class,
    JobPostgresqlModule.class,
    CronPersistenceModule.class,
    AppModule.class
})
public interface AppComponent {
    VerticleDeploymentManager verticleDeploymentManager();
}
```

### `CronAdministrationModule` (opt-in, PostgreSQL)

Include `CronAdministrationModule` with `CronPersistenceModule` and `JobPostgresqlModule` from
`vertique-job-postgresql`, which binds the `CronRepository` that pause, resume and manual runs use. An
application upgrading from `CronControlPostgresqlModule` replaces that module with `JobPostgresqlModule`.

```java
@Module(includes = {
    JobPostgresqlModule.class,
    CronPersistenceModule.class,
    CronAdministrationModule.class
})
abstract class JobsModule {
    @Provides
    @IntoSet
    static ManagedCronJob invoiceReminders() {
        return new ManagedCronJob("invoice-reminders", true); // second argument: allow manual runs
    }
}
```

- **Binds** `CronAdministration` and enables the administration gate on the application's `CronScheduler`, whether or
  not anything injects `CronAdministration`.
- **Schedule state.** Startup waits for managed `job_schedules` rows before arming timers. First selection
  initializes revision 0. Later saves preserve the revision, resume boundary and enabled flag.
  Pause sets `enabled=false` on the stored schedule. Configuration `enabled=false` skips registration entirely.
- **Startup fails**, with no timers armed, if a selection names no registered and enabled job, names an
  `EVERY_INSTANCE` or untracked job, repeats a job id, or its row cannot be provisioned. `CronModule` (in-memory)
  cannot host selected jobs.
- **Unselected jobs** are unaffected. A selected job's timer and misfire admissions lock its schedule row in the same
  transaction as the tick election, so they do not run while the `CronRepository` is unavailable. An admission that
  does not complete within 2 seconds, target resolution included, or completes after the scheduler stopped, is not
  dispatched.
- **Rollout.** Only nodes that select a job honor its pause. Deploy the selection to every node that schedules the
  job before relying on `pause`; a node on an older release, or without the selection, keeps firing.
- **Rollback.** Removing the selection, the module or downgrading makes a paused job fire again, including misfire
  recovery of ticks from the paused period. Disable such jobs through `@CronJob` configuration first.
- **Keep managed rows and job IDs stable.** A missing row blocks admission. Deleting a schedule and
  recreating it restarts its revision at zero, so a stale pause or resume can apply.

### Auto-deployment

Both `CronModule` and `CronPersistenceModule` transitively include `CronBaseModule`, which contributes a `VerticleDeployment` named `cron-scheduler` at `LifecyclePhase.SERVICES`, priority 100. The deployment is handled by a package-private `CronLifecycleVerticle` that runs `CronJobRegistrar.scan()` then `CronScheduler.start()` on verticle start, and `CronScheduler.stop()` on stop.

**No manual `scan()` / `start()` calls are needed.** Including `CronModule` (or `CronPersistenceModule`) is sufficient: `CronBaseModule` contributes the `cron-scheduler` `VerticleDeployment` at `LifecyclePhase.SERVICES`, and the lifecycle runner deploys every verticle phase, so the scheduler starts automatically — there is no separate cron `ApplicationStartupStep`.

Because the scheduler is contributed at `SERVICES`, it starts only if that phase is deployed. The lifecycle runner (`VertiqueApplicationBootstrap`) always deploys all four verticle phases, so an application that delegates startup to it cannot miss the scheduler. A host that instead sequences phases by hand deploys only the phases it names, and cron never runs — with no error and no log. Delegate startup to the runner; see `dev.vertique:vertique-deploy` for why `deployPhase` is a framework primitive rather than an application entry point.

`CronJobRegistrar` and `CronScheduler` remain accessible on `AppComponent` for advanced use cases (custom integrations, tests) but apps no longer need to call them directly during startup.

**`scan()` is transactional:** validation collects all violations before throwing `CronRegistrationException` (extends `CronConfigurationException` → core `ConfigurationException`). If any violations exist, the scheduler is left untouched — no partial registrations. `persistSchedule()` is wrapped in a top-level `try/catch (Exception)` so a synchronous throw from a custom `CronRepository` cannot escape `scan()`; an `Error` is deliberately not caught.

**Rollback on start failure:** if `scheduler.start()` returns a failed Future after `scan()` succeeded, `CronLifecycleVerticle` invokes `scheduler.stop()` best-effort before propagating the original cause (Vert.x does not call `stop()` on a failed `start()`).

**Contributing `JobInterceptor`s:**

```java
@Provides @IntoSet
static JobInterceptor metricsInterceptor(MetricsService metrics) {
    return new MetricsJobInterceptor(metrics);
}
```

---

### Framework seams

`CronConcurrencyManager`, `CronJobDispatcher`, `CronMisfireRecovery`, `CronLifecycleVerticle`,
`CronPersistenceMarker`, `CronBaseModule`, `CronManagement`, and `CronScheduler.enableAdministration(...)` are
framework seams. Their Javadoc marks them INTERNAL; `CronManagement` carries only the job selections. Applications include `CronModule` or `CronPersistenceModule` and use the declaration and
configuration surfaces above; they never construct these collaborators.

## Dependencies

- **job-core** — `JobContext`, `JobDispatchContext`, `JobInterceptor`, `JobRepository`, `CronRepository`, `JobCoordinatorConfig`, `CronJobSchedule`, `JobModule`, `JobCoordinatorModule`
- **core** — `EventBusClient`, `ContextHolder`, `DeferredExecutionOrigin`, `LifecyclePhase`, `ConfigParser`, `ConfigurationException`, `KeyedBy`
- **context** — `DispatchEnvelopeBuilder`, `ContextRuntimeModule` (wired via `CronModule`/`CronPersistenceModule`)
- **services** — `ServiceContractRegistry` (scanned for `@CronJob` annotations), `ServiceMethodInvoker` (dispatches events and injects `JobContext`/`JobDispatchContext`), `ServiceTargetResolver` (mandatory; resolves `service:` target references once per fire)
- **deploy** — `VerticleDeployment` (`CronBaseModule` contributes one to auto-deploy `CronLifecycleVerticle`; the application's deployment runner consumes it)
- **logging** — MDC utilities

> **MDC note.** `CronJobDispatcher` enriches MDC before dispatching each job execution.
> Enrichment that runs on the scheduler verticle thread (non-duplicated context) uses
> `org.slf4j.MDC` directly because the framework facade (`dev.vertique.logging.MDC`) requires
> a duplicated Vert.x context and would throw otherwise. Enrichment inside event-bus consumer
> handlers (which run on duplicated contexts) uses the framework facade normally.
