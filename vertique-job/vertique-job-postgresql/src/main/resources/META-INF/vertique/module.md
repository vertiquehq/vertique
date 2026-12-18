<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Job PostgreSQL Module

> **Status:** Stable
> **Package:** `dev.vertique.job.postgresql`
> **Artifact:** `vertique-job-postgresql`
> **Depends on:** `dev.vertique:vertique-job-core`, `dev.vertique:vertique-db-postgresql`,
> `dev.vertique:vertique-core`, plus `dev.vertique:vertique-job-cron` and `dev.vertique:vertique-services` for the
> execution retention job. `dev.vertique:vertique-db-flyway` is test-scope here; the application
> supplies the migration runner.

PostgreSQL implementation of the `JobRepository` and `CronRepository` SPIs defined in `job-core`. Persists job execution state, logs, cron schedule definitions, single-instance cron ownership, and node heartbeats. Uses `FOR UPDATE SKIP LOCKED` for concurrent-safe job claiming without external coordination. Provides a transactional `save(execution, SqlClient)` overload for outbox-pattern enqueue. Flyway migrations are bundled at `classpath:db/migration/job`. `JobMigrationsModule` declares them as the `job` migration instance for named Flyway instances, and the optional `db.schemas.job` setting places the job tables in one schema for both the migrations and the repository.

