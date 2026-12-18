<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Job Core Module

> **Status:** Stable
> **Package:** `dev.vertique.job`
> **Artifact:** `vertique-job-core`
> **Depends on:** core, resilience, deploy, security-core

`vertique-job-core` defines the vocabulary every Vertique scheduling module shares: the job execution
record and its state machine, the `JobContext` handler-side API for progress, structured logging,
step deduplication and the cancellation flag, the `JobRepository` and `CronRepository` persistence
SPIs, and the two observation SPIs. It also ships `JobCompletionHandler`, which turns a handler reply into a persisted
outcome, and `JobCoordinator`, which runs node heartbeats, dead-node detection, orphan recovery and
cancellation across a cluster. The [administration contracts](#administration) cover operator
queries and commands independently of the worker SPI.

This module schedules nothing by itself — it owns no trigger and no queue. Install
`dev.vertique:vertique-job-cron` for recurring work or `dev.vertique:vertique-job-delayed` for
durable one-shot work, plus `dev.vertique:vertique-job-postgresql` for the persistence that makes
retries, heartbeats and dead-lettering durable.

---

## Execution attribution

JobExecution.initiatedBy records how an execution started. JobExecutionDetail also reports who retried or cancelled it. Each JobAttribution contains the action kind and, when available, the actor and delegated subject as type and ID from vertique-security-core. Scheduled runs record the SYSTEM key `system:scheduledJob` without a delegated subject. A missing value means the origin is unknown. These fields confer no authority and do not change handler context.

## When To Use It

You rarely install this module directly — both scheduling modules depend on it. Reach for its types
when you write code that must be *aware* of jobs: a handler that reports progress or honours
cancellation (`JobContext`), an interceptor that traces or measures dispatch (`JobInterceptor`), an
audit or notification consumer that must see durable outcomes
(`JobExecutionStateTransitionListener`), or a persistence adapter for a store other than PostgreSQL
(`JobRepository`, plus `CronRepository` for persistence-backed cron).

---

## Core Concepts

### One logical job, one or many executions

`jobId` is a **label** for the logical job, stable across retries and **not unique**: two enqueues with the
same `jobId` are two executions. It is not an idempotency key. A delayed job that must not be enqueued twice
carries an `idempotencyKey` instead (see `vertique-job-delayed`); inbound events are de-duplicated by the
inbox. `JobExecution.id()` is the
**execution** identifier. A delayed job reuses one execution row across all its attempts — `id` stays
put and `attemptNumber` increments, so a specific attempt is `(id, attemptNumber)`. A cron fire
creates a distinct row each time. `attemptNumber` is zero-based and `maxAttempts` is inclusive, so
attempts remain while `attemptNumber + 1 < maxAttempts`.

### Scope

Every `JobExecution` carries a `scopeKey`, the application's partition label for the work (a tenant,
project or workspace). The enqueue call selects it explicitly (`DelayedJobClientFactory.client(...).scope(...)` or
`DelayedJob.scopeKey` in `vertique-job-delayed`); an execution that never selected one reads `default`
(`ScopeKey.DEFAULT.value()`), and `scopeKey()` is never `null`. The ambient `ScopeContext` does not
choose it. The scope is a label, not authorization: claiming, retry, retention and cron
de-duplication ignore it, so a worker claims jobs of every scope from its queue.

A running handler reads the row's scope from `JobContext.scopeKey()` or
`JobDispatchContext.scopeKey()`, and a state-transition listener reads it from
`JobExecutionStateTransitionEvent.scopeKey()`. All three are never `null`; a `JobContext` or
dispatch context built without a scope reports `default`. The framework does not bind a
`ScopeContext` from the row, so the row scope and any ambient `ScopeContext` the handler sees are two
independent values: the ambient one is whatever durable context was captured at enqueue, and it may
differ from the row or be absent.

A handler that partitions data by scope:

- **Choose one source** for the scope, the row (`scopeKey()`) or the ambient `ScopeContext`, and use
  it everywhere in the handler.
- **Compare the other** when both are present, and fail the execution on a mismatch rather than
  pick one.
- **Authorize the access itself.** The scope is a label: it is not checked at enqueue, by execution
  id, or under a service principal, so a handler that reads or writes tenant data must establish that
  the work may touch that scope.

A cron fire has no enqueue-time scope, so its `JobContext`, dispatch context and execution row all
report `default`.

### The state machine

There is no `SCHEDULED` state. Future-dated work is `ENQUEUED` with a future `scheduledAt`, and claim
queries filter by `scheduled_at <= NOW()`, so a job becomes claimable exactly when its time arrives
without a transition timer. `scheduledAt` can be `null`: a manually triggered run of a cron job
occupies no nominal tick, so its execution row and its transition events carry none (its dispatch
context reports the admission time).

| State | Meaning | Allowed next states |
|---|---|---|
| `ENQUEUED` | On the queue, awaiting a worker; may be future-dated | `PROCESSING` |
| `PROCESSING` | Claimed and running | `SUCCEEDED`, `FAILED`, `CANCELLED`, `ABANDONED`, `DEAD_LETTER` |
| `SUCCEEDED` | Completed successfully | *(terminal)* |
| `FAILED` | Attempt failed; may retry | `ENQUEUED`, `DEAD_LETTER` |
| `CANCELLED` | Cancelled through the coordinator or an operator command | *(terminal)* |
| `ABANDONED` | Interrupted — timeout or dead-node reclaim | `ENQUEUED`, `DEAD_LETTER`, `SUCCEEDED`, `FAILED` |
| `DEAD_LETTER` | Attempts exhausted; parked | *(terminal)* |

`JobState.canTransitionTo(JobState)` validates a proposed transition. `ABANDONED` is deliberately
**not** terminal and deliberately allows `SUCCEEDED`/`FAILED`: a handler can reply after the
coordinator has reclaimed its execution, and that late reply must win.

### What a handler receives

`JobContext` and `JobDispatchContext` are annotated `@DispatchContextValue` and implement
`ContextValue`, so declaring either as a handler-method parameter is enough — the dispatch layer
injects them. `JobContext` is mutable per-execution state; `JobDispatchContext` is an immutable
snapshot of the scheduling metadata (`jobId`, `executionId`, `jobType`, `attemptNumber`,
`maxAttempts`, `queue`, `scheduledAt`, `startedAt`, `parameters`, `attributes`, `scopeKey`), with
`withAttribute(String, Object)` returning a copy and `toMdcContext()` rendering the standard logging
keys `job.id`, `job.type`, `job.executionId`, `job.queue`, `job.attempt` (the scope is not a logging
key).

```java
@CronJob(id = "daily-report", cron = "0 0 8 * * *")
public Future<Void> generateDailyReport(ReportRequest request, JobContext ctx) {
    ctx.logger().info("Starting report generation");
    ctx.progress().setTotal(100);
    return ctx.runStepOnce("export-csv", () -> reportService.exportCsv(request))
            .compose(file -> {
                ctx.progress().incrementSucceeded(50);
                return ctx.runStepOnce("send-email", () -> emailService.send(file));
            })
            .map(v -> {
                ctx.progress().incrementSucceeded(50);
                if (ctx.isCancelled()) {
                    log.info("Cancellation requested");
                }
                return null;
            });
}
```

---

## Key Classes

### JobContext

Per-execution runtime API; thread-safe.

| Method | Description |
|---|---|
| `jobId()` / `executionId()` / `attemptNumber()` / `jobType()` | Execution identity |
| `scopeKey()` | The row's scope label, never `null`; `default` when the execution has none. A `default` method, so existing implementations keep compiling |
| `progress()` / `logger()` | The execution's `ProgressReporter` and buffered `JobLogger` (never `null`) |
| `isCancelled()` / `setCancelled(boolean)` | The handler's cooperative stop signal. Cron also sets it on a reply timeout or confirmed ownership loss |
| `saveMetadata(String, Object)` / `getMetadata(String, Class<T>)` | Named values; a `null` value removes the key |
| `hasCompletedStep(String)` / `runStepOnce(String, Supplier<Future<T>>)` | Step deduplication |

`runStepOnce` gives lightweight idempotency inside one execution without a transaction:

- A completed step replays its recorded result on later calls; a step whose result was `null` replays
  as `null`.
- A **concurrent** second call for the same step returns a succeeded future of `null` immediately —
  it neither waits for nor receives the first call's result. Do not fan out concurrent calls to one
  step name.
- A failed task — failed future *or* a supplier that throws synchronously — clears the marker, so the
  step runs again on the next call.

### Progress and logging

`ProgressReporter` (`setTotal`, `incrementSucceeded()`/`(long)`, `incrementFailed()`/`(long)`,
`setStatus`, `percentage`, `snapshot`) is thread-safe and always optional. `snapshot()` returns the
immutable `ProgressSnapshot(total, succeeded, failed, status)`, whose `percentage()` is
`(succeeded + failed) * 100 / total` and `0` when `total` is `0`; `ProgressSnapshot.EMPTY` is the
initial value. `JobLogger` buffers `LogEntry(level, message, loggedAt)` records with `level` one of
`"INFO"`, `"WARN"`, `"ERROR"`; call it as `ctx.logger().warn("Skipping row: missing field 'email'")`.
The scheduling module periodically drains buffered entries to `job_logs` through a `JobLogFlusher`
(below), so `logger().entries()` reflects only what is still buffered, not the whole execution's
output.

The default `JobLogger` normalizes every message as it is buffered, so no single entry can make the
persisting write fail: a `null` message is stored as `<null>`, C0 control characters are stripped
(`\n`, `\r` and `\t` are kept, so multi-line output survives), and a message longer than 8192
characters is truncated with a `…[truncated N chars]` marker. Pass unvalidated job-payload text to
the logger freely — a `NUL` inside it cannot poison the execution's log writes.

### JobLogFlusher

Drains one execution's buffered `JobLogger` entries into a `JobRepository`; one instance per
execution. `flush()` claims up to 500 buffered entries as one batch and persists them via
`JobRepository.saveLogs(UUID, List<LogEntry>)` — a successful write acknowledges the batch, a failed
write returns it to the front of the buffer so the next `flush()` retries it ahead of newer entries.
Anything beyond the 500-entry cap stays buffered for the following `flush()`.

`flush()` always returns a succeeded future: a persistence failure is logged as a warning and never
fails the job whose logs these are. That holds for every way a `JobRepository` implementation can
misbehave — a synchronous throw, a `null` return, or a write that never settles; the write itself is
bounded at 5 seconds. A write that exceeds that bound but commits afterwards leaves rows the retry
writes again, because `job_logs` has no natural key to deduplicate on; duplicate log rows are the
accepted cost of never stalling the flush loop.

`drain()` is the variant for a site that *ends* the execution. The claim is single-flight, so a
`flush()` issued while an earlier write is still outstanding claims nothing and returns an
already-succeeded future — harmless on a periodic tick, because the next tick picks the work up, but
lossy at an ending site, which has just cancelled that tick. `drain()` therefore awaits the
outstanding write and re-flushes while entries remain, which also retries a nacked batch that no
later tick would have retried. It is bounded at **4 rounds**, and a round whose write failed counts
the same as one that succeeded: a repository that is down costs a fixed number of fast rounds, and a
still-running handler that keeps appending cannot hold the ending site open. Entries left when the
rounds are spent are lost, and the loss is logged at WARN naming the execution and the entry count.
Like `flush()`, `drain()` always returns a succeeded future.

```java
JobLogFlusher flusher = new JobLogFlusher(repository, executionId, ctx);
flusher.flush(); // Future<Void>, always succeeds — periodic tick
flusher.drain(); // Future<Void>, always succeeds — execution-ending site
```