It also provides opt-in [operator queries and commands](#operator-queries-and-commands) with their own
Dagger module. The [cron repository](#cron-repository) needs no module of its own: `JobPostgresqlModule`
binds it.

---

## Key Classes

### `PgJobRepository`

Extends `PgSqlRepository` and implements `JobRepository`. All SQL operations use the Vert.x reactive PostgreSQL client. JSONB columns (`progress`, `parameters`) are serialized as Vert.x `JsonObject` instances, which the pg-client driver handles natively. `payload` stores whatever JSON value the payload serializes to, so a `String`, a number, a `Boolean`, a `UUID` or a list is stored as a JSON scalar or array rather than wrapped in an object, and `JobExecution.payload()` returns that JSON value. `save` and `CronRepository.electTick` fail their returned future with `IllegalArgumentException`, before any statement runs, for a payload that cannot be serialized, that serializes to JSON `null`, or that the process JSON codec cannot read back, such as a number over its digit limit. The message names the payload type, never its value.

A version before scalar payloads cannot read a row holding a non-object payload, and such a row fails every claim of the batch that selects it. Finish rolling out before enqueuing scalar or list payloads, and drain those rows before rolling back. Rows with object payloads are unaffected in both directions.

Stamps its node identity as `locked_by` on the executions it claims. `JobPostgresqlModule` passes the `@JobNodeId` value from `JobModule`, the same identity the `JobCoordinator` heartbeats under, so a surviving node's coordinator finds a dead node's claims by its heartbeat row. Build the repository by hand only with the node's `@JobNodeId` value as `nodeId`, so a coordinator can recover its claims.

**Breaking change.** The two- and three-argument constructors, which generated their own `<hostname>-<8-char suffix>` value that no coordinator shared, are removed without a deprecation cycle, and with them the `@Inject` constructor: a component that did not include `JobPostgresqlModule` and relied on Dagger constructing `PgJobRepository` must include the module (which binds `@JobNodeId`) or provide the repository itself.

**Constructors:**

```java
public PgJobRepository(Pool pool, PgDbExceptionMapper exceptionMapper, DbSchemas schemas, String nodeId)
```

The constructor qualifies every job table (`job_executions`, `job_logs`, `job_schedules`, `job_server_heartbeats`, and through the cron repository `job_cron_owners`) with the schema that `schemas` maps to `job`; with `DbSchemas.empty()` or no `job` entry the tables stay unqualified and resolve through the connection's default schema. It also takes the node identity to claim under and rejects a `null` or blank one with `IllegalArgumentException`. The mapping is validated when the repository is constructed: a schema that is not a single valid PostgreSQL identifier throws `IllegalArgumentException` before any query runs (see `PgTableNames` in `dev.vertique:vertique-db-postgresql`). SQL in this document is shown with unqualified table names.

**Scope:** `save`, the transactional `save` and `CronRepository.electTick` write `JobExecution.scopeKey()` to `job_executions.scope_key`, and every read maps it back, so a custom `JobRepository` implementation must also persist `scopeKey` and return it unchanged, or its rows read `default`. Applications select the scope with `DelayedJobClientFactory.client(...).scope(...)` or `DelayedJob.scopeKey`; an unselected job is in `default`. The scope is a label, not authorization: it is not checked at enqueue, by id, or under a service principal, and the claim, retry, retention and cron de-duplication queries do not read it. Row scope and the ambient `ScopeContext` are independent, so a handler that partitions data chooses one source, compares the other when both are present, fails on a mismatch, and authorizes access itself.

**Transactional save overload:**

`PgJobRepository` exposes a second `save` overload not in the `JobRepository` interface, used by `DelayedJobService` for outbox-pattern enqueue:

```java
public Future<UUID> save(JobExecution execution, SqlClient client)
```

**Claim implementation:**

`claimNextJob(queue, batchSize)` runs inside a single transaction:
1. Selects eligible rows: `WHERE queue = $1 AND state = 'ENQUEUED' AND scheduled_at <= NOW() ORDER BY priority DESC, scheduled_at ASC LIMIT $2 FOR UPDATE SKIP LOCKED`
2. Updates claimed rows: `SET state = 'PROCESSING', started_at = NOW(), locked_by = <nodeId> WHERE id = ANY($2)`

Concurrent pollers claim distinct rows. Once this repository attempts its own node heartbeat, selection also takes a key-share lock on that marker. If cleanup removed it, polling returns an empty batch until the next successful heartbeat. Standalone pollers without a coordinator still claim directly. Share one worker repository between the coordinator and poller and start heartbeating before polling.

**`completeExecution()`** guards on the state *pair*, not on the source state alone: from `PROCESSING` any of `SUCCEEDED`, `FAILED`, `CANCELLED`, `ABANDONED`, `DEAD_LETTER` is accepted, and from `ABANDONED` only `SUCCEEDED`, `FAILED`, `DEAD_LETTER` — so `ABANDONED` → `ABANDONED` is rejected. Accepting `ABANDONED` as a source state, enabling late handler completions to overwrite the coordinator's ABANDONED mark. The SQL ends with `RETURNING *`; the row is mapped via `returningOptional()` to `Future<Optional<JobExecution>>`. `Optional.empty()` signals an idempotent no-op (the execution was already terminal — zero rows updated); a present value carries the persisted execution and is passed to `NotifyingJobRepository` for listener fan-out.

**`scheduleRetry()`** accepts `FAILED` or `ABANDONED` as the current state and resets `started_at`, `completed_at`, `locked_by` while incrementing the attempt counter. A zero-row update (execution not in `FAILED`/`ABANDONED`) now fails with `IllegalStateException` rather than silently no-oping, preventing a `PROCESSING`-state retry that would never schedule.

**`failAndScheduleRetry()`** and **`abandonAndScheduleRetry()`** share one private `markAndScheduleRetry(markState, …)` helper that runs both retry writes in one transaction (`transaction().execute(conn -> …)`): step 1 records `markState` (`FAILED` or `ABANDONED`) via the `RETURNING *` `SQL_COMPLETE` — subject to its state-pair guard, so it transitions only from a valid source (a `PROCESSING` row; an already-`ABANDONED` row passed to `abandonAndScheduleRetry` is rejected and yields empty) — and step 2 re-enqueues the same row via `SQL_SCHEDULE_RETRY` (`markState` → `ENQUEUED`). If step 1 transitioned no row the result is `Optional.empty()`; if step 2 unexpectedly updates no row the transaction rolls back so neither write persists. This guarantees a retryable execution is never left stranded in `FAILED` or `ABANDONED`.

**`completeClaimedExecution()`** and **`abandonClaimedAndScheduleRetry()`** are the fenced variants dead-node recovery uses. They run the same writes with `AND state = 'PROCESSING' AND locked_by = <dead server> AND attempt = <attempt read>` added (`SQL_COMPLETE_CLAIMED`, and `SQL_SCHEDULE_RETRY_CLAIMED` for the re-enqueue; both statements of the retry transaction carry the fence). An execution that another node has claimed again since the coordinator read it, or that the same node has re-enqueued and claimed at a new attempt, matches no row and yields `Optional.empty()`.

**`CronRepository.electTick()`** uses `ON CONFLICT (job_id, scheduled_at) WHERE job_type = 'CRON' AND state NOT IN ('DEAD_LETTER', 'CANCELLED') DO NOTHING RETURNING id` for SINGLE_INSTANCE leader election, then reserves the job in `job_cron_owners` in the same transaction (see [Single-instance ownership](#single-instance-ownership)).

**`serverHeartbeat()`** uses UPSERT to maintain one heartbeat row per server:
`INSERT INTO job_server_heartbeats ... ON CONFLICT (server_id) DO UPDATE SET last_heartbeat = clock_timestamp()`

### `JobExecutionMapper`

Package-private utility that maps `Row` objects to `JobExecution` domain objects. Handles all column extraction and null-safety for `job_executions`.

The `payload` column is returned as the JSON value it stores: a `JsonObject`, a `JsonArray`, a string, a number or a boolean. Callers that know the concrete type convert it themselves, for example `((JsonObject) execution.payload()).mapTo(MyType.class)` for an object payload.

### `NotifyingJobRepository`

Package-private decorator that wraps the raw `PgJobRepository` and fires registered `JobExecutionStateTransitionListener`s after each confirmed persisted transition.

For `recoverCronOwners`, notify once per changed execution after confirmed commit. An unconfirmed commit may leave no notification. The remaining `JobRepository` methods except `completeExecution`, `failAndScheduleRetry`, `abandonAndScheduleRetry`, `completeClaimedExecution`, and `abandonClaimedAndScheduleRetry` delegate verbatim to the inner repository. Those five delegate (the two claim-fenced ones to the inner repository's fenced implementation, carrying the claim owner and attempt), then — when the returned `Optional` is present — build a curated `JobExecutionStateTransitionEvent` from the persisted `JobExecution` snapshot (the `FAILED`/`ABANDONED` mark snapshot for the retry ops) and call `onStateTransition` on each listener in sequence. Listener exceptions are isolated: a `RuntimeException` thrown by one listener is caught, logged as a warning, and does not prevent subsequent listeners from running or cause the future to fail.

An operator cancellation through `JobOperations` does not pass through this decorator; it notifies the same listeners itself after its commit (see [Operator queries and commands](#operator-queries-and-commands)).

Instances are constructed exclusively by `JobPostgresqlModule`; no application code constructs or injects this class directly.

### `@RawJobRepository`

Dagger qualifier that marks the undecorated `PgJobRepository` binding inside `JobPostgresqlModule`. Its sole purpose is to break the self-referential cycle: the unqualified `JobRepository` binding is the `NotifyingJobRepository` decorator, which takes the `@RawJobRepository`-qualified inner repository as a constructor argument. Application code never injects `@RawJobRepository JobRepository` directly.

### `JobPostgresqlModule`

Dagger module that wires the repository decorator pattern. It includes `JobModule` to pull in `JobModule`'s `@Multibinds Set<JobExecutionStateTransitionListener>` declaration, so the listener set resolves (empty) even in standalone cron-only setups where no listeners are contributed. It also includes `JobMigrationsModule` (the `job` migration declaration) and `DbSchemasModule` (the optional `DbSchemas` binding).

The module provides four bindings:

1. `PgJobRepository` (singleton): built with the `job` mapping from `Optional<DbSchemas>`, or unqualified when no `DbSchemas` binding exists. A component that includes `DbModule` gets its placement from `db.schemas.job`.
2. `@RawJobRepository JobRepository` → the same `PgJobRepository` (singleton): the bare PostgreSQL implementation, exposed only for use by the decorator.
3. `JobRepository` (unqualified, singleton) → `NotifyingJobRepository`: the listener-firing decorator that all application code and framework components receive. It delegates to the one raw repository, so notifications and node identity stay as before.
4. `CronRepository` (singleton): a package-private implementation over the same `PgJobRepository`, so it shares that repository's pool, schema placement and node identity.

Automatically included by `DelayedJobModule`.

**Compatibility note.** `PgJobRepository` is now provided by an explicit `@Provides` method. A component that includes this module and also provides `PgJobRepository` itself sees a duplicate binding; remove its own provider.

```java
@Component(modules = {DbPostgresqlModule.class, DbFlywayModule.class, JobPostgresqlModule.class, ...})
public interface AppComponent { ... }
```

### `JobMigrationsModule`

Metadata-only Dagger module that contributes one `MigrationDefinition` (from `dev.vertique:vertique-db-core`) with `@IntoSet`: the instance name `job`, the location `classpath:db/migration/job`, and no dependencies. It needs no pool or other bindings, so a migration-only component can include it on its own; `JobPostgresqlModule` includes it, so an application that wires the repository contributes the declaration automatically. The name `job` is also the key of the `db.schemas.job` setting.

---

## Administration

The contracts, their failures and what a host must authorize are documented in
`dev.vertique:vertique-job-core`. This section covers wiring and what the PostgreSQL implementations
add. All of them use the `job` schema placement and need the job migrations through `V006`.

### Operator queries and commands

`JobOperationsPostgresqlModule` binds `JobExecutionQueryService` and `JobOperations` as singletons and
declares the `Set<JobRetryTarget>` multibinding, empty until the application contributes to it. It
includes `JobModule` and `JobMigrationsModule` but **not** `JobPostgresqlModule`: an application that
also runs workers includes both. It needs a `Pool`, a `PgDbExceptionMapper` and `Vertx` (for the stop
signal), and starts no worker, timer or pool.

```java
@Module
interface JobAdminModule {
    @Provides
    @IntoSet
    static JobRetryTarget mailRetries() {
        return new JobRetryTarget("job.delayed.mail", "mail");
    }
}

@Component(modules = {
    VertxModule.class, DbPostgresqlModule.class, DbFlywayModule.class,
    JobPostgresqlModule.class, JobOperationsPostgresqlModule.class, JobAdminModule.class, ...
})
public interface AppComponent { ... }
```

- **Cost.** A page is one statement (logs add a parent check in the same read-only snapshot). Indexes
  cover creation-ordered listings, within one scope or across all, and an execution's logs; other
  sorts and filter combinations can scan and sort.
- **Commands** are one `READ COMMITTED` transaction each, serialized with workers, coordinators and
  retention by a row lock on the execution. A cancel that wins makes a later handler reply a no-op.
- **Attribution.** Execution detail includes the initiation and committed operator actions. Lists
  omit these identifiers. Commands capture the actor and optional delegated subject from the bound
  `ContextHolder` before starting the transaction. Without a holder or an authenticated caller,
  only the action kind is recorded. Each principal contributes only its type and opaque ID.
  Keep access to these identifiers restricted. They expire with the execution row.
- **Replays.** A retry records the same operator on the source as `retriedBy` and on its successor
  as `initiatedBy`. The source keeps its original initiation. A cancellation records `cancelledBy`
  only on the winning state change. Repeated commands and duplicate admissions preserve the first
  writer. These fields are separate from the durable context and confer no handler authority.
- **Retry admission fails closed.** Beyond the opted-in target, the stored durable context must be
  absent or contain nothing but the `correlation`, `localization` and `scope` namespaces, with `scope`
  naming the row's own scope, in at most 262,144 bytes. A context with any other namespace, such as a
  captured caller identity, or a malformed one, is refused with `RETRY_UNAVAILABLE`. Input and context
  are copied inside the database.
- **Events.** A cancel that changed the row notifies the registered
  `JobExecutionStateTransitionListener`s after its commit. A retry emits no event for either row; the
  successor's later transitions are reported as usual.

### Cron repository

`JobPostgresqlModule` binds `CronRepository` over its `PgJobRepository`. `vertique-job-cron` uses it for
schedule persistence and tick election, and, with `CronAdministrationModule`, to administer selected
cron jobs; job selection and operation are documented in `dev.vertique:vertique-job-cron`. The scheduler
does not check that its two repositories belong together, so take both `JobRepository` and
`CronRepository` from this module, or pair your own over the same store, schema placement and node
identity. It needs the job migrations through `V006`, including for cron jobs that are not administered.

**Breaking change.** `CronControlPostgresqlModule` is removed without a deprecation cycle, and
`PgJobRepository` no longer has the cron schedule and election methods. Replace the module with
`JobPostgresqlModule` and inject `CronRepository` for those methods; the method mapping is in
`dev.vertique:vertique-job-core`. A component that provides its own `CronRepository` next to this module
sees a duplicate binding.

For managed jobs the repository locks the existing `job_schedules` row for pause, resume, tick election and manual admission.
Each operation has a 2 s deadline. A managed job is paused when its persisted `enabled` flag is false.
Both `findSchedule` methods return a `CronJobSchedule` containing the stored revision and resume time.
A missing revision means the row is unmanaged. Registration and provisioning ignore both input fields.
A definition refresh preserves a managed row's enabled flag, revision and resume time. Only a pause or
resume that changes the flag advances the revision. The result includes the full schedule from the locked
read or update, so callers need no follow-up read.

**Manual admission** needs no other module. One transaction locks the job's schedule row, refuses the run
while the job is paused, inserts the execution without a nominal tick, reserves the job and reads the
admission time from the database. A job that another execution owns answers `Busy` and nothing is stored.
The admission does not write the schedule row. Every admitted call is a separate execution: there is no
request deduplication or replay, and a failed call does not tell whether the run was committed. The
schedule lock is held only for the admission; exclusion of other runs comes from the owner row.

### Single-instance ownership

`job_cron_owners` holds at most one owner per job. Every `electTick`, `admitManagedTick` and `admitManual`
holds its existing heartbeat row with `FOR KEY SHARE`, inserts its execution and reserves the job in one `READ COMMITTED` transaction, on one connection. If the
job is owned, the execution is rolled back with it. A missing marker, a marker without a published timeout
or an expired marker refuses admission before the insert. Ticks report `NOT_READY` and manual requests report
`ManualOutcome.NotReady`. A transient connection failure or timeout before tick admission work starts also returns `NOT_READY`. After reserving the job, the store checks freshness again. Expiry during a lock wait rolls back the insert and reservation and reports the same refusal for the tick or manual call.

- **Reserved** rows have a `reserved_until` 60 seconds ahead on the database clock. An admission replaces
  one only after that time. A node that died or lost the commit confirmation before starting the run
  therefore blocks its job for at most 60 seconds.
- **Running** rows have `reserved_until = NULL`. Activation locks the row before it reads the clock, so a
  reservation that expired during a lock wait is refused. Normal release matches the execution token.
  A peer can also reclaim an expired worker. There is no foreign key to `job_executions`.
- **Bounds.** Call these operations on a Vert.x context. `admitManagedTick` and `admitManual` use
  the caller's timeout. `electTick`, `activate`, `release` and `revoke` have a two-second SQL budget
  that includes time spent acquiring the connection. A late acquisition cannot start the operation.
  Shorter `lock_timeout` and `statement_timeout` settings still apply. The pool wait, rollback or
  commit acknowledgement can outlast this budget. Configure a finite pool wait. The scheduler
  separately bounds its wait for election, activation and each release. Revocation is best effort.

Short cron transactions also set a transaction-local `idle_in_transaction_session_timeout` of at
most ten seconds. A shorter database setting wins. If a client disappears after a delete and before
commit, PostgreSQL can roll the transaction back and free the lock.

#### Releasing finished work on a healthy worker

When a worker tracks cron owners, the coordinator commits its heartbeat first. On the same connection
a short transaction releases only the supplied worker, job and execution matches. It requests
the necessary table lock without waiting and bounds statements at two seconds. An empty batch
only reads the worker’s tokens. The worker
supplies a token once release is safe and has been unconfirmed for two seconds. Cleanup uses
`FOR UPDATE SKIP LOCKED` and reports skipped tokens as still owned. A cleanup error leaves the marker
refreshed and ownership unknown. A later heartbeat tries again. A silent request still counts against
the coordinator’s limit of three unanswered writes. Investigate prolonged lock waits and connection
failures if cleanup stalls. Active handlers and ambiguous sends never qualify on elapsed time alone.

#### Recovering a stranded owner

Tick admission arms a timer at 90% of the supplied budget (1.8 s with the default 2 s). The timer
and the start of admission compete for the same permit. A timer win returns `NOT_READY`, and any
late connection rolls back without inserting. A full connection wait queue gives the same refusal.
Once admission starts, the transaction keeps its original deadline. A lost commit reply remains
uncertain. The timer does not cancel a queued pool request.

A coordinator with a full local timeout of uninterrupted heartbeats locks an expired peer’s marker
`FOR UPDATE`, rechecks expiry using the database clock and verifies that its uninterrupted heartbeat period also covers the locked peer’s timeout. It removes
all owners by node and marks processing cron rows abandoned in one transaction. Discovery, recovery
and idle cleanup use the timeout the worker published with its heartbeat. Only a legacy marker with
a null timeout uses the scanner’s setting. Terminal or purged
history cannot hide an owner. Peer cleanup rechecks expiry and idleness under lock. A worker that
refreshes first defeats a stale observation. A process pause can still cause false takeover and
concurrent effects. Use idempotent handlers or enforce fencing at the resource they modify.

Drain old handlers and upgrade **all** coordinators sharing the schema, including delayed-only nodes.
Resolve any pre-existing owners without a heartbeat row before rollout. The scanner cannot find them.
A coordinated worker also holds its marker while inserting a tracked `EVERY_INSTANCE` processing row. This serializes the insert with idle marker removal at shutdown. If the marker is missing after the first heartbeat attempt, the tracking save fails and the scheduler runs in memory without a history row. These jobs never reserve ownership.

A lost reply or hung handler on a healthy node can also leave a job blocked. For manual recovery,
never delete by age or job ID alone. Use the following procedure only with independent proof of exit.

1. Read the owner in the job schema. Investigate repeated missed intervals with the same execution
   ID. Correlate the scheduler startup log with process and deployment records. An alert is a reason
   to investigate, never permission to delete the row.

   ```sql
   SELECT job_id, execution_id, node_id FROM job_cron_owners WHERE job_id = :job AND reserved_until IS NULL;
   ```

2. Verify independently of the database that the process `node_id` names has terminated, for example from
   the orchestrator's record of that instance's exit. A stale heartbeat, an `ABANDONED` execution or an
   unreachable host is not evidence. If termination cannot be established, stop the process first.
3. Check what the run already did (`execution_id` in the execution row, its logs and the application's own
   records) before allowing the job to run again. Retention may have purged the execution row; the owner
   row remains valid.
4. Delete exactly the owner that was verified, matching all three values:

   ```sql
   DELETE FROM job_cron_owners
   WHERE job_id = :job AND execution_id = :execution AND node_id = :node AND reserved_until IS NULL
   RETURNING job_id, execution_id, node_id;
   ```

   No returned row means the owner changed since step 1. Do not widen the statement; start again.
5. Record who removed it, when, the three values and the evidence of termination in the deployment's
   audit trail. The framework writes no record of a manual deletion.

### Rolling out

1. **Drain before upgrading or rolling back.** Stop new admissions on every node. Confirm that all
   earlier handlers finished or their exact processes exited. Stopping a scheduler alone can leave
   work running. Earlier versions ignore ownership. Apply `V005` during the quiet window (see
   [Database Schema](#database-schema)), then start only schedulers with the same ownership protocol.
2. Add the query module and expose reads; contribute retry targets last, one handler at a time.
3. For cron administration, deploy `CronAdministrationModule` and the same job selection to **every**
   scheduler that runs a selected job before allowing any pause. A scheduler without them keeps firing a
   paused job.
4. To withdraw a surface, stop exposing its commands first. Committed cancellations and retry
   successors remain. Removing cron administration or a selection resumes a paused job; keep the
   rows and drain or stop the schedulers first.

---

## Database Schema

Flyway migration:
- `V1__create_job_tables.sql` — initial schema (`job_executions`, `job_logs`, `job_schedules`, `job_server_heartbeats`), including `metadata JSONB` on `job_executions` for durable context propagation and the `target` column on `job_schedules` for the explicit target-reference cron model

- `V002__index_job_executions_for_retention.sql` — the partial index `idx_job_executions_retention` that the execution retention job scans (see [Execution retention](#execution-retention)). The plain `CREATE INDEX` blocks every write to `job_executions` (enqueue, claim, completion) while it builds, so on a very large installation build it ahead of the upgrade with `CREATE INDEX CONCURRENTLY IF NOT EXISTS` and the same name and definition. The script sets `lock_timeout` to 30 s, which bounds only the wait for the lock, not the build, and it drops an index of that name that a cancelled concurrent build left invalid before it creates one. Every application that applies the migration gets the index, whether or not it includes `JobRetentionModule`

- `V003__add_job_execution_scope.sql` — adds `job_executions.scope_key VARCHAR(255) NOT NULL DEFAULT 'default'`, so every existing row reads `default`. The default is a constant, so PostgreSQL 11 and later add the column without rewriting the table. The script sets `lock_timeout` to 30 s, which bounds only the wait for the table lock. No index and no check constraint are added.
- `V004__add_job_execution_idempotency_key.sql` — adds the nullable `job_executions.idempotency_key VARCHAR(255)`, so every existing row reads `NULL`, and the partial unique index `idx_job_executions_idempotency_key` on `(handler, scope_key, idempotency_key)` that holds for every execution whose key is not `NULL` and whose state is not `SUCCEEDED`, `CANCELLED` or `DEAD_LETTER`. The column is added without a default, so no row is rewritten. The plain `CREATE UNIQUE INDEX` blocks every write to `job_executions` (enqueue, claim, completion) while it builds, so on a very large installation add the column and build the index ahead of the upgrade with `CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS` and the same name and definition. The script sets `lock_timeout` to 30 s, which bounds only the wait for the lock, not the build, and it drops an index of that name that a cancelled concurrent build left invalid before it creates one. The script can be rerun after a failure
- `V005__drop_job_schedules_max_attempts.sql` — prepares the schema for administration and drops an unused column. In one transaction it:
  - adds the nullable `job_executions.retry_of_execution_id` and `retry_execution_id` (no backfill, no foreign keys);
  - creates `idx_job_executions_scope_created`, `idx_job_executions_created` and `idx_job_logs_execution_id`;
  - adds nullable `revision` and `resumed_at` to `job_schedules`;
  - creates `job_cron_owners`;
  - drops `job_schedules.max_attempts`, which nothing reads: cron never retries, and an execution records its own limit in `job_executions.max_attempts`, which is unchanged.

  Every application that applies the migration gets all of it, whether or not it uses the administration modules.

  **Plan a quiet upgrade window.** Before changing the schema, V005 requests all four table locks with `NOWAIT`. It excludes reads and writes on `job_executions`, `job_server_heartbeats` and `job_schedules`, and writes on `job_logs`. Replacing an invalid log index also excludes log readers. Conflicting activity aborts the migration immediately with SQLSTATE `55P03` and can prevent application startup. Roll back, let conflicting transactions finish and retry the whole migration. This avoids a lock cycle with logging, cascading deletes or schedule admission.

  **Plan for the index builds.** The column changes rewrite no row. The script holds the locks until commit. Without prebuilt indexes, enqueue, claim, completion, logging and schedule access therefore stop for as long as the builds take. On a large installation build all three ahead of the upgrade, outside a transaction, one at a time, in the job schema:

  ```sql
  CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_executions_scope_created
      ON job_executions (scope_key, created_at DESC, id DESC);
  CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_executions_created
      ON job_executions (created_at DESC, id DESC);
  CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_logs_execution_id
      ON job_logs (execution_id, id DESC);
  ```

  The 30 s `lock_timeout` bounds incidental lock waits. It does not extend the initial `NOWAIT` checks or cap index build time. The script replaces invalid indexes left by a cancelled concurrent build and can be rerun after a failure. Drain all old schedulers and handlers first. Older versions reference the dropped column and ignore ownership.

- `V006__add_job_attribution.sql` adds three nullable JSONB columns without a backfill.
  Apply it before deploying new readers or writers. The table lock wait is limited to 30 seconds.
  Existing executions keep unknown attribution for actions predating the upgrade.

**The `V1` schema is frozen.** `vertique-job-postgresql` is Stable, so every later schema change ships
as a new `V2+` migration file; `V1` is not edited for a schema change. A database that applied an earlier `V1`
would fail Flyway checksum validation, which is why the fold-back practice ends here. The one exception is a
comment-only edit that changed the checksum (see [Upgrade notes](#upgrade-notes)).

### `job_executions`

| Column | Type | Description |
|--------|------|-------------|
| `id` | `UUID PK` | Unique execution identifier |
| `job_id` | `VARCHAR(255)` | Label for the job (stable across retries); not unique |
| `job_type` | `VARCHAR(20)` | `CRON`, `DELAYED`, or `BATCH` |
| `handler` | `VARCHAR(255)` | Event bus address of the handler |
| `queue` | `VARCHAR(255)` | Logical queue name (default: `'default'`) |
| `state` | `VARCHAR(20)` | `ENQUEUED`, `PROCESSING`, `SUCCEEDED`, `FAILED`, `DEAD_LETTER`, `CANCELLED`, `ABANDONED` |
| `payload` | `JSONB` | Typed job data; null if no payload |
| `progress` | `JSONB` | Latest progress snapshot (`total`, `succeeded`, `failed`, `status`) |
| `parameters` | `JSONB` | Static parameters provided at scheduling time |
| `attempt` | `INTEGER` | Zero-based attempt counter (default: 0) |
| `max_attempts` | `INTEGER` | Maximum allowed attempts (default: 5) |
| `priority` | `INTEGER` | Higher values claimed first (default: 0) |
| `scheduled_at` | `TIMESTAMPTZ` | When this execution is eligible for claiming, or a cron fire's nominal tick; `NULL` for a manually triggered cron run |
| `started_at` | `TIMESTAMPTZ` | When processing began |
| `completed_at` | `TIMESTAMPTZ` | When processing finished |
| `locked_by` | `VARCHAR(255)` | Node identity of the worker; null when not PROCESSING |
| `last_error` | `TEXT` | Human-readable error message on failure |
| `error_type` | `VARCHAR(500)` | Exception class name on failure |
| `scope_key` | `VARCHAR(255)` | Scope label chosen at enqueue (default: `'default'`); not read by claim, retry, retention or cron de-duplication |
| `idempotency_key` | `VARCHAR(255)` | Optional key chosen at enqueue (`NULL` when none); unique per handler and scope while the execution is unfinished (see the index below) |
| `retry_of_execution_id` | `UUID` | The execution an operator retry created this one from; `NULL` otherwise. Not a foreign key |
| `retry_execution_id` | `UUID` | The execution an operator retry created from this one; `NULL` otherwise. Not a foreign key |
| `initiated_by` | `JSONB` | Scheduled tick, manual trigger, delayed enqueue or operator retry that created the execution |
| `retried_by` | `JSONB` | Operator retry that created the linked successor |
| `cancelled_by` | `JSONB` | Operator cancellation that changed the execution to `CANCELLED` |
| `metadata` | `JSONB` | Durable context `DurableMetadata` document persisted as a `{"context": {namespace: {...}}}` carrier; written at enqueue time by `DelayedJobService`; read at dispatch time by `DelayedJobPoller` |
| `created_at` | `TIMESTAMPTZ` | Row creation time |
| `updated_at` | `TIMESTAMPTZ` | Last update time (also serves as heartbeat timestamp) |

**Indexes:**

| Index | Columns | Partial condition | Purpose |
|-------|---------|-------------------|---------|
| `idx_job_executions_claim` | `queue, priority DESC, scheduled_at ASC` | `WHERE state = 'ENQUEUED'` | Job claiming query (poller and cron) |
| `idx_job_executions_heartbeat` | `updated_at` | `WHERE state = 'PROCESSING'` | Serves `findStale(heartbeatTimeout)`, which no framework component calls. The coordinator recovers a dead node's executions through the heartbeat table (`job_server_heartbeats`), not this index |
| `idx_job_executions_state` | `state, created_at DESC` | — | Dashboard queries by state |
| `idx_job_executions_job_id` | `job_id, created_at DESC` | — | Dashboard queries by job |
| `idx_job_executions_scope_created` | `scope_key, created_at DESC, id DESC` | — | Operator listings of one scope by creation time |
| `idx_job_executions_created` | `created_at DESC, id DESC` | — | Operator listings across scopes by creation time |
| `idx_job_executions_idempotency_key` | `handler, scope_key, idempotency_key` (UNIQUE) | `WHERE idempotency_key IS NOT NULL AND state NOT IN ('SUCCEEDED', 'CANCELLED', 'DEAD_LETTER')` | Delayed-job idempotency key: at most one unfinished execution per handler, scope and key; `FAILED` and `ABANDONED` stay unfinished because a retry can still re-enqueue them |
| `idx_job_executions_cron_dedup` | `job_id, scheduled_at` (UNIQUE) | `WHERE job_type = 'CRON' AND state NOT IN ('DEAD_LETTER', 'CANCELLED')` | SINGLE_INSTANCE leader election — only one node wins the INSERT race |
| `idx_job_executions_retention` | `COALESCE(completed_at, updated_at)` | `WHERE state IN ('SUCCEEDED', 'CANCELLED', 'DEAD_LETTER', 'FAILED', 'ABANDONED')` | Execution retention scan: finished executions in age order (see [Execution retention](#execution-retention)) |

A keyed `save` (`JobExecution.idempotencyKey()` not `null`, plain or transactional) runs `INSERT ... ON CONFLICT (handler, scope_key, idempotency_key) WHERE <index predicate> DO NOTHING RETURNING id`. When the insert stores nothing, a second statement reads the unfinished holder and its id is returned; if the holder finished in between, the insert is repeated, at most three times in all, after which the future fails with `IllegalStateException`. The conflict path never updates the holder (`updated_at` is unchanged) and never raises a unique violation, so it cannot abort the caller's transaction. A cron execution never carries a key. Two limits follow from the design: a keyed `save` inside a `REPEATABLE READ` or `SERIALIZABLE` transaction whose snapshot predates the holder's commit cannot see the holder and fails with that `IllegalStateException`; and `updateState`, which does not check the transition model, can move a finished execution back to an unfinished state, which raises a unique violation if another execution has taken its key since.

### `job_logs`

Per-execution log entries written by `JobLogger`. The scheduling module (`vertique-job-cron`,
`vertique-job-delayed`) drains the in-memory buffer through a per-execution `JobLogFlusher`, which
persists batches via `JobRepository.saveLogs()`: on the periodic progress-flush tick, on every path
that ends the execution, and once more as a bounded cutoff drain at shutdown — see each scheduling
module's reference for the exact flush sites. The ending sites and the shutdown snapshot use the
flusher's bounded `drain()` rather than a single `flush()`, so a `saveLogs` call left outstanding by
the tick cannot swallow the entries appended behind it.

| Column | Type | Description |
|--------|------|-------------|
| `id` | `BIGSERIAL PK` | Auto-increment row ID |
| `execution_id` | `UUID FK → job_executions.id` | Owning execution (CASCADE DELETE) |
| `level` | `VARCHAR(5)` | `INFO`, `WARN`, `ERROR` |
| `message` | `TEXT` | Log message |
| `logged_at` | `TIMESTAMPTZ` | When the entry was logged |

Indexes: `idx_job_logs_execution` on `(execution_id, logged_at)` and `idx_job_logs_execution_id` on
`(execution_id, id DESC)`, which serves newest-first log pages.

### `job_schedules`

Registration updates cron definitions. Managed rows also carry operator state, preserved across deploys.

| Column | Type | Description |
|--------|------|-------------|
| `job_id` | `VARCHAR(255) PK` | Unique job identifier |
| `cron_expression` | `VARCHAR(100)` | 6-field cron expression string |
| `handler` | `VARCHAR(255)` | Event bus address of the handler; nullable — a `ServiceTarget` schedule leaves it null and uses `target` |
| `target` | `VARCHAR(512)` | Resolved cron target reference the scheduler reads and writes |
| `execution_mode` | `VARCHAR(20)` | `EVERY_INSTANCE` or `SINGLE_INSTANCE` |
| `timezone` | `VARCHAR(50)` | IANA zone ID |
| `enabled` | `BOOLEAN` | False when a managed job is paused. Otherwise the saved definition flag for unmanaged jobs. |
| `revision` | `BIGINT` | Null for unmanaged rows. Advances on a pause or a resume. Runs do not change it. |
| `resumed_at` | `TIMESTAMPTZ` | Last resume boundary. Skip nominal ticks at or before it. |
| `overlap_policy` | `VARCHAR(20)` | `SKIP` or `QUEUE_ONE` |
| `tracked` | `BOOLEAN` | Whether executions are persisted |
| `last_fired_at` | `TIMESTAMPTZ` | Last fire instant (for misfire detection) |
| `next_fire_at` | `TIMESTAMPTZ` | Next computed fire instant. A late completion of an older fire keeps the later of the stored and supplied next instants. |
| `created_at` | `TIMESTAMPTZ` | Row creation time |
| `updated_at` | `TIMESTAMPTZ` | Last update time |

### `job_cron_owners`

The owner of each single-instance cron job that has one. No foreign keys. See
[Single-instance ownership](#single-instance-ownership).

| Column | Type | Description |
|--------|------|-------------|
| `job_id` | `VARCHAR(255) PK` | The owned job |
| `execution_id` | `UUID` | The owning execution and the owner's token; its row may already be purged |
| `node_id` | `VARCHAR(255)` | The worker, from the execution's `lockedBy` at admission |
| `reserved_until` | `TIMESTAMPTZ` | End of the reservation on the database clock; `NULL` once the run is activated |

### `job_server_heartbeats`

One row per live application instance. Used by `JobCoordinator` for dead-node detection.

| Column | Type | Description |
|--------|------|-------------|
| `server_id` | `VARCHAR(255) PK` | Unique node identifier (`hostname-<suffix>`) |
| `last_heartbeat` | `TIMESTAMPTZ` | Last heartbeat update on the database clock |
| `heartbeat_timeout_ms` | `BIGINT` | Positive expiry interval published by this worker. V005 adds this nullable column for existing rows. |
| `started_at` | `TIMESTAMPTZ` | When this node registered |

---

## Flyway Configuration

The job migration is declared once and can be run two ways: one single-history Flyway run (the default), or [named instances](#named-instances) selected with `flyway.named`.

### Named instances

Give the job tables their own schema and history table:

```json
{
  "db": {
    "schemas": { "job": "jobs" }
  },
  "flyway": {
    "mode": "MIGRATE",
    "named": true,
    "instances": { "job": {} }
  }
}
```

`"named": true` turns on named mode; `instances` only carries per-instance overrides and may be omitted
(`"named": true` alone runs every wired declaration with the root settings). `instances` without
`"named": true` is a configuration error.

- **One setting places everything.** `db.schemas.job` is the job instance's default schema and history
  schema, and `PgJobRepository` qualifies every job table with it, so the migrations and every job
  statement use one schema. The history table is `flyway_schema_history_job` in that schema.
- **Without a `db.schemas.job` entry** the migration uses the first entry of the instance's Flyway
  `schemas` list, or the connection's default schema, and the repository stays unqualified. Configure
  the migration and runtime connections to the same default schema.
- **Include `DbModule` in the migration component** (or bind `DbSchemas` yourself). A named migration
  component without either ignores `db.schemas`, and the tables can land in a different schema than a
  runtime component with `DbModule` queries.
- **The application's own migrations** are a separate instance with a disjoint location such as
  `classpath:db/migration/app`. A broad `classpath:db/migration` location overlaps
  `classpath:db/migration/job` and is rejected.
- **A dedicated DDL user** is set with `flyway.user` and `flyway.password` (both, or neither), or per
  instance with `flyway.instances.job.user` and `flyway.instances.job.password`. Without them the
  migration uses the `db` pool credentials.

`dev.vertique:vertique-db-flyway` documents the full instance configuration, the agreement rules between
`db.schemas` and Flyway schema lists, and the failure model.

### Single Flyway configuration

Without `flyway.named`, the default `classpath:db/migration` location already includes the
bundled `db/migration/job` scripts, so no extra location is needed. Every bundled adapter ships its own `V1` script, so one history can hold only one of them (a second would fail with a duplicate version); to run several adapters, set `"named": true`. Wired migration declarations are ignored in a single run, so adding another adapter module never switches the mode. The single-history example:

```json
{
  "flyway": {
    "mode": "MIGRATE",
    "user": "ddl_user",
    "password": "ddl_secret"
  }
}
```

If you override `locations`, list the job directory next to an application directory that does not
contain it, for example `["classpath:db/migration/job", "classpath:db/app"]`. Do not list both
`classpath:db/migration` and `classpath:db/migration/job`: the first already covers the second.

In this mode the migration lands where the single-run configuration says. If `db.schemas.job` is also
set, the repository queries that schema, so make the `flyway.schemas` list (first entry) or the
connection default match it, or the repository will look in a schema the migration never filled.

---

## Upgrade notes

- **`V005` changed before its first release.** Recreate disposable development databases migrated with
  earlier snapshots. Flyway repair alone cannot migrate data. For durable installations of a prior
  snapshot, stop schedulers and plan a conversion preserving pause, revision and resume time before
  upgrading. Never reset managed revisions. Released databases upgrade normally.

- **The `V1` script comments changed, so its checksum changed.** `V1__create_job_tables.sql` creates the same objects as before; only comments were reworded. Flyway checksums the file text, so a database that applied the earlier `V1` fails validation with a checksum mismatch: `MIGRATE` mode stops at startup while `validateOnMigrate` is `true` (the default), and `VALIDATE` mode reports the mismatch. The framework has no repair setting of its own. Run Flyway's `repair` once, before the first node of this version starts, against every history that holds the script, with the same `locations`, schemas and history table the application uses: `flyway_schema_history_job` in the schema of the `job` instance in the named layout, or `flyway_schema_history` in the single layout. `repair` realigns the recorded checksum with the shipped file and applies no migration. A new database is unaffected.

---

## Dagger Wiring

`JobPostgresqlModule` must be included alongside `DbPostgresqlModule`. It automatically includes `JobModule` (for the listener multibinding) and is automatically included by `DelayedJobModule`. For cron-only setups with DB persistence, include it explicitly:

```java
@Component(modules = {
    VertxModule.class,
    DbPostgresqlModule.class,
    DbFlywayModule.class,
    JobPostgresqlModule.class,
    JobCoordinatorModule.class,
    CronPersistenceModule.class,
    AppModule.class
})
public interface AppComponent { ... }
```

### Execution retention

`job_executions` and `job_logs` grow with every execution. `JobRetentionModule` (package
`dev.vertique.job.postgresql.maintenance`) adds a cluster-singleton `@CronJob(SINGLE_INSTANCE, SKIP)` named
`job-execution-retention` that deletes finished executions, and their logs, once they are older than a retention
age. It is **opt-in**: include it next to `JobPostgresqlModule` and `CronPersistenceModule`.

```java
@Component(modules = {
    DbPostgresqlModule.class, DbFlywayModule.class, JobPostgresqlModule.class,
    CronPersistenceModule.class, JobRetentionModule.class, AppModule.class
})
public interface AppComponent { ... }
```

An application that includes `JobRetentionModule` without the persistence-backed cron fails at Dagger code
generation (`JobRetentionComposeValidator`) instead of starting with the job silently unscheduled. An application
that does not include the module keeps every execution until it deletes them itself, and is not required to
install cron.

| Field (`job.retention`) | Default | Description |
|---|---|---|
| `retentionSeconds` | `604800` (7 days) | How long a finished execution is kept, counted from when it finished. At least `3600`; a smaller value fails configuration |
| `batchSize` | `1000` | Most executions deleted in one batch; each batch is its own short transaction |

The cadence is `0 */15 * * * *`; override it with `cron.jobs.job-execution-retention.cron`.

**What is deleted.** Only executions that cannot run again: `SUCCEEDED`, `CANCELLED` and `DEAD_LETTER`, and the
`FAILED` and `ABANDONED` executions of cron jobs, which are never re-enqueued (the cron scheduler fires the next
tick as a new execution). They are aged by `completed_at` (`updated_at` when a state change did not set it).
`ENQUEUED` and `PROCESSING` executions, and `FAILED` and `ABANDONED` delayed jobs, are never deleted, however old,
because the delayed ones can still be re-enqueued. A `DEAD_LETTER`
execution is deleted at the same age as the others, so raise `retentionSeconds` if you inspect parked jobs for
longer. The `job_logs` rows go with their execution.

**Cron executions.** A `SINGLE_INSTANCE` cron fire is deduplicated by an execution row for its fire time, and a
restart recovers missed fires only after the schedule's `last_fired_at`. A cron execution is therefore also kept
while its fire time is after the schedule's `last_fired_at`, so deleting a row never lets a fire time that a
recovery can still reach run twice. A cron execution whose schedule never recorded a fire is kept. To make that
bound hold, `last_fired_at` only moves forward: a fire that completes late does not set it back. A manually triggered
run has no fire time, is not held back by this rule, and ages out like any other finished cron execution.

The scheduled purge checks cancellation before each batch and reports the number of deleted executions.
A cancellation lets the current batch finish. The next run continues from the oldest remaining eligible
rows. Each purge transaction limits its statement to 60 seconds and its idle time to 10 seconds,
keeping shorter server limits. A statement timeout rolls back that batch. If this keeps happening, lower
`job.retention.batchSize` so the oldest executions and their logs can be deleted within the limit.
The limits do not bound pool waits.

For tracked cron jobs, a progress heartbeat updates only a PROCESSING row. An older periodic write
therefore cannot replace the progress recorded on completion or timeout. The adapter strips NUL
characters from progress status messages before storing them because PostgreSQL rejects them in JSONB.

**Batching.** One run deletes batch after batch until a batch comes back short, up to 100 batches (100 000
executions at the default batch size). A batch limits executions, not logs: the logs of each deleted execution go
with it, so a job that writes very many log lines makes a batch larger than its size suggests. The next run
continues. A failed batch fails the run, which the cron tracking record shows. A run that outlasts the 15-minute cadence holds ownership across nodes.
The next tick skips while that run owns the job.

**What reads old executions.** Misfire recovery reads `job_schedules`, not executions, and an audit listener sees
each state transition when it happens, so neither is affected. Anything that shows history from `job_executions`,
such as a dashboard on `idx_job_executions_state`, sees only the last `retentionSeconds`.

---

## Dependencies

- **job-core** — `JobRepository` and `CronRepository` SPIs, `JobExecution`, `JobExecutionStateTransitionListener`, `JobState`, `JobType`, `ProgressSnapshot`, `LogEntry`, `CronJobSchedule`
- **db-core** — `DbSchemas`, `DbSchemasModule`, `MigrationDefinition`, and the `PageCursor` / `PagedResult` keyset paging behind the query service (through db-postgresql)
- **db-postgresql** — `PgSqlRepository`, `PgDbExceptionMapper`, `PgTableNames`, `Pool`
- **job-cron**, **services** — the `@CronJob` and `@ServiceContract` annotations of the execution retention job; they bring no behavior unless `JobRetentionModule` is included
- **db-flyway** — `FlywayMigrationRunner` applies the bundled migration; test-scope here, so the application supplies it