Construction with a `null` repository, a `null` execution id or a `JobContext` other than the
framework's own yields a genuine no-op flusher that never touches the repository — the case for an
execution with no persisted row to reference, or whose logger this framework does not own. The
scheduling modules (`vertique-job-cron`, `vertique-job-delayed`) own when `flush()` and `drain()` are
called; application code does not construct or call a `JobLogFlusher` directly.

### JobCompletionHandler

Turns a handler reply into a persisted outcome. Scheduling modules call it from their reply
consumers; applications rarely construct one. `handleCompletion(JobExecution, Result<?>,
BackoffStrategy)` returns `Future<Void>` and persists `SUCCEEDED` on success or on a `null` result;
on failure it calls `failAndScheduleRetry` at `now + backoff.delay(nextAttempt)` while attempts
remain, and `DEAD_LETTER` once they are exhausted, carrying the error message and exception class
name. Constructed with a `null` repository, every path is a no-op — the in-memory-only mode cron uses
without persistence.

```java
handler.handleCompletion(
        execution, result, retryCount -> Math.min(30_000L * (retryCount + 1L), 3_600_000L))
        .onFailure(err -> log.warn("Completion handling failed", err));
```

### JobCoordinator

Cluster-level lifecycle owner, constructed as `new JobCoordinator(vertx, repository, config, serverId)`.
`serverId` is this node's identity: the heartbeat row's `server_id`, which must equal the `locked_by`
value the node's repository stamps on its claims, because recovery finds a dead node's executions by
that value. `JobCoordinatorModule` passes the `@JobNodeId` binding, which `JobPostgresqlModule` and
`CronModule` and `CronPersistenceModule` also use.

**Breaking change.** The `new JobCoordinator(vertx, repository, config)` constructor, which generated
an identity of its own that no repository shared, is removed without a deprecation cycle; a
coordinator built that way heartbeated but could not recover a dead node's claims. Pass the node's
`@JobNodeId` value as `serverId`. `PgJobRepository` and `CronScheduler` lose their identity-generating
constructors the same way (see `vertique-job-postgresql` and `vertique-job-cron`).

| Method | Description |
|---|---|
| `start()` | Writes an immediate heartbeat, then starts the heartbeat and scan timers; a no-op when `enabled()` is `false` or when already started |
| `stop()` | Cancels both timers and, when this node holds no cron owners or `PROCESSING` claims and no heartbeat is outstanding, removes its heartbeat row; a no-op when not started; succeeds even if a repository call fails |
| `cancelExecution(UUID)` | Publishes on `job.cancel.<executionId>` and marks a `PROCESSING` execution `CANCELLED` at once; the future completes when the repository write has finished, not when the handler stops. There is no grace period and no `ABANDONED` step |
| `serverId()` | This node's identity, `<hostname>-<8-char suffix>` |

**Breaking change for repository providers.** Implement `serverHeartbeat(serverId, heartbeatTimeout)`
to write the current timestamp and this worker’s timeout together. A heartbeat without a timeout
must preserve any published value. Discovery, locked recovery and cleanup use the worker’s timeout.
Use the scanner’s timeout only for legacy rows with no value.

Implement and forward `serverHeartbeat(serverId, heartbeatTimeout, finished)` as well. While cron
owners are tracked, this overload replaces the normal write and separate ownership read. Commit the
marker first. Then release only the exact execution ID to job ID pairs supplied for this worker and
return its remaining tokens, including locked rows skipped during cleanup. An empty map still requests
a snapshot. An empty set confirms no tokens remain. Return `Optional.empty()` if the marker committed
but cleanup failed. A marker failure fails the call. Keep the future pending until the request settles
so the coordinator can bound outstanding writes.

Also implement `recoverCronOwners(serverId, heartbeatTimeout, qualified)` and
`removeServerIfIdle(serverId, heartbeatTimeout)`. The first operation locks the marker, checks the
nonblocking qualification predicate with the locked worker’s effective timeout and rechecks expiry against database time before removing owners
by node and abandoning that worker's processing cron rows atomically. Return an empty optional if the
check fails. Otherwise return the changed executions, even if the list is empty. The second operation
locks and checks expiry again before deleting idle membership. Local `removeServer` also keeps a marker
with ownership or processing work. Forward these operations through decorators.

The scheduler uses the internal `config()` and `hasFreshHeartbeat()` hooks to assess local readiness. The first successful write allows local admissions. A failed or expired heartbeat
suspends them. A write is given two heartbeat intervals, a claim snapshot one interval and a scan one
heartbeat timeout. These limits prevent a single unanswered call from disabling later ticks. They do
not cancel database operations. A delayed callback cannot confirm a write past its deadline.
At most three unanswered writes can be outstanding. If all three are stuck, the node suspends
heartbeats until one settles and peers may recover its jobs. Shutdown waits up to one interval for outstanding heartbeat writes and one more for the claim
check and idle removal. A late claim read cannot initiate removal. A removal already in progress
can still commit after restart. A late answer invalidates local readiness until the next confirmation.

The scanner excludes itself and needs continuous confirmed heartbeats for the longer of its own timeout and the
peer’s effective timeout before it can recover that peer. A failed heartbeat or a gap between confirmations longer than two intervals resets that period. Marker age is measured separately from the last confirmed send. After a detected outage this
gives healthy workers time to refresh their markers. A worker returning later can still overlap a successor.
The coordinator snapshots claims before the locked recheck. Cron recovery never depends on reading
a processing execution, and no cron command is replayed. A failed snapshot keeps the marker for retry.
`onHeartbeat(listener)` registers a callback for confirmed writes and returns a deregistration action.

It heartbeats every `nodeHeartbeatIntervalMs`, scans every `scanIntervalMs` for nodes whose heartbeat
is older than the timeout each node published, and recovers each orphan it finds: a `DELAYED` execution with
attempts remaining is atomically abandoned and re-enqueued, an exhausted one is dead-lettered, and
any other type (`CRON`) is marked `ABANDONED` so its schedule re-fires normally. Cancellation is
immediate and the handler is not awaited: the repository write marks the execution `CANCELLED`
whether or not the handler ever sees the signal, and the published signal only sets the in-process
flag a handler can poll to stop early. A handler reply that arrives after the cancel is ignored —
`completeExecution` accepts only a `PROCESSING` or `ABANDONED` execution, so it returns
`Optional.empty()` for a `CANCELLED` one: the outcome of the reply is not persisted and no listener
is notified. An execution in any state other than `PROCESSING`, including `ENQUEUED` and
`ABANDONED`, is left as it is by a cancel. The dead node's heartbeat row is deleted **only
when it is still expired and idle after recovery**. If a recovery write fails, the row stays so the next
scan rediscovers the node, because deleting it early would strand a still-`PROCESSING` orphan
permanently. For the same reason `stop()` keeps this node's own row while executions it claimed are
still `PROCESSING` or it owns a cron job: the row expires and a surviving node recovers
whatever is left. `start()` completes once its initial heartbeat write has settled.

Each subsequent non-cron recovery write is **fenced by the claim**. It adds `locked_by = <dead server id>` and
`attempt = <attempt read>` (and requires the row to still be `PROCESSING`) to its predicate. When two
surviving nodes read the same orphan, another node claims it again between the scan's read and its write,
or a node that stalled past the heartbeat timeout wakes and claims its own orphan again (the same
`locked_by`, a new attempt), the later write matches no row and recovery leaves the new claim alone, so the
execution does not run twice. A fenced write that matches nothing is
a normal outcome: the coordinator skips that execution, logs at `DEBUG`, writes nothing more for it, and
rechecks expiry and idleness once the other recoveries have committed.

Applications do not call `start()` or `stop()`: `JobCoordinatorModule` deploys a verticle that does
(see Module Dagger Bindings). The coordinator therefore writes a heartbeat to
`job_server_heartbeats` every `nodeHeartbeatIntervalMs` and scans every `scanIntervalMs` on every node
that installs a scheduling module with persistence; set `job.coordinator.enabled: false` to turn both
off only if no persistent single-instance jobs are registered.

### JobCoordinatorConfig

Use positive heartbeat and scan intervals and a positive heartbeat timeout of at least three heartbeat
intervals. Invalid values fail construction of an enabled coordinator.

**Shared schema requirement.** Set every worker’s timeout to at least three times the longest
heartbeat interval on that schema, including delayed-only workers. Validation checks only local
settings. Otherwise a short database outage can expire a fast worker between two successful
heartbeats of a slow scanner, causing takeover while the fast worker is still running.

Parsed from `job.coordinator`. Every field has a default, so the section may be omitted entirely.

| Field | Default | Description |
|---|---|---|
| `enabled` | `true` | When `false`, no timers start and no background work runs |
| `nodeHeartbeatIntervalMs` | `10000` | How often this node writes its heartbeat |
| `nodeHeartbeatTimeoutMs` | `60000` | Age at which peers can treat this worker’s marker as expired |
| `scanIntervalMs` | `30000` | Interval between dead-node scans |
| `executionTimeoutMs` | `120000` | Default reply timeout for delayed and persistent cron jobs. Persistent cron supports `cron.jobs.<id>.executionTimeoutMs` overrides. Set to `0` to disable |
| `progressFlushIntervalMs` | `10000` | Interval for flushing changed progress snapshots; `0` disables |

```yaml
job:
  coordinator:
    executionTimeoutMs: 120000
    progressFlushIntervalMs: 10000
```

The last two are read here and applied by the scheduling modules' dispatchers, so every queue shares
one timeout policy.

### Invariants & Gotchas

- **Retry persistence is all-or-nothing.** A retryable failure records the `FAILED` attempt and
  re-enqueues in one transaction; an interruption does the same for `ABANDONED`. A crash between the
  two writes cannot strand an execution in an intermediate state.
- **Terminal writes are idempotent.** `completeExecution`, `failAndScheduleRetry` and
  `abandonAndScheduleRetry` return `Optional.empty()` when no row transitioned — an already-terminal
  execution — and no listener fires for that no-op.
- **`logger()` output is durable, not a live transcript.** The default `JobContext` buffers entries
  in memory; the scheduling module drains them through a per-execution `JobLogFlusher` on the
  progress-flush tick and after every path that ends the execution, plus a bounded cutoff drain at
  shutdown. Delivery is at-least-once on a known write failure — a failed batch is retried at the
  front of the buffer, ahead of newer entries — and a flush failure never fails the job. Because
  flushed entries are removed from the buffer, `logger().entries()` returns only what is still
  buffered, not everything the execution has logged.
- **The ending-site retry is bounded at 4 rounds.** A periodic tick can retry a failed write
  indefinitely, but a site that ends the execution has cancelled that tick, so its `drain()` gets a
  fixed budget: 4 rounds, counting failed rounds. Entries a sustained write outage leaves behind when
  the budget is spent are lost, and reported at WARN.
- **Log messages are normalized, not stored verbatim.** A `null` message becomes `<null>`, C0
  control characters are dropped (tabs, newlines and carriage returns survive), and messages are
  truncated at 8192 characters. Do not use `logger()` output as a byte-exact record of a payload.
- **`getMetadata` does not type-check.** The `Class<T>` argument documents intent only; the value is
  cast unchecked, so a wrong type surfaces as `ClassCastException` at the call site.
- **`JobExecution.payload` is not copied.** The compact constructor copies `parameters` and
  `attributes` but keeps `payload` as an opaque reference — do not mutate it after construction.
- **Interceptor and listener callbacks are synchronous and must not block.** They run on the
  job-completion thread, which may be an event loop, a timer, or an event-bus callback.

---

### Framework seams

`DefaultJobContext`, `DefaultJobLogger`, `DefaultProgressReporter`, and `SchedulerMdcScope` are the
framework implementations behind the contracts above, and their Javadoc marks them INTERNAL. They
are outside this module's compatibility promise: an application receives a `JobContext` (and its
`JobLogger` and `ProgressReporter`) from the framework and never constructs one.

## Administration

`JobExecutionQueryService` and `JobOperations` sit alongside `JobRepository`. Custom worker stores
keep compiling and can implement either interface independently. For PostgreSQL, install the
opt-in bindings supplied by `vertique-job-postgresql`.

**The host authorizes access.** Both services are trusted application APIs. They read no security context and
no ambient scope. A host that exposes them to callers must

- authorize each operation itself, with separate permission for input, for diagnostic text and logs,
  and for each command;
- restrict `list` and `schedules` through the filter's `scopeKeys` (`null` is every scope, an
  empty set is none);
- for a method or command that takes an execution id, compare `getScopeKey(id)` with the caller's
  scopes first, and answer a hidden execution like a missing one.

### `JobExecutionQueryService`

Package `dev.vertique.job.query`. Read-only. Every failure, validation included, fails the returned
`Future`.

| Method | Returns | Bounds and cost |
|---|---|---|
| `list(filter, sort, page)` | `Page<JobExecutionSummary>` | Forward keyset paging, 1–100 rows per page; no input, error message or propagation metadata |
| `getScopeKey(id)` | `String` | Reads only the stored scope; the authorization lookup |
| `getById(id)` | `JobExecutionDetail` | Progress counters, initiation and operator attribution, replay links and `cancelEligible` / `retryEligible`, which describe the row as read and promise nothing about a later command |
| `diagnostics(id)` | `JobDiagnostics` | Error message and progress status, each cut at 4,096 code points with a truncation flag |
| `payload(id)` | `JobInput` | Payload and parameters as JSON text. Over 1,048,576 UTF-8 bytes combined it fails with `JobPayloadTooLargeException`; nothing partial is returned |
| `logs(id, levels, page)` | `Page<JobLogItem>` | Newest first, each message cut at 8,192 code points |
| `schedules(filter, page)` | `Page<JobScheduleSummary>` | Recorded cron definitions in scope `default`. For managed jobs `enabled=false` means paused. A stored row does not establish a live registration. |

Error text, logs and input are application content and are **not redacted**.

The service offers no counts, backlog size or backlog age. Derive job statistics from observed
execution events and keep their history in a metrics backend.

Pages use the store-neutral `PageRequest` and `Page` of `dev.vertique.core.pagination`: start with
`PageRequest.first(limit)` and continue with `PageRequest.after(page.nextCursorToken(), limit)`. The
request's limit is the page size and may change between pages. A page never carries a previous-page
token.

A cursor is only a position. Pass the same filter and sort on every page; the store rejects a
malformed cursor, a backward one and one of the wrong shape with `ValidationException`, but does not
bind a cursor to a filter, so a host that hands cursors to clients protects them itself.

### `JobOperations`

Package `dev.vertique.job.operations`. Both commands name the execution and the zero-based attempt
number the caller observed, so neither acts on a later attempt. Both apply only to executions of job type
`DELAYED`.

- **`cancel(id, expectedAttemptNumber)`** moves a `PROCESSING` attempt to `CANCELLED`. Repeating it for
  that attempt succeeds with `changed = false`. The state change is durable when the future succeeds;
  the transition event and the `job.cancel.<id>` stop signal follow the commit on a best-effort basis,
  and the handler may run to the end. Unlike `JobCoordinator.cancelExecution(UUID)`, it checks the job
  type and attempt and tells the caller when nothing matched.
- **`retry(id, expectedAttemptNumber)`** enqueues a **new** execution from a `DEAD_LETTER` one, copying
  its input, context, scope and idempotency key, at attempt 0. The source stays dead-lettered and
  records the successor's id; repeating the command while the source exists returns that id with
  `created = false`. The links are not maintained by retention, so either id can point at a purged
  execution. Once the source is purged, a repeat fails as not found. Side effects of the earlier
  attempts are not undone.

**Retry is closed by default.** An application contributes each handler address and queue that is safe
to run again as a `JobRetryTarget` (exact match, no wildcard). Contribute a pair only if its handler
tolerates processing the same input again and takes its scope from the persisted job. An
implementation may refuse more; see `vertique-job-postgresql` for the stored-context rule it applies.

### Failures

Job-specific exceptions are in `dev.vertique.job.exception`. Filter construction validates UTC years 1 through 9999 and microsecond precision before a query reaches the store.

| Failure | Meaning |
|---|---|
| `ValidationException` | Invalid argument, filter, window or cursor |
| `JobExecutionNotFoundException` | No execution with that id, including a purged one |
| `JobPayloadTooLargeException` | Stored input is over the `payload` limit |
| `JobOperationConflictException` | The command had no effect; `reason()` is `ATTEMPT_CONFLICT` (type, state or attempt differs), `RETRY_UNAVAILABLE` (not an opted-in target, or its stored context is not replayable) or `KEY_IN_USE` (another unfinished execution holds the idempotency key) |
| `JobStoreUnavailableException` | Transient store failure or timeout. **A command may have committed**: read the execution, or repeat the identical command, before doing anything else |
| `JobStoreException` | Any other persistence or decoding failure |

Messages of the two store exceptions name the operation and a category only; the underlying failure
is the cause.

## Extension Points

### JobRepository

The persistence SPI. Bind `dev.vertique:vertique-job-postgresql`'s `JobPostgresqlModule` for the
supported implementation, or implement this interface to back jobs with another store. In-memory cron
runs without it; delayed jobs require it, and persistence-backed cron requires it together with
[`CronRepository`](#cronrepository). Every method returns a `Future`:

| Concern | Methods |
|---|---|
| Lifecycle | `save`, `updateState`, `claimNextJob`, `heartbeat`, `findStale`, `findById` |
| Terminal + retry | `completeExecution`, `scheduleRetry`, `failAndScheduleRetry`, `abandonAndScheduleRetry` |
| Dead-node recovery | `completeClaimedExecution`, `abandonClaimedAndScheduleRetry` |
| Auxiliary records | `saveLogs` |
| Node heartbeats | `serverHeartbeat`, `findDeadServers`, `recoverCronOwners`, `removeServerIfIdle`, `removeServer`, `findByLockedBy` |

Obligations an implementation must honour:

- `heartbeat(executionId, progress)` must ignore a late update to a cron row outside `PROCESSING`.
  Check the state in the write so a periodic flush cannot overwrite the completion snapshot.
- `claimNextJob(queue, batchSize)` transitions `ENQUEUED` → `PROCESSING` atomically, filters
  `scheduled_at <= NOW()`, and claims in descending `priority` order (the PostgreSQL implementation
  breaks ties by ascending `scheduledAt`). Two workers must never claim the same row.
- `completeExecution(id, newState, errorMessage, errorType, progress)` accepts **both** `PROCESSING`
  and `ABANDONED` as the current state, so a late handler reply overwrites a coordinator-injected
  `ABANDONED` mark. It returns the persisted execution, or `Optional.empty()` when the
  `(current → newState)` pair is not a valid transition.
- `failAndScheduleRetry` and `abandonAndScheduleRetry` apply both writes in one transaction and
  return the **pre-re-enqueue** snapshot (`FAILED` and `ABANDONED` respectively) even though the
  committed row is `ENQUEUED`, so an audit consumer sees the attempt that failed. `Optional.empty()`
  signals a no-op.
- `completeClaimedExecution` and `abandonClaimedAndScheduleRetry` are the claim-fenced variants of
  `completeExecution` and `abandonAndScheduleRetry` that `JobCoordinator` uses for dead-node recovery.
  They take the claim owner (`lockedBy`) and the attempt number read (`claimedAttempt`), and must match a
  row only while it is still `PROCESSING` under that owner at that attempt, returning `Optional.empty()`
  otherwise. Both writes of the retry apply all three predicates. They are abstract: there is no default
  that falls back to the unfenced writes, so a repository that cannot test the claim cannot take part in
  dead-node recovery. A decorator must forward both to its delegate unchanged, or it removes the fence.

  **Breaking change.** These two methods were `default` methods without the `claimedAttempt` parameter,
  delegating to the unfenced writes. They are now abstract and take `claimedAttempt` after `lockedBy`.
  There is no deprecation cycle: every `JobRepository` implementation and decorator must declare both, and an
  implementation that takes part in recovery must apply the three predicates atomically.
- `save` of an execution whose `idempotencyKey` is not `null` stores it only if no unfinished execution
  (any state except `SUCCEEDED`, `CANCELLED` and `DEAD_LETTER`) of the same handler and scope holds the key;
  otherwise it stores nothing and returns the holder's id. A custom `JobRepository` that cannot enforce this
  must reject such an execution instead of storing a duplicate. `vertique-job-delayed` is the only producer
  of keys.
- `removeServer` must tolerate a missing row.

The records `JobExecution` (both repositories) and `CronJobSchedule` (`CronRepository`) are constructed
**positionally**, so their component order is part of this contract:

- `JobExecution(id, jobId, jobType, handler, queue, state, attemptNumber, maxAttempts, payload,
  priority, lockedBy, scheduledAt, enqueuedAt, startedAt, completedAt, errorMessage, errorType,
  progress, parameters, attributes, metadata, scopeKey, idempotencyKey, initiatedBy)` has 24 components.
  The 23-argument constructor omits attribution, as do the older
  22-argument (without `idempotencyKey`, reads no key) and 21-argument (also without `scopeKey`,
  reads `default`) constructors. The compact constructor copies
  `parameters`/`attributes`, defaults `progress` to `ProgressSnapshot.EMPTY` and `metadata` to
  `DurableMetadata.empty()`, and maps a `null` `scopeKey` to `default`. A repository must persist
  `scopeKey`, `idempotencyKey` and `initiatedBy` with the execution and return them unchanged on every read.
  Use `withInitiatedBy` to set the origin. These helpers preserve all three values — `withState`, `withProgress`, `withPayload`,
  `withLockedBy`, `withError`, `withStarted(Instant, String)`, `withCompleted(Instant)`.
- `CronJobSchedule(jobId, cronExpression, handler, target, executionMode, timezone, enabled,
  overlapPolicy, tracked, lastFiredAt, nextFireAt, revision, resumedAt)` — 13 components.
  `managed()` tests whether `revision` is present. Zero is the first managed revision. A managed job
  is paused when `enabled` is false. `resumedAt` is the latest resume time, or null until the first resume.
  Use the administration API in `vertique-job-cron` to change this state. `executionMode` is `"EVERY_INSTANCE"` or `"SINGLE_INSTANCE"`;
  `overlapPolicy` is `"SKIP"` or `"QUEUE_ONE"`. `handler` may be `null` for `service:` targets, and
  `target` is `null` on rows written before that component existed — derive it as
  `"eventbus:" + handler` in that case.

### CronRepository

The persistence SPI for cron schedules, tick election and the control state of managed cron jobs
(`dev.vertique.job.CronRepository`). `JobPostgresqlModule` binds it next to `JobRepository`. It must
store executions where the scheduler's `JobRepository` completes and recovers them: **pair the two
over the same store, schema placement and node identity**. Nothing checks the pairing at startup.

| Concern | Methods |
|---|---|
| Schedule rows | `saveSchedule(schedule)`, `updateScheduleFireTimes(jobId, lastFiredAt, nextFireAt)` |
| Schedule reads | `findSchedule(jobId)`, `findSchedule(jobId, timeout)`, both `Future<Optional<CronJobSchedule>>` |
| Ordinary election | `electTick(execution)` |
| Single-instance ownership | `activate(jobId, executionId)`, `release(jobId, executionId)`, `revoke(jobId, executionId)` |
| Managed state | `provision(schedules, timeout)`, `change(jobId, expectedRevision, paused, timeout)` |
| Managed admission | `admitManagedTick(execution, timeout)`, `admitManual(execution, timeout)` |

Obligations an implementation must honour:

- `saveSchedule` is an upsert of the definition and is called best-effort. It must preserve a managed
  row's enabled flag, revision and resume boundary, even when the save finishes late.
- `provision` is the required initialization of managed rows: it is idempotent, fails if any row could
  not be initialized, and is the only operation that can make a schedule managed. A new row starts
  active at revision 0; an unmanaged row is promoted at revision 0 with its current enabled flag; an
  already managed row keeps its enabled flag, revision and resume boundary.
- Both lookups return the complete `CronJobSchedule` in **one read**. An empty result means the
  row is missing. A row with a null revision is present and unmanaged. Live status and managed
  recovery use the timed lookup and require a managed row.
- Registration passes null for both trailing fields. Both `saveSchedule` and `provision` ignore
  caller-supplied revision and resume time, even when the caller passes a previously read schedule.
- All successful admissions and elections persist the execution under the supplied `execution.id()`. The
  dispatcher and completion callback use this ID.
- `electTick` serves `SINGLE_INSTANCE` jobs that are not managed. It inserts the execution if no execution
  holds `(jobId, scheduledAt)` and reserves the job for it in the same transaction. It reads no control
  state. It returns a `TickOutcome`: `ELECTED`, `LOST` when the tick is already taken, or `BUSY` when the
  tick is free but another execution owns the job. A missing marker, a marker with no published timeout or an expired marker returns `NOT_READY` before insertion. A transient connection failure or timeout before tick admission work starts also returns `NOT_READY`. After reserving the job, the store checks freshness again. Expiry during a lock wait rolls back the insert and reservation and reports the same refusal for the tick or manual call.
- `admitManagedTick` locks the job's row and, in the same transaction, returns `REFUSED` while the job is
  paused or for a tick at or before the resume boundary, and otherwise performs the same insert and
  reservation. No outcome advances the revision. Only `ELECTED` leaves anything written.
- `change` returns `ChangeOutcome.Applied(schedule)` with the full schedule even on a no-op (only a
  change advances the revision), or `ChangeOutcome.Stale` on a revision conflict. `admitManual`
  returns `ManualOutcome.Admitted(executionId, admittedAt)`, `ManualOutcome.Paused`, `ManualOutcome.Busy` or `ManualOutcome.NotReady` for a missing marker, a marker with no published timeout or an expired marker.
  Only `Admitted` leaves anything written, and a failed `admitManual` says nothing about whether the run
  committed.
- Every writing managed operation serializes on the job's row in one short `READ COMMITTED`
  transaction. A timeout covers connection acquisition and lock waits; after it the implementation
  starts no further work for the call, although a commit already sent can still take effect.

#### Single-instance ownership

At most one execution owns a job, across all nodes and across scheduled, catch-up and manual runs. The
owner's token is the execution id and its worker is `execution.lockedBy()`, which must not be null.

| Owner | How it is reached | How it ends |
|---|---|---|
| Reserved | An `ELECTED` tick or an `Admitted` manual run, in the transaction of the insert | `activate`, `release`, `revoke`, or peer recovery or a successor’s admission after 60 s of database time |
| Running | `activate` returned `true` | `release` with the same token or qualified recovery of the expired worker |

- **Enter the handler or send to it only after `activate` returned `true`.** `false` means the
  reservation expired, was replaced or removed, or was already activated.
- **Release only when the work has actually ended or is known never to have started.** A timeout, a
  dropped reply, a missed heartbeat or a stopped scheduler establishes neither.
- **Use a fresh execution ID per attempt**, even after purge. Share one guard across all deliveries and
  policy attempts for that token. If activation fails ambiguously, only this guard may release after
  permanently closing entry and establishing that nothing was invoked or sent. A failed duplicate
  cannot establish that by itself.
- `release` and `revoke` match the token, so repeating them is safe and a late call cannot clear a
  successor.
- Hold the worker’s existing heartbeat row through admission. Check freshness under the lock before inserting.
  Use the combined heartbeat result only for tokens already tracked when the write started.
  A confirmed loss requests cooperative cancellation for unfinished work. A confirmed absence ends
  release retries for finished work. An unknown snapshot does neither.
  Never change the execution to CANCELLED because of a lost token.
- Call `electTick`, `activate`, `release` and `revoke` on a Vert.x context. The scheduler accepts
  answers from another context. It waits two seconds for an ordinary election, activation or each
  release attempt. Store calls can outlive this wait. Return a release future that settles with the
  actual request so the scheduler can limit unanswered direct calls to three per job across executions. Revocation of an
  unused reservation is best effort. The reservation also expires in the database.

A worker displaced during a pause or partition can still run concurrently with its successor. It is not exactly-once delivery and does not
cancel or fence work that a handler leaves running after it replied.

**Breaking change.** `electTick` and `admitManagedTick` return `Future<CronRepository.TickOutcome>`
instead of `Future<Optional<UUID>>`, `ManualOutcome` gains `Busy`, and an implementation adds `activate`,
`release` and `revoke`. Replace a present id with `ELECTED` and take the id from the supplied execution.

**Breaking change.** Cron persistence moved from `JobRepository` to `CronRepository`, and the former
`dev.vertique.job.control.CronControlStore` is merged into it. There is no deprecation cycle or
compatibility layer. To migrate:

| Before | After |
|---|---|
| `JobRepository.saveSchedule`, `JobRepository.updateScheduleFireTimes` | Same signatures on `CronRepository` |
| `JobRepository.tryInsert(execution)` | `CronRepository.electTick(execution)` |
| `JobRepository.findSchedule(jobId)` returning `Optional<CronJobSchedule>` | `CronRepository.findSchedule(jobId)` returning `Optional<CronJobSchedule>` |
| Schedule constructors and record patterns | Append `revision` and `resumedAt`. Pass `null, null` for registration. Recompile callers. |
| `CronControlStore.find` | `CronRepository.findSchedule(jobId, timeout)`, then require a present, managed schedule |
| `CronControlStore.admitTick` | `CronRepository.admitManagedTick` |
| `CronControlStore.provision`, `change`, `admitManual` and their outcome types | Same names on, and nested in, `CronRepository` |
| `CronControlStore.isBoundTo` | Removed; pair the repositories when wiring |

A custom `JobRepository` drops the four cron methods. An application that uses
`CronPersistenceModule` with a custom store also binds a `CronRepository`.

### JobInterceptor

Cross-cutting observation around dispatch. `JobInterceptor extends OrderedExtension`, so instances
sort by extension phase ascending, then `priority()` ascending, then `orderKey()` (the fully
qualified class name by default). Both methods default to no-ops.

```java
public interface JobInterceptor extends OrderedExtension {
    default void onDispatch(JobDispatchContext ctx) {}
    default void onComplete(JobDispatchContext ctx, Result<?> result,
                            Instant startTime, Instant endTime) {}
}
```

`onDispatch` fires before the handler send; `onComplete` fires when the reply arrives, **before**
persistence, and only on the handler-reply path. Both are synchronous observers, and an exception
thrown by one interceptor is logged and swallowed so the rest still run. `result` is `null` when the
reply body was not a `Result`.

```java
@Singleton
public class MetricsJobInterceptor implements JobInterceptor {

    private final MeterRegistry registry;

    @Inject
    MetricsJobInterceptor(MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void onComplete(JobDispatchContext ctx, Result<?> result,
                           Instant startTime, Instant endTime) {
        registry.timer("job.duration", "job", ctx.jobId(), "type", ctx.jobType().name())
                .record(Duration.between(startTime, endTime));
    }
}

// In an application Dagger module:
@Provides @IntoSet
static JobInterceptor metricsInterceptor(MetricsJobInterceptor interceptor) {
    return interceptor;
}
```

### JobExecutionStateTransitionListener

Observation of **persisted** transitions. Where `JobInterceptor.onComplete` sees only the
handler-reply path before persistence, this listener fires after the database row has actually
transitioned — on every path, including retry, timeout, dead-node recovery, cancellation and
dead-lettering. Delivery requires a repository that emits these events;
`dev.vertique:vertique-job-postgresql` decorates its `JobRepository` binding to do so.

```java
public interface JobExecutionStateTransitionListener {
    void onStateTransition(JobExecutionStateTransitionEvent event);
}
```

The event is a curated, safe-by-type record with components, in order: `executionId`, `jobId`,
`jobType`, `queue`, `newState`, `attemptNumber`, `maxAttempts`, `errorType`, `scheduledAt`,
`enqueuedAt`, `startedAt`, `completedAt`, `metadata`, `scopeKey`. `errorType` is the fully qualified exception
class name, or `null` on success; `newState` may be the non-terminal `ABANDONED`; `startedAt` is
`null` when the job never ran; `metadata` is the persisted `DurableMetadata` document and is never
`null`; `scopeKey` is the row's scope, `default` when none was set, and never `null`. The record
keeps a public constructor without `scopeKey` that reads `default`. The record deliberately omits the payload, the raw error message, and the
`parameters`/`attributes` maps.

Implementations **must not block** — the call is synchronous on the completion thread. Submit async
work fire-and-forget rather than chaining on it. An exception from one listener is logged and
swallowed; later listeners still run.

```java
@Provides @IntoSet
static JobExecutionStateTransitionListener myListener(MyStateTransitionListener l) {
    return l;
}
```

---

## Module Dagger Bindings

`JobModule` declares the empty `Set<JobInterceptor>` and
`Set<JobExecutionStateTransitionListener>` multibindings so both resolve even when nothing is
contributed. It also binds `@JobNodeId String`, this node's job-scheduling identity
(`<hostname>-<8-char suffix>`, scoped once per component), which the coordinator heartbeats under and
the PostgreSQL repository and persistence-backed cron scheduler stamp as `locked_by`. A custom
`JobRepository` that records claim ownership should inject it rather than generate its own. Include
`JobModule` whenever any job scheduling module is used — the scheduling modules already include it
transitively.

`JobCoordinatorModule` includes `JobModule` and provides `JobCoordinatorConfig` (parsed from
`job.coordinator`) and the singleton `JobCoordinator`, built with the `@JobNodeId` identity, and
requires a bound `JobRepository`. `CronPersistenceModule` (which also requires a bound
`CronRepository`) and `DelayedJobModule` include it, so an application lists it explicitly only when wiring the coordinator
without either of those. It also contributes one `VerticleDeployment` named `job-coordinator` (one
however many modules include it) whose verticle calls `start()` when it deploys and `stop()` when it
undeploys. It deploys in the `SERVICES` phase at priority 50, below the priority 100 of the delayed-job
pollers and the cron scheduler. Verticles deploy in ascending and undeploy in descending priority, so
the claimers deploy only after the initial heartbeat write has settled (when that write fails, the next
periodic heartbeat writes the row). Heartbeats continue through the scheduler drain. The coordinator’s shutdown step runs after service shutdown and before
the database pool closes. An idle node can then remove its marker. Unfinished work keeps the marker
available for recovery. Delayed pollers may still be deployed. A coordinated claim must hold the
worker’s marker until commit and yield no work when it is absent. A host that does not deploy the `Set<VerticleDeployment>` must call `start()` and `stop()` itself, in that order
around its claimers.

```java
@Component(modules = {VertxModule.class, JobPostgresqlModule.class, JobCoordinatorModule.class})
public interface AppComponent { ... }
```

---

## Dependencies

- **core** — `PageRequest` and `Page` in the signatures of `JobExecutionQueryService`; `ContextValue` and `@DispatchContextValue` (handler-parameter injection), `Result`
  (dispatch outcomes), `DurableMetadata` (durable propagation context on `JobExecution` and the
  transition event), `OrderedExtension` (interceptor ordering), and `ConfigParser` /
  `JsonConfigPaths` (the `job.coordinator` parse boundary).
- **resilience** — the `BackoffStrategy` contract used for retry delays.
- **deploy** — `VerticleDeployment`, through which `JobCoordinatorModule` deploys the coordinator.
- **jackson-databind** — `@JsonDeserialize`, which Lombok's `@Jacksonized` generates on the config builders.
