<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Workflow PostgreSQL Module

> **Status:** Stable
> **Package:** `dev.vertique.workflow.postgresql`
> **Artifact:** `vertique-workflow-postgresql`
> **Depends on:** workflow-engine, workflow-core, context, logging, db-postgresql (which brings `dev.vertique:vertique-db-core` for
> `DbSchemas` and `MigrationDefinition`), vertx-pg-client (which brings the Vert.x SQL client types), jackson-databind.
> `dev.vertique:vertique-db-flyway` is a declared dependency, but no type of this module references Flyway: the
> application supplies the migration runner.

`vertique-workflow-postgresql` is the **PostgreSQL adapter** for the Vertique Workflow engine. It provides PostgreSQL implementations of the engine's internal repository and transaction-runner SPIs, owns the schema and Flyway migrations, and supplies Pg-specific query and retention services. `WorkflowMigrationsModule` declares those migrations as the `workflow` migration instance for named Flyway instances, and the optional `db.schemas.workflow` setting places every workflow table in one schema for the migrations and for all twelve stores.

For the dialect-neutral orchestration logic — `WorkflowEngine`, the nine SPI interfaces (`WorkflowInstanceRepository`, `WorkflowHistoryRepository`, `WorkflowDedupRepository`, `WorkflowSignalWaitRepository`, `TaskReservations`, `BranchTokenRepository`, `JoinStateRepository`, `WorkflowCommandRepository`, `WorkflowTransactionRunner`), `RecorderRouter`, `WorkflowReminderComposeValidator`, and the Dagger module that binds `WorkflowOperations` — see `dev.vertique:vertique-workflow-engine`.

Install this module when workflows must survive process restarts, run across more than one node, or coordinate with the transactional outbox module. `WorkflowPostgresqlModule` includes `WorkflowEngineModule` transitively, so consumer wiring is unchanged — no `@Component` edits are required.

---

## What It Provides

| Binding | Purpose |
|---|---|
| Pg repo impls | `PgWorkflowInstanceRepository`, `PgWorkflowHistoryRepository`, `PgWorkflowDedupRepository`, `PgWorkflowSignalWaitRepository`, `PgBranchTokenRepository`, `PgJoinStateRepository` — implement the engine SPIs; each is one scoped instance built with the optional `DbSchemas` placement |
| `TaskStore<SqlClient>` | Human task persistence (`PgTaskStore`), one scoped instance built with the placement |
| `TaskReservations<SqlClient>` | The `OPEN` to `COMPLETING` reservation of a recorded completion and its reopening (`PgTaskReservations`), one scoped instance built with the placement; two conditional updates, each a compare-and-set on the task's status and owner |
| `TimerStore<SqlClient>` | Workflow timer persistence (`PgTimerStore`), one scoped instance built with the placement |
| `WorkflowDefinitionRegistryStore` | Durable definition metadata, TEXT sources, and fenced publication (`PgWorkflowDefinitionRegistryStore`), one scoped instance built with the placement |
| `WorkflowCommandRepository<SqlClient>` | The recorded command log (`PgWorkflowCommandRepository`), one scoped instance built with the placement and the engine's propagator (the Dagger module injects `DurableContextPropagator` and, as a lazy `Provider`, the engine's `WorkflowHistoryEventPublisher`): the execution probe's bounded lists, the executor's one-row availability-delay read, the execution lock and queue sequence, the `START` insert of a recorded start, the `COMPLETION` insert of a recorded task completion, and the executor's peek, defer, claim, fence, completion and release; eligibility is rendered once in `CommandEligibilitySql` |
| `WorkflowTransactionRunner<SqlClient>` | Pg implementation of the engine's transaction seam, including the deadline overload the executor's segments run through (`TransactionBuilder.deadline`; `TransactionDeadlineExceededException` passes the workflow exception mapping unchanged) |
| Query services | `PgWorkflowInstanceQueryService` — read model for workflow instances and branch state; `PgBranchTokenQueryService` — read model for the branch tokens and join states of an instance: `findByWorkflow(instanceId, BranchTokenFilter)` returns the branch tokens that match every filter given (`status`, `waitType`, `forkStepId`, `branchId`; `null` leaves a dimension open). A branch id is unique only within its fork, so pair `branchId` with `forkStepId` to select one branch of an instance with several forks |
| Retention service | `PgWorkflowRetentionService` — archive + purge sweep that tries each candidate's execution lock without waiting, before it touches the instance's row, and skips an instance whose lock is held or that has an active command (a purge also needs an ended or `FAILED` instance, and an instance a retry returns to work loses its archive stamp); the application drives the batch loop and cadence, there is no built-in scheduler. It archives and purges through the scoped `PgWorkflowRetentionRepository`, so it follows the same placement |
| Migration declaration | `WorkflowMigrationsModule` — contributes the `workflow` `MigrationDefinition` (`classpath:db/migration/workflow`) with `@IntoSet`; see [Flyway Configuration](#flyway-configuration) |
| Flyway schema | Shipped `V1__create_workflow_tables.sql` plus the additive `V002__definitions_scopes_recorded_execution_signal_correlation.sql`, which holds the definition registry and scope keys, the recorded-execution schema and the signal correlation schema |

The module `includes WorkflowEngineModule`, which provides the `WorkflowOperations` binding and recorder-router wiring. It also includes `LoggingContextModule`, `WorkflowMigrationsModule` and `DbSchemasModule` (the optional `DbSchemas` binding). It does not deliver downstream service calls by itself; that is a separate module. Branch failures need no recovery service: a failed segment rolls back and its command is retried.

> **Two similarly named modules.** `WorkflowMigrationsModule` (plural, in `dev.vertique.workflow.postgresql.engine`) declares the *database schema* migrations of this module for Flyway. `WorkflowMigrationModule` (singular, in `dev.vertique:vertique-workflow-core`) is the optional wiring for *in-flight workflow definition migration*, which moves running instances from one definition version to another. They are unrelated; install the second only when you use in-flight migration (see [Required App Wiring](#required-app-wiring)).

---

## Key Classes

### The twelve stores and their constructors

Twelve PostgreSQL classes are the stores: `PgWorkflowInstanceRepository`, `PgWorkflowHistoryRepository`, `PgWorkflowDedupRepository`, `PgWorkflowSignalWaitRepository`, `PgBranchTokenRepository`, `PgJoinStateRepository`, `PgTaskStore`, `PgTaskReservations`, `PgTimerStore`, `PgWorkflowDefinitionRegistryStore`, `PgWorkflowRetentionRepository` and `PgWorkflowCommandRepository`. Each of the first eleven has two public constructors:

```java
// the other eight stores, except the command repository: (Pool pool, PgDbExceptionMapper mapper)
@Inject
public PgWorkflowInstanceRepository(Pool pool, PgDbExceptionMapper mapper)

public PgWorkflowInstanceRepository(Pool pool, PgDbExceptionMapper mapper, DbSchemas schemas)

// PgTimerStore takes no Pool
@Inject
public PgTimerStore(PgDbExceptionMapper exceptionMapper)

public PgTimerStore(PgDbExceptionMapper exceptionMapper, DbSchemas schemas)

// PgWorkflowDefinitionRegistryStore also takes the optional shared document policy
@Inject
public PgWorkflowDefinitionRegistryStore(
        Pool pool, PgDbExceptionMapper mapper, Optional<WorkflowDefinitionsConfig> config)

public PgWorkflowDefinitionRegistryStore(
        Pool pool, PgDbExceptionMapper mapper, Optional<WorkflowDefinitionsConfig> config, DbSchemas schemas)
```

`PgWorkflowCommandRepository` has the same two forms, `(Pool, PgDbExceptionMapper)` and `(Pool, PgDbExceptionMapper, DbSchemas)`, and further overloads that also take the recording configuration, the durable-context propagator and a supplier of the history event publisher; it has no `@Inject` constructor.

- **Unmapped means unchanged.** The constructors without `DbSchemas` leave every table unqualified, so the workflow tables resolve through the connection's default schema. With no `workflow` entry in the `DbSchemas` passed to the other constructor, the SQL is the same as theirs.
- **Mapped means every reference is qualified.** The `DbSchemas` constructors qualify every workflow table reference, in every statement, with the schema that `schemas` maps to `workflow`. This covers lifecycle, history, dedup, branch and join, task, timer, definition registry, query and retention statements, including the joins and subqueries between workflow tables (the task insert's scope subselect on `workflow_instances` and the narrowed instances projection that `PgTaskStore.findByFilter` joins for a subject filter among them) and the pin-admission and retirement-guard statements that read `workflow_definitions` and `workflow_instances`. Statements are built once at construction.
- **Invalid mappings fail at construction.** A schema that is not a single valid PostgreSQL identifier (or is reserved by PostgreSQL) throws `IllegalArgumentException` when the store is created, before any query runs (see `PgTableNames` in `dev.vertique:vertique-db-postgresql`).
- **Column qualifiers are never schema-qualified.** Qualifiers inside the SQL, such as `workflow_dedup.workflow_id` in the dedup upsert, name the table within the statement. SQL in this document is shown with unqualified table names.
- **Transactions are unchanged.** Placement changes only where tables are named. Every method that takes a `SqlClient` still runs on the client the caller passes, so workflow rows commit or roll back with the application's and the outbox's own writes.

---

## Runtime Model

Each workflow operation opens a Postgres transaction via the `WorkflowTransactionRunner`. The portable orchestration (owned by `vertique-workflow-engine`) drives the transition:

1. Resolve the pinned workflow definition version.
2. Lock or read the relevant workflow row.
3. Apply the next plan step.
4. Append workflow history.
5. Persist state changes (via the Pg repo impls).
6. Record side-effect intents through installed recorders.
7. Commit.

The engine stores serialized workflow state as JSON. The Java state type comes from the registered workflow plan.

In-flight instances are pinned to the definition version and plan hash recorded at start. They do not silently move to a newer definition. The pin includes the definition scope, and every drive of the instance resolves the plan of the pinned definition scope, id and version. A node whose registry holds no plan for the pin does not run the instance's commands: its executor defers them for a node that has the code, and the instance is not failed.

The `WorkflowTransactionRunner` in this module delegates to `vertique-db-core`'s `TransactionBuilder`. Write paths run at the connection's default isolation (0 `SET TRANSACTION` statements); the `query()` read path uses `REPEATABLE READ` (1 statement, no `READ ONLY`).

Failures raised inside the transaction pass through a two-stage exception mapper. A DB-boundary stage owned by this module translates raw SQL/driver exceptions into `DataAccessException` subtypes, reusing the PostgreSQL SQL-state rules from `db-postgresql`; already-thrown workflow exceptions and other non-DB throwables pass through unchanged. A workflow-boundary stage owned by `vertique-workflow-engine` then translates those `DataAccessException` subtypes into the workflow exception hierarchy (for example `WorkflowConflictException` for a 409, `WorkflowPersistenceException` for a 500). See `dev.vertique:vertique-workflow-engine` for the full translation table.

---

## Schema Overview

The module owns workflow persistence tables, including:

| Table | Purpose |
|---|---|
| `workflow_instances` | Current snapshot of each workflow instance; includes `metadata JSONB` for the durable context captured once at start |
| `workflow_history` | Append-only engine history |
| `workflow_dedup` | Idempotency and signal deduplication, keyed by `(kind, scope_key, dedup_namespace, key)`; a delivery by key writes a `correlated` row with scope key `default`, a 64-hex SHA-256 `dedup_namespace` and `key`, and the matched instance as `workflow_id`, unique across instances and removed with the instance |
| `workflow_timers` | Durable timer state; includes `metadata JSONB` for durable context. This row is the authoritative source of timer status. A timer recorded by a segment links to its `TIMER` command by `command_id` and names no delayed job. The `delayed_job_execution_id` column stays, nullable and unwritten. |
| `workflow_tasks` | Human task rows |
| `workflow_branch_tokens` | Active branch execution state; includes `metadata JSONB` for durable context |
| `workflow_join_states` | Fan-in state for fork/join workflows |
| `workflow_definitions` | Durable definition metadata and DOCUMENT source text, added by `V002__definitions_scopes_recorded_execution_signal_correlation.sql` (see [Definition Registry And Source Storage](#definition-registry-and-source-storage)) |
| `workflow_definition_activations` | The current version of a definition id per scope, added by the same script (see [Definition Registry And Source Storage](#definition-registry-and-source-storage)) |
| `workflow_commands` | The recorded command log per instance, added by `V002__definitions_scopes_recorded_execution_signal_correlation.sql` (see [Recorded-execution schema](#recorded-execution-schema)) |
| `workflow_command_queues` | One row per instance holding the next command sequence and the open-signal counter, added by the same script |
| `workflow_signal_waits` | One open wait record per wait entry, a keyed signal wait or a service reply wait, added by the same script (see [Signal correlation schema](#signal-correlation-schema)) |

The migration files live with the module under `db/migration/workflow`. The shipped `V1__create_workflow_tables.sql` contains the instance/runtime tables, including branch tokens and durable metadata. The additive `V002__definitions_scopes_recorded_execution_signal_correlation.sql` creates the definition registry and converts the released tables to scope keys:

- `workflow_definitions` is keyed by `(scope_key, definition_id, definition_version)`; it carries the logical `contract_name` and `state_type_name`, the `document_digest` column and `kind VARCHAR(16)`, `plan_hash VARCHAR(128)` and `name_binding JSONB NOT NULL DEFAULT '{}'`; a `CODE` row must be in the `default` scope.
- `workflow_definition_activations` is keyed by `(scope_key, definition_id)`, one record per scope and id, with `target_scope_key`, `definition_version` and `activated_at`. A check requires the target scope to be the scope itself or `default`, and `default` to name only itself; a foreign key from `(target_scope_key, definition_id, definition_version)` to `workflow_definitions` is `ON DELETE RESTRICT`, so a definition row that a record names cannot be deleted. No row means the scope follows the default scope.
- `workflow_definitions` also holds who made the last status change next to `status_changed_at`, in `status_changed_by`; `workflow_definition_activations` holds who wrote the record next to `activated_at`, in `activated_by`. Each is one nullable JSONB column holding the actor as `{"kind","value"}` (kind `USER`, `SERVICE`, `SYSTEM` or `ANONYMOUS`), the same shape as the task actor columns. It is null for a row whose change was recorded without an actor (a call with no identity, a store that does not keep one, or a row from before the column existed); the next change overwrites it; no table keeps a history of changes. `status_changed_by` is written by every statement that sets `status_changed_at` (insert, claim, completion, release, transition, retire, and the reset of a stale publication, which the system makes with the reason `stale publication reset`).
- `workflow_instances` gains `scope_key` (the start scope) and `definition_scope_key` (the scope of the pinned definition version), and `workflow_tasks` gains `scope_key`, each `VARCHAR(255) NOT NULL DEFAULT 'default'`. Existing rows read `default`; the script rewrites no row.
- The business-key index `idx_workflow_instances_business_key` becomes unique per `(scope_key, definition_id, business_key)` where the business key is not null, and `idx_workflow_instances_scope_updated_at` and `idx_workflow_tasks_scope_updated_at` serve scope-filtered keyset queries on `(scope_key, updated_at DESC, <id>)`.
- `workflow_dedup.scope` is renamed `dedup_namespace` (for start rows it still holds the definition id), a `scope_key` column is added, and the primary key becomes `(kind, scope_key, dedup_namespace, key)`. Stored fingerprints and namespaces are kept as they were.

### Recorded-execution schema

`V002__definitions_scopes_recorded_execution_signal_correlation.sql` also adds the schema for recorded execution. `start` writes the command log (a `PENDING` instance, its queue row and a `START` command), `signal` writes a `SIGNAL` command, a task completion writes a `COMPLETION` command and reserves its task, `retry` writes a `RETRY` command, `migrate` writes a `MIGRATION` command, and the executor claims, parks, settles and completes commands; cancellation and task reassignment do not write it yet (see [Executor commands](#executor-commands) and [Execution probe](#execution-probe)).

- `workflow_commands` has a generated identity `id`, `workflow_id` (a foreign key to `workflow_instances(id)` with `ON DELETE CASCADE`), `seq`, `kind`, `state`, the timer, task and target columns, the claim and lease columns, the `actor` column, the durable context columns, `attempts`, `transient_count`, `deferral_count`, `available_at`, `settled_at` and `last_error TEXT`. `(workflow_id, seq)` is unique. `state` admits `PENDING`, `DEFERRED`, `CLAIMED`, `PARKED`, `DEAD`, `COMPLETE`, `REJECTED`, `STALE`, `FAILED`, `SUPERSEDED` and `CANCELLED`; `kind` admits `START`, `SIGNAL`, `COMPLETION`, `RETRY`, `MIGRATION` and `TIMER`; `timer_kind` is set exactly when `kind` is `TIMER`. Three partial indexes serve the active states (`PENDING`, `DEFERRED`, `CLAIMED`) by `(workflow_id, seq)` and by `available_at`, and the `PARKED` and `DEAD` states by `workflow_id`.
- `workflow_command_queues` is keyed by `workflow_id` (foreign key with `ON DELETE CASCADE`) and holds `next_seq BIGINT NOT NULL` and `open_signals INT NOT NULL DEFAULT 0`. Deleting an instance deletes its commands and queue row. `open_signals` counts the instance's `SIGNAL` commands that are `PENDING`, `DEFERRED`, `CLAIMED` or `PARKED`: recording runs `UPDATE ... SET open_signals = open_signals + 1 WHERE workflow_id = $1 AND open_signals < $cap` (after `INSERT ... ON CONFLICT DO NOTHING` creates the row of an instance from before the command log), and every repository write that settles a `SIGNAL` into `COMPLETE`, `REJECTED`, `STALE`, `FAILED` or `DEAD` lowers it in the same statement. Moves between open states, including parking and the guarded `PARKED` to `PENDING` re-queue, leave it unchanged. The `SIGNAL` command's `target_json` holds `{"name": ..., "forkStepId": ..., "branchId": ...}` (the last two only for a branch-addressed signal) and `explicit_carrier_json` the sanitized explicit carrier.
- An `AFTER INSERT OR UPDATE OF state, available_at` trigger on `workflow_commands` calls `pg_notify` on the channel `vertique_workflow_commands` when the new state is `PENDING` or `DEFERRED`. The payload is `available_at` in epoch milliseconds and names no instance; PostgreSQL delivers it at commit.
- `workflow_instances` gains `output_json JSONB NULL` and `output_type_name VARCHAR(255) NULL`, the declared output of a completed instance (see `dev.vertique:vertique-workflow-core`, Declared Output). `PgWorkflowInstanceRepository` writes both with every insert and every optimistic update, carrying the stored value through updates that do not complete the instance, so only the update that sets `COMPLETED` writes them first; every instance read returns them, and rows from before the columns existed read `null`. The columns join this script, which has not shipped in a release, so no further migration adds them, and a development database that applied an earlier snapshot must be recreated (see below). `findDefinitionNameBinding(key, tx)` reads `name_binding` of the pinned definition row through the caller's transaction, so `result` can match a stored output type name without a second pool connection.
- `workflow_instances.state_json` and `current_step_id` become nullable (`status` has no check, so a `PENDING` instance needs no further change), and `baseline_logged BOOLEAN NOT NULL DEFAULT TRUE` is added.
- `workflow_history` gains twelve nullable columns (`actor`, `executor_id`, `command_id`, `step_id`, `outcome`, `definition_scope_key`, `definition_id`, `definition_version`, `plan_hash`, `state_version_before`, `state_version_after`, `patch_json`) and `entry_version SMALLINT NOT NULL DEFAULT 1`; existing rows keep nulls and version 1.
  `PgWorkflowHistoryRepository.appendDecision` writes the `DECISION` and `STATE_BASELINE` entries of the engine's decision log in one statement that also assigns the sequence (`MAX(sequence) + 1` under the execution lock) and stores `entry_version = 2`. `patch_json` holds the RFC 6902 patch as a JSON array (`[]` for no change, SQL `NULL` when the change was too large to log as a patch); a `STATE_BASELINE` holds the full state at `payload_json.state`. `executor_id` is the `claimed_by` of the entry's command, or of the instance's claimed command when the entry belongs to a command that is not claimed (a parked signal applied by another command's segment). The actor column is null on insert and set by the segment's attribution update, which also covers these entries through their `command_id`. Storage grows with each decision's changed fields, one full state at the first segment, at every migration and after every oversized change; a bound `WorkflowHistoryRedactor` keeps the values it names out of every one of these columns. `LegacyBaseline` consumes `workflow_instances.baseline_logged` (`UPDATE ... SET baseline_logged = TRUE WHERE id = $1 AND baseline_logged = FALSE`) in the segment's transaction, so an instance from before 0.4.0 logs one baseline at its first claim.
- `PgWorkflowHistoryRepository.listRange(id, after, upTo, limit, tx)` reads up to `limit` entries of an instance with `after < sequence <= upTo` in ascending order, with the `kind` of the command each names (a left join on `command_id` within the instance, `null` for an entry that names none), and leaves out `STATE_BASELINE` and any stored `entry_type` that this node's `WorkflowEntryType` does not know (written by a newer node), so a full page means there may be more. The caller pages by the last sequence read. It selects the enriched columns of the history service except that `payload_json` is selected only for `TASK_CREATED`, `TASK_COMPLETED`, `TASK_REASSIGNED` and `TASK_CANCELLED` (the entry types whose events read it, null for the others) and `patch_json` is never selected. The engine calls it on a pooled connection after a commit to serve `WorkflowHistoryListener`s. A failure is translated like any other history read.
- `workflow_definitions` gains nullable `signal_names_json` and `start_schema_json`. The definition store writes them in the same statement as the plan hash (code insert, code rehash, document insert) when the node binds the schema producer (`WorkflowSchemaModule`), leaves them unchanged for an unchanged hash, and fills a row that has both null with `fillSignalSchemas`, guarded by `signal_names_json IS NULL` and the expected plan hash. A node without the producer writes both as null. Recording a signal reads `signal_names_json` of the instance's pinned row in the caller's transaction (`PgWorkflowCommandRepository.declaredSignalNames`); a null column admits every name. A row written before the columns existed is also filled by the engine's plan cache after the first on-demand build of its plan on any node (see the engine module), by the same guarded `fillSignalSchemas` in a statement of its own on a pooled connection, so its undeclared signals are refused at record time from then on.
- `workflow_tasks.status` admits `COMPLETING` (the check `workflow_tasks_status_check` is replaced), and `reservation_command_id BIGINT`, `require_version_stability BOOLEAN` and `task_type VARCHAR(255)` are added, all nullable; existing tasks read null. `task_type` holds the logical type the plan declared for the step (`TaskRecord.taskType()`), and `TaskFilter.taskType` matches it exactly in `PgTaskStore.findByFilter`. A task being completed is `COMPLETING` and `reservation_command_id` names its `COMPLETION` command (whose `task_id` and `target_json`, holding the decision, the reviewed subject version and the completing actor, say what it completes); a new task writes `require_version_stability` from its plan and the payload schema of each decision into `decisions_snapshot_json`.
- `workflow_timers.delayed_job_execution_id` becomes nullable and `command_id BIGINT` is added.

The command log is written and read by `PgWorkflowCommandRepository`: the execution probe reads it ('Execution probe' below), a recorded start inserts its `START` command, and the executor claims and completes commands ('Executor commands' below). The same repository takes the per-instance execution lock and allocates positions in `workflow_command_queues` ('Lock-Order Requirements' below). The stores read these columns: an instance row with `status = 'PENDING'` and null `state_json` and `current_step_id` reads as a `WorkflowInstance` (it is not terminal); a `COMPLETING` task reads back with its `reservationCommandId`, `reassign` refuses it as if it were already completed and `markCompleted` completes it (it also still completes an `OPEN` task, for callers of the `TaskStore` SPI; the engine completes only a reserved task); `insertOpen` writes `require_version_stability` from `TaskRecord.requireVersionStability()`, and a row reads it back as `null` when the column is null; the decisions snapshot stores `payloadSchema` per decision only when present and reads it back as null when absent; `PgTimerStore` writes and reads `command_id` and no longer reads or writes `delayed_job_execution_id` (the column stays, nullable and unwritten), and its `markCancelled` also sets the linked command `CANCELLED` (clearing its claim) when that command is still unsettled, in the same statement. `PgWorkflowInstanceRepository` writes `PENDING` for a recorded start (and counts it as a live pin, as does the registry store's retirement count); `PgTaskReservations` writes `COMPLETING` and its reopening, and `PgWorkflowCommandRepository.recordTimer` writes a timer row and its `TIMER` command together ('Timer commands' below). Every optimistic update of an instance also writes its subject columns, because the first segment of a start resolves the subject.

The script sets `SET LOCAL lock_timeout = '30s'` and takes `ACCESS EXCLUSIVE` locks for the `ALTER`s until the migration commits; every statement is `IF [NOT] EXISTS` or drops before it creates, so a failed run can be repeated. Stop every node of the previous release before the first node of this release applies it. Existing rows keep their values.

Each `ALTER TABLE`, the index rebuild on `workflow_instances` and the primary-key rebuild on `workflow_dedup` take an `ACCESS EXCLUSIVE` lock on their table until the migration commits, and each index build is a sequential scan of its table under that lock, so the blocked time grows with table size. The script bounds its wait for each lock with `SET LOCAL lock_timeout = '30s'`: run it when no long transaction (a retention sweep, a long read) is open. While a statement waits for its lock, new statements on that table queue behind it for up to the timeout, per table, and then the migration fails and can be rerun; a manual run must be one transaction (`psql --single-transaction`), or the timeout has no effect. The column and index statements are `IF NOT EXISTS`, so an operator of a very large installation can add the scope columns on tasks and then instances and build the two scope keyset indexes with the exact statements of the migration as `CREATE INDEX CONCURRENTLY IF NOT EXISTS` on an autocommit connection ahead of the upgrade (set `lock_timeout` on that session too; a statement that times out changes nothing and can be rerun), and the migration then builds nothing for them. The business-key index is always dropped and rebuilt by the migration, and the `workflow_dedup` rename and primary-key change always run inside it: `ALTER TABLE ... RENAME COLUMN` has no `IF EXISTS` form, so do not run it ahead of time. Both `IF NOT EXISTS` forms match by name only, so use the exact statements; a failed concurrent build leaves an `INVALID` index that `IF NOT EXISTS` skips, so check `pg_index.indisvalid` and drop it first. `V1__` is unchanged. A development database that applied an earlier snapshot of this release must be recreated, because Flyway validation fails on the changed checksum and description of version 2.

**Upgrade from 0.3.0.** Stop all nodes that run 0.3.0 before the first 0.4.0 node starts and applies the migration. The 0.3.0 dedup statements use `ON CONFLICT (kind, scope, key)`; the renamed column and the new primary key `(kind, scope_key, dedup_namespace, key)` leave that conflict target without a matching index, so a 0.3.0 node that is still running after the migration fails every start. Keeping the old column name would not help, because the primary key change alone breaks the target. Pre-applying statements ahead of the upgrade does not lift this rule: run them only after the last 0.3.0 node has stopped. Rolling-deploy guidance applies only from 0.4.0 on, and rolling code back to 0.3.0 against a migrated database is not supported. After the upgrade the instances of 0.3.0 resume in the default scope and complete their stored task decisions.

**What the migration converts.** The same migration converts the running work of 0.3.0 in one step, so no 0.3.0 node and no 0.4.0 node run side by side (there is no mixed-fleet mode):

- Each `SCHEDULED` timer becomes one `TIMER` command at the timer's fire time, linked from the timer by `command_id`. The command kind follows the timer's purpose (a standalone timer fires, a signal timeout times out, a task due date and a task reminder keep their task). Timers of one instance get ascending sequences by fire time. Timers that already fired, were cancelled or failed get no command. A converted timer keeps its durable context except the `identity-snapshot` namespace, which is removed so no converted command can carry an identity to an executor. A converted signal timeout carries no `target_json`, because the timer row does not record the wait's signal names or branch; such a timeout is held back while any `SIGNAL` or `COMPLETION` recorded for its instance before its `fire_at` is `PENDING`, `DEFERRED` or `CLAIMED`, so a signal already on its way applies before the timeout can end the wait.
- Each branch with a `RETRY_SCHEDULED` status becomes one branch-addressed `RETRY` command, available at the branch's retry time (at once when it has none), and the branch is set to `RUNNING`. The command re-drives that branch once; it settles as stale when the branch has been superseded or its join has already decided. Nothing writes `RETRY_SCHEDULED` any more.
- Each instance that received a command gets its queue row, and every existing instance is marked `baseline_logged = FALSE`, so the first segment that claims it logs the full-state baseline. The mark is one unfiltered `UPDATE workflow_instances`, which rewrites every row of the table once while holding its locks: on a large instances table expect a one-time rewrite cost (time, WAL and table bloat until vacuum) inside the migration's transaction, and plan the maintenance window and a vacuum afterwards accordingly.
- The `ENQUEUED`, `PROCESSING`, `FAILED` and `ABANDONED` delayed jobs that fired 0.3.0 timers (handler `jobs/delayed/vertique.workflow.timer.fire/execute`) are deleted from the delayed-job table `job_executions` when that name resolves, in the schema the migration runs in (`current_schema()`), to a plain table. Finished jobs (`SUCCEEDED`, `CANCELLED`, `DEAD_LETTER`) and jobs of other handlers stay. When the job tables are absent, the migration still succeeds and deletes nothing.

**Job tables under another name or schema.** The migration resolves `job_executions` in the schema it runs in. A job table shared by several deployments or schemas is not supported by this automatic cleanup: it deletes the live timer-fire jobs of every deployment that shares the table, so migrating one schema removes the jobs of all; in that case keep the job tables out of the migrated schema and run the statement by hand once every sharing node is stopped. When the job tables live in another schema (a `db.schemas.job` mapping), the migration leaves them untouched, and the live timer jobs must be removed by hand before the first 0.4.0 node starts, because a 0.4.0 node does not run them and the converted commands fire the timers. Run, with `<schema>` replaced by the schema of the job tables (a trusted, validated identifier, never untrusted input, because the statement is not parameterized):

```sql
DELETE FROM <schema>.job_executions
WHERE handler = 'jobs/delayed/vertique.workflow.timer.fire/execute'
AND state IN ('ENQUEUED', 'PROCESSING', 'FAILED', 'ABANDONED');
```

`PgWorkflowInstanceRepository.insert` writes `scope_key` and `definition_scope_key` from `WorkflowInstance.scopeKey()` and `definitionScopeKey()` and no update statement changes them. `PgTaskStore.insertOpen` writes the task's `scope_key` from the owning instance row (`SELECT scope_key FROM workflow_instances WHERE id = …`; the instances table is qualified like every other reference when a `workflow` schema is mapped) and ignores the value on the `TaskRecord`, so every task creation path inherits the start scope of its instance; the guarantee belongs to this store, not to the `TaskStore` SPI. `WorkflowInstanceQuery.statuses()` adds `status = ?` for one status, `status = ANY(?::varchar[])` with a single array parameter for several, and nothing when the set is empty. `WorkflowInstanceQuery.scopeKeys()` and `TaskFilter.scopeKeys()` use equality for one key so PostgreSQL can use the scope index for ordered pages, and `scope_key = ANY(?::varchar[])` otherwise. Null omits the predicate and an empty array selects nothing. Keyset order and archive handling stay unchanged. The columns and the filters are information and a filter, not an isolation or authorization boundary: callers must not pass an unresolved scope as `null` expecting scoping. No operation addressed by instance or task id checks the scope either. Start dedup statements (`findStart`, `claimOrResolveStart`) and `findByBusinessKey` take the start scope and filter on `scope_key`; signal, task and dispatch dedup statements address the `default` scope. `PgWorkflowInstanceRepository.findDefinitionContract(key, tx)` reads `contract_name` from `workflow_definitions` through the caller's transaction, so a start replay on a node without the pinned plan takes no second pool connection.

### Signal correlation schema

`V002__definitions_scopes_recorded_execution_signal_correlation.sql` also creates the storage for signal correlation and its index on `workflow_instances`, in the same migration as the command log. No separate migration adds them.

- `workflow_signal_waits` holds one row per open wait entry. `wait_id` is the `UUID` primary key and has no column default, because the engine generates it: a version 7 UUID for a wait on a computed signal correlation key, and a version 4 UUID for a service reply wait, whose `correlation_key` is the `wait_id` text. `instance_id` is a foreign key to `workflow_instances(id)` with `ON DELETE CASCADE`, so purging an instance removes its wait records and no retention code reads the table. `step_id`, `fork_step_id`, `branch_id`, `scope_key`, `contract_name`, `definition_id`, `signal_name` and `correlation_key` are each `VARCHAR(255) NOT NULL`, `created_at` is `TIMESTAMPTZ NOT NULL`, and `reply_expires_at` is a nullable `TIMESTAMPTZ`: the exclusive cutoff of a bounded service reply wait, `NULL` for a keyed signal wait and for an unbounded reply wait. The insert writes it, and replaces it on conflict, with the rest of the row, so a wait entered again without a cutoff stores `NULL`. A correlation key longer than 255 characters is rejected by the column (SQLSTATE `22001`).
- `(instance_id, step_id, fork_step_id, branch_id)` is unique. `fork_step_id` and `branch_id` are `NOT NULL` and hold the empty string outside a branch, so the key binds the main path as well.
- `idx_workflow_signal_waits_contract_signal_key` on `(contract_name, signal_name, correlation_key)` serves delivery by key. `PgWorkflowSignalWaitRepository` writes the table: its insert replaces, with `ON CONFLICT` on the unique address, the row an instance left at the same step, fork step and branch, giving it the new `wait_id`; its match joins `workflow_instances`, leaves out instances in an end status (`COMPLETED`, `COMPENSATED`, `CANCELLED`, `EXPIRED`), filters contract name, signal name and key with the definition id and scope optional, and returns at most two rows in no set order, because the engine acts only on the count or on a single row; a read by `wait_id` serves the re-check under the execution lock. A row is deleted in the transaction that leaves the wait.
- `workflow_commands.provenance_json` is a nullable `JSONB` column of the command log; a command that records none, including every command the migration converts, reads `NULL`. The signal insert of `PgWorkflowCommandRepository.recordSignal` writes it from the engine's encoded provenance (`transport`, `source` and string `attributes`) and writes SQL null when the delivery carries none; no other insert writes it and no read selects it.
- `idx_workflow_instances_business_key_scope_key_definition_id` on `workflow_instances (business_key, scope_key, definition_id)` is partial, is not unique, and serves business-key lookup without a definition or scope. `PgWorkflowInstanceRepository.findLiveByBusinessKey` is that lookup for delivery by business key: it joins `workflow_definitions` on the instance's pin (`definition_scope_key`, `definition_id`, `definition_version`, the table's primary key), filters the contract name, leaves out instances in an end status (`COMPLETED`, `COMPENSATED`, `CANCELLED`, `EXPIRED`), keeps a definition row whose `signal_names_json` is null or lists the signal under `instance` (names under `branches` are not read), takes the definition id and the instance's own `scope_key` as optional filters, and returns at most two rows. It is the only index the recorded-execution part of the script adds to `workflow_instances`; the unique per-scope index on `(scope_key, definition_id, business_key)` stays.

**Rollout.** The signal correlation schema is part of the same script, so it follows the upgrade rule of the recorded-execution schema: stop every node of the previous release before the first node of this release applies the migration. No node that predates the schema runs against it. Every statement is `IF [NOT] EXISTS` or drops before it creates, so the script reruns safely after a failure.

The script builds the business-key index as a plain index build inside the migration transaction: it blocks writers of `workflow_instances` until the migration commits, the blocked time grows with the table, and `lock_timeout` bounds only the wait for the lock. On a large installation, build the index ahead of the upgrade without blocking writers, on an autocommit connection. The index names `workflow_instances.scope_key`, which the script adds, so add that column ahead of the upgrade first with the exact `ALTER TABLE` statement of the script (see the paragraph on the scope columns above). The script then keeps the index:

```sql
SET lock_timeout = '30s';
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_workflow_instances_business_key_scope_key_definition_id
    ON workflow_instances (business_key, scope_key, definition_id) WHERE business_key IS NOT NULL;
```

`IF NOT EXISTS` matches by name, so use this exact statement, with the `WHERE` clause. A failed concurrent build leaves an `INVALID` index that `IF NOT EXISTS` skips, so check `pg_index.indisvalid` and drop it first.

---

## Definition Registry And Source Storage

Definition and activation listings compare exact text. A term containing NUL or an unpaired surrogate
cannot match PostgreSQL text. Such an id returns no definitions. Such a scope matches nothing and
leaves other scopes in the filter intact.

The definition registry is built and tested against **PostgreSQL 15 or later**. `workflow_definitions` stores CODE metadata and DOCUMENT source text separately
from compiled plans. DOCUMENT source uses TEXT with kind/nullability constraints and no fixed database
size cap. The adapter enforces the shared `WorkflowDefinitionsConfig` policy at document boundaries.

`PgWorkflowDefinitionRegistryStore` also implements the engine-internal `TransactionalDefinitionReads<SqlClient>`: `findDocument(key, tx)` reads the record and the text of a document row on the caller's transaction handle, with the same size and digest checks as `findDocument(key)`, and takes no connection of its own. The plan cache reads rows through the store's own reads, outside any transaction.

`selectionRead(startScope, definitionId, tx)` is the read a first start selects its version from. It is one prepared statement (`UNION ALL` over `workflow_definitions` and `workflow_definition_activations`) that returns the id's rows in the start scope and the default scope (version, status, kind, contract, state type, failure mark, plan hash, and for an `AVAILABLE` version only, signal names and start-payload schema; no document text, provenance or name binding) and the activation records of both scopes. It runs on the caller's transaction handle, takes no connection, lock, `lock_timeout` or advisory lock of its own, and writes nothing; no migration is involved. Because it is a plain statement on the caller's connection, what it sees follows the caller's isolation level: at READ COMMITTED (PostgreSQL's and the framework's default) every activation committed before the read is seen by the next start on every node, and at REPEATABLE READ or SERIALIZABLE the read sees the caller's snapshot, so an activation change committed after that snapshot can be missed. The engine neither checks nor changes the isolation level, and no level is refused. The read is the linearization point for activation changes; pin admission (below) stays the fence for status, so a version deprecated or retired between the read and the insert is refused at every level.

Runtime document load writes a CANDIDATE. Publication uses a fresh UUID claim (`publish_token`, present exactly while the
status is `PUBLISHING`), local registration, then a fenced completion that makes the row `AVAILABLE`; obsolete completions fail and obsolete releases are no-ops. Every definition
mutation takes an id-derived transaction advisory lock followed by ordered locks on all rows of that
id. Claim ages use PostgreSQL wall clock after lock acquisition, with `publicationClaimTimeoutSeconds`
(default 60 seconds) as the stale age: a claim is stale when its age is at least that value. These locks serialize each store transaction, not the whole
cross-node compilation operation. Before every mutating lock acquisition, the store sets transaction-
local `lock_timeout` to `30000ms`; this bounds each advisory or row-lock wait independently. A timeout
rolls back the transaction, releases its locks, and clears the local setting when the connection is
reused. SQLSTATE `55P03` is surfaced as a retryable `WorkflowPersistenceException` with the exact
definition id in its context and the pessimistic-locking database failure preserved as its cause. The
store does not retry inside the aborted transaction.

The status column allows exactly `CANDIDATE`, `PUBLISHING`, `AVAILABLE`, `DEPRECATED` and `RETIRED`. No unique index limits
the available rows of a scope and id, so any number of versions and scopes of one id are `AVAILABLE` at once, and `complete`
changes only the row of its claim. Rows for the same id and version may coexist under different scope keys in every status, and
`list` returns them by optional scope, id and status set without reading document bodies. A claim, a completion and a
static document or code reconciliation look only at their own row; there is no per-id holder and no conflict between scopes.

`transition(key, from, to)` is a conditional status change under the id lock: it checks the row and the expected current status,
and updates only a row still in that status. The store accepts `AVAILABLE` to `DEPRECATED`, `DEPRECATED` to `AVAILABLE` and
`RETIRED` to `AVAILABLE` and no other pair; an unsupported pair, a missing row or a changed status fails with
`INVALID_TRANSITION`. A pair outside those three is refused before any statement is issued. The last two are the
reinstatement: the store does not check that an executable source exists or that its hash matches; the lifecycle does that
before it calls the store. Like every registry mutation (see `retire` below), the transaction runs at READ COMMITTED whatever the
server default.

`retire(key)` moves a CANDIDATE row, or a DEPRECATED row, to RETIRED, however recently it was deprecated. Every registry mutation runs at READ COMMITTED, whatever the server default, so the pin count sees
every row and pin committed while the mutation waited for the id lock. Under the id lock it checks the row, the status, and for a
DEPRECATED row the exact-version count of PENDING, RUNNING, WAITING and COMPENSATING instances (archived
rows included), in that order; a CANDIDATE row is retired without the pin check because a candidate is not admitted for
pinning (a runtime registered directly for the same version is outside the guard). AVAILABLE rows cannot retire. The count scans `workflow_instances` by definition id and version while
retirement holds the exclusive id lock and no index covers that predicate, so on a very large live instance table a
retirement can delay new starts of that id. `PgWorkflowInstanceQueryService.countNonTerminal(DefinitionKey)` exposes the same
scope-aware informational count (`countNonTerminal(definitionId, version)` counts the default scope); it is not the
retirement guard. The count and the retirement guard include only instances pinned to the definition's own scope.

`upsertCode(record, activateDefault)` and `upsertDocument(record, document, activateDefault)` insert a missing row and, only when
the row was inserted and `activateDefault` is true, write `(default, id) -> (default, version)` into
`workflow_definition_activations` in the same transaction and under the same id lock: one statement inserts the record or
replaces it only when the stored version is lower, so concurrent first boots write one record, the highest version wins in any
order, and a failure of either statement rolls back the row as well. The outcome is `INSERTED_AND_ACTIVATED` when that statement
wrote the record and `INSERTED` when the row was inserted and the record was left as it was (`activateDefault` false, or the stored
version already higher); the engine uses the difference to report the activation to `WorkflowDefinitionLifecycleListener`s.
`UNCHANGED`, `REHASHED`, conflicts and drift write no record, so a restart never activates and never undoes an operator's choice. Deploy a new version with `activateOnDeploy` false
while nodes running the previous code are still up, and activate it once every node runs the new code.

`insertCandidate` of a row in a scope other than the default one reads the locked rows of the id across every scope, after the advisory lock was granted, and refuses with `WorkflowDefinitionContractMismatchException` when the default scope holds the id, in any status, under another contract and the scope holds no row of the id; a default-scope insert is never refused for the rows of other scopes.

`insertCandidate`, `upsertDocument` when it inserts a missing row, and `upsertCode` when it inserts a missing row or replaces the plan hash of a row (which can change its contract and state type), also check the versions of the same scope and id from the same locked rows: a version whose contract name or state type name differs from that of another version of the scope and id in status `CANDIDATE`, `PUBLISHING`, `AVAILABLE` or `DEPRECATED` is refused with `WorkflowDefinitionException` naming the scope, id, version and the rule ("every version of a definition in a scope must name the same contract" or "must have the same state type"), before any row is written. `RETIRED` versions and the rows of other scopes take no part, and the rules hold on a node that has loaded none of the other versions. Because a retired version takes no part, `transition(key, RETIRED, AVAILABLE)` applies the same two rules, and the default-scope contract rule when no other version of the scope remains, to the version it reinstates under the id lock, and refuses with the same exceptions when a version of another contract or state type was loaded after the retirement.

Definition metadata listings and `listActivations(scopeKeys)` filter by the optional set on
`scope_key`. An empty set matches nothing. An activation pointing to another scope still belongs to its own scope.

`putActivation`, `removeActivation` and `listActivations` maintain `workflow_definition_activations`. A write runs like every registry mutation, under the id lock at READ COMMITTED: `putActivation` requires the target row `(target_scope_key, id, version)` to exist and be `AVAILABLE` (a refusal is `INVALID_TRANSITION` naming the target key), refuses with `WorkflowDefinitionContractMismatchException` a scope's record that names a default-scope version of another contract than the scope's own rows of the id, and then inserts or replaces the scope's record; `removeActivation` deletes it and accepts an absent record. The default-current guard lives in `transition` and `retire`: in the same transaction and after the lock was granted, a default-scope row is refused with `INVALID_TRANSITION` while the default scope's record of the id names its version, so a concurrent activation and deprecation serialize on the lock and the record never ends on a deprecated target. Rows of other scopes are not guarded. Delete a record with `removeActivation` (or `deactivateDefault` through the lifecycle) before deleting the definition rows it names, and note that tests or tools that delete definition rows directly must remove the id's records first because of the restricting foreign key.

A node keeps no copy of the activation records and runs no propagation pass: a first start reads the records of the id with its
selection read (see `selectionRead`), so an `activate`, `follow` or `deactivateDefault` committed on one node is seen by the next
start on every node, at the isolation level of the starting transaction.

Registry refusal messages can name other scopes and plan hashes: do not forward them to end users.

`migratePinAndState` writes the definition scope, the definition version and the plan hash of the re-pinned instance, so a migration to another scope's definition changes the stored definition scope. Run the cross-scope migration with `vertique-workflow-schema` installed when the two definitions use different state classes.

Pin admission: before `insert` creates an instance pin, `migratePinAndState` changes one, or `updateOptimistic`
resurrects a terminal instance (FAILED retry or FAILED to COMPENSATING), the repository takes
`pg_advisory_xact_lock_shared` on the definition id in its own statement, then reads the id's definition rows in a second
statement. Starts share the lock, so they do not serialize each other, but a queued deprecate or retire waits for them and
PostgreSQL queues later admissions behind that waiting writer, so long caller transactions can delay lifecycle and startup
mutations. The caller's pin transaction must therefore end before it awaits any store-owned lifecycle call for the same
id. At READ COMMITTED an id with no definition rows is admitted (a definition registered only by direct runtime registration after startup, or an engine built without the registry bootstrap, has none); otherwise the row of the pin's exact definition scope, id and version must exist with the plan hash and be `AVAILABLE`, and a resurrection also accepts `DEPRECATED`; the rows of other scopes and versions of the id play no part, so a plan hash of another scope's row is a drift against this scope's row. The pin is the instance's definition scope, definition id and definition version, so an instance pinned to a definition scope is admitted only against the row of that scope.
Under REPEATABLE READ or SERIALIZABLE the rows are read `FOR SHARE`, a changed row raises a serialization failure, and an id
with no visible row is refused with `INVALID_TRANSITION` (a snapshot taken before the first row cannot tell absence from a
newly managed id; this includes engines built by hand that skip the registry bootstrap). Every admission sets
`SET LOCAL lock_timeout = '30000ms'`; a timeout rolls back the caller's transaction, so retry the whole caller
transaction. In a caller-owned transaction the failure is the data-access `PessimisticLockingFailureException`
(SQLSTATE 55P03); the retryable `WorkflowPersistenceException` carrying the id is what the engine's own runners and the
store's lifecycle operations raise. The setting overrides a stricter `lock_timeout` configured on the role or session and
also bounds every later lock wait of that transaction at 30 seconds until its commit or rollback. Direct callers must pass a `SqlConnection` with a pending Vert.x transaction; a pool, bare or completed
connection, raw `BEGIN` or wrapper fails with `IllegalArgumentException` before any SQL.

DOCUMENT bodies require `server_encoding = UTF8`. The adapter checks this before its first body
read/write, caches only a successful capability result, and retries a failed lookup on the next
operation. Metadata and CODE-only operations do not require that capability. Every source read checks
UTF-8 byte length and code-point count in the same SQL statement that conditionally projects the body.
Oversized rows return identity/counts with no body transfer, then fail with a sanitized key/limit
message; they are not treated as absent. Metadata listing never selects the source body.

`failure_reason` (`VARCHAR(64)`, nullable, no check constraint) holds the name of the rule a failing scope row breaks,
`STATE_TYPE_NOT_EXTENDED` or `NAME_BINDING_UNRESOLVED`, and is null for every other row. Only `recordFailure(key, failure)`
writes it, in one `UPDATE` under the definition id lock that only matches a DOCUMENT row of a scope other than `default` (a default scope row, a CODE row or a RETIRED row is left untouched), and a startup or a reconciliation pass that finds no conflict clears it. `find` and
`list` read it into `WorkflowDefinitionRecord.failure()` with the rule's fixed description as the detail; a reason this
release does not know reads as no failure. Nothing is refused when a start is recorded: the column refuses nothing, and a start of a failing version is
recorded like any other. The executor fails the recorded start, judging from its own node's evaluation of the
version and not from this column, so nodes that ship different code can rewrite it during a rolling deploy.

The stored plan hash covers the compiled plan structure, not callback bodies. `name_binding` holds, as a JSON
object, the binary name of each state and payload class the plan names, mapped to the name the hash used. The
adapter writes it in the same statement as the plan hash and never alone: when a version is first recorded (a code
row, or a document candidate) and when a changed code hash replaces the stored one. Publication, deprecation,
retirement and reinstatement leave it as it is. Every start hashes the version with the stored
binding, so annotating a class after the version was published keeps the hash of that version, and a version first
published afterwards records the logical name. A class that a non-retired version is bound to by its binary name
cannot move until those versions are retired; startup fails naming the version and the recorded name. A version that
instances of an earlier release started under is recorded by the first start of this release with the names its
classes have then, so upgrade before you annotate a class those instances use.
Annotate contracts and types before moving them. The `document_digest` column holds
the lowercase hex SHA-256 of the stored UTF-8 text (present exactly on
DOCUMENT rows). The adapter writes it with every document, treats an equal plan hash with a different text
digest as drift when a packaged document is reconciled, and verifies it on every guarded source read (after the
size-envelope check): altered stored text is never returned and fails as drift. This detects accidental or
concurrent change of stored text; it does not authenticate the writer, so restrict write access to the table.
Any other writer of DOCUMENT rows must supply the digest. On first boot after upgrading, every application that uses the PostgreSQL module writes a global CODE row per code-first definition even if it never touches documents; the `V002__` migration must have run.

With a durable registry store bound (the PostgreSQL module binds one), the engine records every code definition, and with `WorkflowDefinitionModule` installed also the packaged documents, and restores available documents of every scope after
Flyway migration, and refreshes verified definition-cache entries
from committed metadata before BOOTSTRAP verticle deployment. Every node sharing live document rows must
carry their loaders and callback/type catalogs. Source locations are attribution, never remote fetch
instructions. Configure the same policy on every node; raising the input limit increases memory and
parse cost, and lowering it below required stored sources makes startup fail. The stored envelope is
floor(3L/2) UTF-8 bytes and L code points for configured raw input limit L (default 262144 bytes).

**Placement.** The migration script is unqualified, so the migration instance's default schema decides where the twelve tables and their indexes land. In named Flyway mode with a `db.schemas.workflow` entry, that schema is the default, and the stores qualify every table with it, so both agree. In single mode the migration lands where the single-run configuration says (see [Flyway Configuration](#flyway-configuration)). `V002__definitions_scopes_recorded_execution_signal_correlation.sql` also creates a trigger function and a trigger on `workflow_commands`, and the identity column of that table creates a sequence; they land in the same default schema as the tables. The module creates no views. The trigger notifies on the unqualified channel `vertique_workflow_commands`, which is database-wide, not per schema.

---

## Flyway Configuration

The workflow migration is declared once, by `WorkflowMigrationsModule`, and can be run two ways. The declaration is metadata only: it names the `workflow` instance and the location `classpath:db/migration/workflow`, has no dependencies and needs no connection pool, so a migration-only component can include it on its own. `WorkflowPostgresqlModule` includes it, so an application that wires the workflow stores contributes the declaration automatically.

### Named instances

Give the workflow tables their own schema and history table:

```json
{
  "db": {
    "schemas": { "workflow": "workflow_data" }
  },
  "flyway": {
    "mode": "MIGRATE",
    "named": true,
    "instances": { "workflow": {} }
  }
}
```

`"named": true` turns on named mode; `instances` only carries per-instance overrides and may be omitted (`"named": true` alone runs every wired declaration with the root settings). `instances` without `"named": true` is a configuration error.

- **One setting places everything.** `db.schemas.workflow` is the instance's default schema and history schema, and the twelve stores qualify every workflow table with it, so the migration and every statement use one schema. The tables and indexes land there, and the history table is `flyway_schema_history_workflow` in that schema.
- **Run it through the named runner.** A migration component installs `DbModule`, `DbFlywayModule` and `WorkflowMigrationsModule` (plus the configuration and Vert.x modules the application already uses), and calls `FlywayMigrationRunner.run(vertx)`; `FlywayMigrationStartupStep` runs the same engine at startup. `dev.vertique:vertique-db-flyway` documents `instances()`, `run(Vertx)`, reports and failures.
- **Without a `db.schemas.workflow` entry** the migration uses the first entry of the instance's Flyway `schemas` list, or the connection's default schema, and the stores stay unqualified. Configure the migration and runtime connections to the same default schema.
- **Include `DbModule` in the migration component** (or bind `DbSchemas` yourself). A named migration component without either ignores `db.schemas`, and the tables can land in a different schema than a runtime component with `DbModule` queries.
- **The application's own migrations** are a separate instance with a disjoint location such as `classpath:db/migration/app`. A broad `classpath:db/migration` location overlaps `classpath:db/migration/workflow` and is rejected.
- **A dedicated DDL user** is set with `flyway.user` and `flyway.password` (both, or neither), or per instance with `flyway.instances.workflow.user` and `flyway.instances.workflow.password`. Without them the migration uses the `db` pool credentials.

`dev.vertique:vertique-db-flyway` documents the full instance configuration, the agreement rules between `db.schemas` and Flyway schema lists, and the failure model.

### Running the migration without the application

The migration does not need the application to start. A migration-only component is an ordinary Dagger component that:

- installs `DbModule`, `DbFlywayModule`, `WorkflowMigrationsModule` and the configuration module, together with the declaration modules of every other instance the deployment migrates (for example the job and inbox/outbox migration modules, and a module contributing the application's own `MigrationDefinition`);
- binds the caller's `Vertx` and the application configuration, and exposes `FlywayMigrationRunner`;
- installs no `DbPostgresqlModule`, no `WorkflowPostgresqlModule` and no worker or HTTP modules, so no connection pool, HTTP server or worker deployment is ever created.

A one-off deploy step or job builds that component, calls `FlywayMigrationRunner.run(vertx)` and reads the `MigrationReport`; the runtime replicas then start in `VALIDATE` or `DISABLED` mode against the migrated schemas. The runner uses the `Vertx` instance it is given for blocking work only and never closes it, so the caller keeps using it afterwards. `dev.vertique:vertique-db-flyway` documents the concurrent-start behavior of the runner and the `lockRetryCount` setting.

**Class loader.** The runner captures the calling thread's context class loader when `run` or `migrate` is called (its own class loader when the thread has none), and resolves packaged scripts and application locations through that loader, not through the ambient loader of the Vert.x worker thread that executes the migration. Call it from a thread whose context class loader can see the migration scripts, normally the application class path. Instance locations are independent per directory prefix: `classpath:db/migration/job` and a sibling such as `classpath:db/migration/job-v2` never read each other's scripts.

### Single Flyway configuration

Without `flyway.named`, the default `classpath:db/migration` location already includes the bundled `db/migration/workflow` scripts, so no extra location is needed. Every bundled adapter ships its own `V1` script, so one history can hold only one of them (a second would fail with a duplicate version); to run several adapters, set `"named": true`. Wired migration declarations are ignored in a single run, so adding another adapter module never switches the mode. The single-history example:

```json
{
  "flyway": {
    "mode": "MIGRATE",
    "user": "ddl_user",
    "password": "ddl_secret"
  }
}
```

If you override `locations`, list the workflow directory next to an application directory that does not contain it, for example `["classpath:db/migration/workflow", "classpath:db/app"]`. Do not list both `classpath:db/migration` and `classpath:db/migration/workflow`: the first already covers the second.

In this mode the migration lands where the single-run configuration says, and nothing checks it against `db.schemas`. If `db.schemas.workflow` is also set, the stores query that schema, so make the `flyway.schemas` list (first entry) or the connection default match it, or the stores will look in a schema the migration never filled.

### Runtime placement

- **The stores read placement from `DbSchemas`.** A runtime component that installs `DbModule` gets it from `db.schemas`, with no Flyway module or Flyway configuration. A component that installs neither `DbModule` nor its own `DbSchemas` binding keeps unqualified SQL.
- **Check the keys yourself.** `db.schemas` keys are open and are not validated, so a misspelled key (`workflows` for `workflow`) leaves the placement unmapped and the SQL unqualified, with no error. Compare `DbSchemas.mappings()` with the instance names before deploying.
- **The runtime database role needs `USAGE` on the mapped schema**, besides the usual privileges on the tables.
- **An invalid mapping fails at construction.** A mapped schema that is not a single valid PostgreSQL identifier throws `IllegalArgumentException` when a store is created, not on the first query.
- **Your own tables.** An application can inject `DbSchemas` and place its own tables with the same mapping mechanism; see `dev.vertique:vertique-db-core` (`DbSchemas`) and `PgTableNames` in `dev.vertique:vertique-db-postgresql`.
- **One source of `DbSchemas`.** A component that binds `DbSchemas` itself cannot also install `DbModule`: Dagger reports a duplicate binding at compile time, with no silent precedence.

---

## Required App Wiring

A typical durable workflow application includes:

```java
@Singleton
@Component(modules = {
    VertxModule.class,
    WorkflowCoreModule.class,
    WorkflowPostgresqlModule.class,
    WorkflowServicesModule.class,
    TransactionalMessagingPostgresqlModule.class,
    TransactionalMessagingServiceModule.class,
    DbModule.class,                              // supplies DbPoolConfig and DbSchemas (from db.schemas)
    DbPostgresqlModule.class,
    DbFlywayModule.class,                        // only to run the migration at startup
    AppModule.class
})
public interface AppComponent {
    WorkflowOperations workflowOperations();
    WorkflowInstanceQueryService workflowInstanceQueryService();
}
```

The runtime needs `DbPostgresqlModule` (the `Pool` and the PostgreSQL failure mapper) and `DbModule` (the pool configuration and the optional `db.schemas` placement). `DbFlywayModule` is needed only when the application runs the migration itself at startup; a runtime that migrates elsewhere installs no Flyway module and no Flyway configuration.

Add optional modules based on behavior:

| Behavior | Add |
|---|---|
| Timer steps, signal timeouts, task due dates and reminders | Nothing to add: they are `TIMER` commands that the executor runs |
| Human task service API | `WorkflowTasksModule` |
| External workflow event stream | `WorkflowEventsModule` |
| YAML/JSON definition loading | `WorkflowDefinitionModule` |
| In-flight definition migration | `WorkflowMigrationModule` (from `dev.vertique:vertique-workflow-core`; not the schema-migration declaration `WorkflowMigrationsModule`, which this module already includes) |

### Executor commands

`PgWorkflowCommandRepository` is the executor's side of the command log; each statement composes its eligibility from `CommandEligibilitySql`:

- **Record** (`recordStart`, in the caller's transaction): allocates the next queue position and inserts a `START` command in state `PENDING`, with `recorded_at` and `available_at` read from the database clock by the insert itself, the start payload stored as `payload_json`, the idempotency key as `dedup_key`, and a caller-supplied subject reference as `target_json`. Every command insert also stores, as `context_json`, the durable context the recording caller has bound (`DurableContextPropagator.mergeCaptured` for the `WORKFLOW` boundary, encoded for the command row's carrier descriptor: target kind `workflow-command`, the instance id as address and the queue position `seq` as carrier id) without the identity-snapshot namespace, in the `{"context": {...}}` wrapper; the column is `NULL` when the capture is empty or the repository was built without a propagator.
- **Who asked**: every command insert (`recordStart`, `recordSignal`, `recordCompletion`, `recordRetry`, `recordMigration`) also writes the `actor` column from the nullable `WorkflowActor` the engine passes, as `{"kind","value"}`; no actor, and the previous arities, write `{"kind":"NONE"}`. `recordTimer`, `recordReplyTimer` and a rearmed timer write the system with the reason `timer`. `fence` returns the stored actor on the `SegmentCommand` (`null` for a row recorded before actors were logged, or recorded with `NONE`). The history entries the repository writes itself (deferral, dead letter, settlement at the end of an instance, supersession) copy the actor of the command they are about, with `NONE` for a command that has none; `cancelAll` writes its `COMMAND_CANCELLED` entries with exactly the canceller it is given, `NONE` when there is none, and never with the actor that recorded the command. `attributeHistory(instance, fromSequence, actor, tx)` sets the actor on the instance's history entries from that sequence on that have none, and `attributeSegmentHistory` does the same for a segment, taking the actor of the command an entry names (its `command_id`, or the `commandId` of its payload) and the segment command's actor for any other entry; both write only entries whose `actor` is null and run in the transaction that holds the execution lock.
- **Actor storage.** Commands, history, definitions, activations and tasks store the actor in one JSONB column as `{"kind","value"}`, written and read through `WorkflowActorMaps`, exactly as given: the workflow strips, cuts and validates nothing, so what the database can hold is the only limit. A history `actor` has three states: SQL null for an entry that is not attributed yet, `{"kind":"NONE"}` for an entry attributed to no one, and an actor object. A stored actor that cannot be read yields no actor on a history, command or registry read and is logged by exception class; a task read still fails.
- **Command and definition on a segment's entries**: `attributeSegmentHistory(instance, fromSequence, fallback, command, pinned, tx)` is the same one update as the shorter arity. It sets `command_id` from the `commandId` of an entry's payload where the column is null and the command exists, and never to the command the segment executes (an entry written under another command's scope, such as a parked signal applied during the segment, would be given the wrong one). It sets the definition columns to `pinned` on the entries from that sequence on that record none (an entry keeps a value it has); for a `MIGRATION` command it sets no definition, because the pin changes when the migration applies, so its entries keep what their writer recorded. It writes only entries whose `actor` is still null.
- **History announcement**: the claim branches that write history (an ended instance's command settled, a command dead-lettered), the first deferral of a command (later ones write no history) and the failure-disposition transaction run inside the engine's `WorkflowHistoryEventPublisher` once they hold the instance's execution lock, so the entries they write (`COMMAND_*`, `FAILED`) reach the history listeners after the commit; an ordinary claim, a later deferral and an empty lookup run no extra statement. Commits of one instance can reach a listener out of order, so a consumer orders events by their `sequence`. The publisher is read lazily from the Dagger graph, because it takes execution locks through this repository. With no listener bound they run exactly as before.
- **Record a signal** (`declaredSignalNames`, `raiseOpenSignals`, `recordSignal`, in the caller's transaction): reads the pinned row's `signal_names_json`, raises the instance's `open_signals` count (creating the queue row when missing, then the conditional update), and allocates the next queue position and inserts a `SIGNAL` command in state `PENDING` with the same clock reads as a start, the payload as `payload_json`, the dedup key as `dedup_key`, the name and address as `target_json` (a delivery by key adds the matched record's `wait_id` as the property `waitId`, and only then, so every other target keeps its shape; the provenance of a correlated delivery goes to `provenance_json`, never to the target) and the sanitized explicit carrier as `explicit_carrier_json` (same `{"context": {...}}` wrapper); the context capture is stored as for a start. The fence and the parked-command read return both `explicit_carrier_json` and `context_json` to the segment, which binds them as described in the engine module reference.
- **Peek**: a pooled read without locks of the claimable heads (joined with their instance's pin), oldest availability first. The limit applies to the commands before the join, walking the partial index on `available_at`, so a pass judges the commands it passes over plus the heads it returns, not the whole backlog: its cost follows the limit and the in-flight claims, whatever the number of pending commands. A command queued behind an unsettled earlier command of its own instance is passed over too, so a pass also reads the signals queued behind each head that is in flight or not yet claimed; an instance holds at most `workflow.recording.maxOpenSignalsPerInstance` open signals, which bounds that reading. The statement locks `workflow_commands`, then `workflow_tasks`, then `workflow_instances`.
- **Due count** (`countDue(cap)`, the reading of the intake limit): a pooled read without locks that counts the `PENDING` and `DEFERRED` commands whose `available_at` has come, ordered by `available_at` under a `LIMIT` of `cap`, so it walks the partial index on `available_at` and stops after `cap` due commands, whatever the statistics say. `state` is a filter on that index, so the walk also passes over the claimed commands that come first, which executor slots bound. It does not judge whether a command is at the head of its queue, and it does not count timers and backed-off commands that are not yet due, nor parked, dead or claimed commands.
- **Claim**: one transaction of its own: `pg_try_advisory_xact_lock` on the instance, then a locking read (`FOR UPDATE`) of the command that checks `claimable` again and joins the instance's status. A busy lock or a command that is no longer claimable writes nothing. Otherwise, in this order: an instance that has ended (`COMPLETED`, `COMPENSATED`, `CANCELLED`, `EXPIRED`) settles the command as the engine's outcome table states (`REJECTED` with a `COMMAND_REJECTED` entry; `STALE` with a `COMMAND_STALE` entry for a branch-addressed signal and for a timer; `CANCELLED` with a `COMMAND_CANCELLED` entry and an `INSTANCE_CANCELLED` reason when the instance was cancelled, whatever the kind) with the token cleared and `last_error` set to the reason (an `INSTANCE_ENDED` reason otherwise), spends no attempt and never dead-letters, and leaves the instance as it is; a completion also cancels the task it reserves; else a command with `attempts` at or above the configured `maxAttempts` becomes `DEAD` with the token cleared, its attempts unchanged, an `ATTEMPTS_EXHAUSTED` reason and a `COMMAND_DEAD_LETTERED` history entry, and a `START` also sets its instance `FAILED` (`error_type` the reason code, `completed_at` now) with a `FAILED` history entry; else one `UPDATE` sets `CLAIMED`, `attempts + 1`, a new `gen_random_uuid()` token, `lease_until` and `claimed_by`. `claimed_by` is kept after completion. The peek reads whether the instance has ended, so that such a command is claimed without making a plan resident.
- **Bounded reply signals**: `recordSignalBefore(..., actor, expiresAt, tx)` takes the same arguments as `recordSignal` and one more, the cutoff, and returns an empty result when the signal is too late. It allocates the queue position as `recordSignal` does and inserts the `SIGNAL` command with the same statement, guarded by the single `clock_timestamp()` read that becomes the command's `recorded_at` and `available_at`: the row is inserted only when that read is strictly before the cutoff. A refused signal inserts no command and the position it took stays unused, so the caller must undo the position, its dedup claim and its counters (the engine does, under a savepoint, before it reports the signal as unmatched). The payload, provenance, actor and carrier are stored exactly as for `recordSignal`, and neither method counts toward the instance's open-signal limit; the caller does that. A timely signal may commit after the cutoff.
- **Reply signals**: `recordedReplyName(instance, waitId, dedupKey, tx)` reads the signal name of the `SIGNAL` command recorded for that instance, wait id (`target_json` `waitId`) and dedup key, whatever its state, so a completion can be fenced after its command has settled. A claim that finds a correlated `SIGNAL` command with a reserved reply signal name on an instance that completed, was compensated or expired settles it `STALE` (reason: the wait entry is closed) instead of `REJECTED`; for a cancelled instance the cancellation settlement above applies.
- **Defer** (`defer`): one transaction of its own for a head the node cannot run: `pg_try_advisory_xact_lock` on the instance, then a locking read (`FOR UPDATE`) of the command that checks `claimable` (which includes being available now, so a command already deferred into the future fails it), and that the instance's definition scope, id, version and plan hash equal the head's. A busy lock or a failed check writes nothing and returns `0`. Otherwise one `UPDATE` sets `DEFERRED`, `deferral_count + 1`, `available_at` the database clock plus `min(5 s * 2^count, 5 min)` computed from the count before the increment, and a `NOT_RUNNABLE` reason in `last_error`; attempts, token and lease are untouched. When the count goes from 0 to 1 it also appends one `COMMAND_DEFERRED` history entry whose payload holds the command id, sequence, kind and reason, never the command payload. It returns the new count.
- **Park, settle and re-queue signals** (in the segment's transaction): `park` sets a claimed command `PARKED` with the token and lease cleared and the attempt its claim spent restored, fenced on the claim; `reject(..., lastError)` and `stale` settle it with a reason; `settleParked` moves a `PARKED` command to `COMPLETE`, `REJECTED` or `STALE` with no token; `requeueParked` moves a `PARKED` command back to `PENDING` with its `seq`, id, attempts and counters and `available_at` no later than now, which wakes executors through the trigger. `deadlineBlocked` reads the `TIMER` commands of `timer_kind` `TIMEOUT` whose `target_json` names the wait (`stepId` and, for a branch wait, `branchId`) and whose `workflow_timers` row is still `SCHEDULED`: a timeout that has fired has left its wait even while its own segment is open, so a wait the instance enters again is a new one. The parked-command reads return each command's `waitId`, which the engine compares with the open wait records. `wasParked` also answers `true` for a command that has a `COMMAND_DEAD_LETTERED` entry, so a signal re-offered by a retry logs `SIGNAL_APPLIED` when it applies.
- **Timer commands**: `recordTimer(spec, tx)` takes the next position of the instance's queue and inserts, in the caller's transaction, a `TIMER` command (`timer_kind` `FIRE`, `TIMEOUT`, `DUE` or `REMINDER` from the timer's purpose; `timer_id`; `task_id` for a due date or reminder; state `PENDING`) whose `recorded_at` and `fire_at` are read from `clock_timestamp()` in the insert and whose `available_at` equals `fire_at` (a delay counts from the recording, an instant already past is taken as the recording time), and then the `workflow_timers` row with `command_id` set, the same fire time and `metadata` signed for `WorkflowTimerCarriers`. A `TIMEOUT` command's `target_json` is `{stepId, forkStepId?, branchId?, signalNames}`. `fence` returns the command's `timer_kind`, `timer_id` and `task_id` in the `SegmentCommand`. `recordReplyTimer(spec, expiresAt, tx)` records the timeout of a bounded service reply wait that fires at an exact instant: it requires one main-path reply wait for the instance and step with the same `reply_expires_at` and both outcome names. It adds the wait's id to the command's `target_json` as `waitId`, and stores `expiresAt` itself as the command's `fire_at` and `available_at` and as the timer row's fire time, even when it is already past. `recorded_at` is the real `clock_timestamp()` and is not moved back to the cutoff. It needs the instance's execution lock, and only a `SIGNAL_TIMEOUT` timer. Rearming a timer whose `target_json` has a `waitId` makes the new command available at its exact `fire_at` as well, where any other rearmed timer becomes available at the earlier of its `fire_at` and now. A claim that finds the instance ended settles a `TIMER` command `STALE` (history `COMMAND_STALE`), not `REJECTED`.
- **Retry and migration commands**: `recordRetry` and `recordMigration` take the next position of the instance's queue and insert, in the caller's transaction, a `RETRY` command (no target) or a `MIGRATION` command (`target_json` `{version, scope?}`), state `PENDING`, with the recording caller's durable context. `peek` reads a `MIGRATION` command's target version and scope into its head, so the executor can make the target plan resident or defer. `hasDeadLetters` is one existence read over the partial index of `PARKED` and `DEAD` commands.
- **Recovery** (in the segment's transaction, under the execution lock): `readStart` reads the instance's `START` command (payload, target, key, recorded context); `supersedeDeadStart` sets a `DEAD` `START` to `SUPERSEDED` with a `COMMAND_SUPERSEDED` entry and leaves a `START` in any other state alone; `reofferDeadLetters` is one statement that sets every `DEAD` command of the instance to `PENDING` with `attempts = 0`, the token and lease cleared and `available_at` no later than now (so the trigger wakes executors), and in the same statement raises `workflow_command_queues.open_signals` by the number of re-offered `SIGNAL` commands without the limit check; a re-offered completion keeps its task `COMPLETING`. `settleEnded` locks, in ascending id order, the `PARKED` and `DEAD` commands of an instance whose status is ended and settles them in one statement, each `REJECTED` with an `INSTANCE_ENDED` reason (`CANCELLED` with an `INSTANCE_CANCELLED` reason when the instance was cancelled), with one `COMMAND_REJECTED` (`COMMAND_CANCELLED`) entry each; it cancels the task a dead-lettered completion still reserves, and in the same statement lowers `open_signals` by the number of `PARKED` signals only (the slot of a `DEAD` signal was released when it was dead-lettered). The engine calls it when a segment's drive has ended the instance and after every segment that applied its command; commands that are still active are left to settle when they next execute.
- **Cancel** (`cancelAll`, in the caller's transaction, under the execution lock): one statement locks every `PENDING`, `DEFERRED`, `CLAIMED`, `PARKED` and `DEAD` command of the instance in ascending id order and sets it `CANCELLED` with the token and lease cleared, `settled_at` now and an `INSTANCE_CANCELLED` reason that names the kind and no payload value, and in the same statement lowers `open_signals` by the number of those that were open signals (`DEAD` ones lower nothing; the count never goes below zero). It then appends one `COMMAND_CANCELLED` entry per command (a signal's names the signal, bounded) and returns the cancelled commands with their timer and task ids so that the engine can finish the timers and the tasks that cancelled completions reserved. `cancel(commandId, token, lastError, tx)` is the fenced single-command form for a claimed command whose instance was found cancelled. `PgTaskStore.markCancelled` cancels `OPEN` and `COMPLETING` tasks.
- **Fence, complete, reject** (in the segment's transaction): the fence locks the row `FOR UPDATE` and checks `CLAIMED`, the claim's token and `atHead`; completion sets `COMPLETE`, clears the token and lease and stamps `settled_at`, fenced on the same state and token, and returns the row count.
- **Release**: one pooled statement that takes no lock and returns a claim to `PENDING` with its attempt restored, only while the command is still `CLAIMED` with the claim's token.
- **Transient retry** (`retryTransient`): one transaction that locks only the command row (`FOR UPDATE`, `CLAIMED` with the claim's token) and returns it to `PENDING` with the attempt restored, `transient_count + 1`, `available_at` the database clock plus the backoff of the new count, the token and lease cleared and a `TRANSIENT_FAILURE` reason in `last_error`. It takes no execution lock.
- **Failure disposition** (`failCommand`): one transaction of its own that tries the execution lock (a busy lock answers `BUSY` and writes nothing, so the executor retries without holding a connection), locks the command row under the same token fence (`CLAIM_LOST` and nothing written when the command is no longer `CLAIMED` with it) and settles it `FAILED` with the token cleared, `settled_at` and the sanitized reason; the instance becomes `FAILED` (`error_type` the reason code, `error_message` the same text, `completed_at` now) with a `FAILED` history entry (`stepId` null) unless it has already ended or failed; the repository then calls the engine's failure listener inside the same transaction, which emits `WORKFLOW_FAILED`. The dead-letter branch of the claim does the same for a `START`.
- **Last error**: every writer stores `<REASON_CODE>: <message>` built by the engine's `CommandErrors` (at most 4000 characters, no exception text, class names, SQL or payload). The probe additionally cuts the column to 4000 characters when it reads.

A segment runs through `PgWorkflowTransactionRunner`'s deadline overload, so the work's client is the `vertique-db` deadline-guarded connection. It is a `SqlConnection` that delegates `transaction()`, so the engine's check of a pending Vert.x transaction accepts it, and it refuses every statement executed after the deadline. `prepare()`, `begin()` and `close()` always fail on it, so `Query.stream(...)` is unavailable in a segment.

### Executor wake-up

A command that becomes `PENDING` or `DEFERRED` wakes the node's executor instances at commit, through the `pg_notify` trigger
on the channel `vertique_workflow_commands` (payload: `available_at` in epoch milliseconds, no instance id). The node has one
`CommandNotificationListener` (public, `dev.vertique.workflow.postgresql.executor`), shared by every `workflow-executor`
instance of the node, whether deployed by the deployer or started with `WorkflowExecutorControl.start()`:

- **One connection per node.** The first instance to start opens a dedicated connection outside the pool with the pool's
  `PgConnectOptions` (TLS and credentials), issues `LISTEN vertique_workflow_commands` and nothing else, and never begins a
  transaction. The last instance to stop closes it. The channel is database-wide: an instance may be woken for a command another
  node or engine owns, peeks and finds nothing.
- **The payload is a hint.** Only digits are read, as the command's available time; anything else wakes the instances to peek
  now. Each registered instance is woken with `runOnContext` on its own verticle context, never on the connection's context.
- **Scheduling is separate from reports.** The executor reads `findEarliestAvailabilityDelayMs()` through
  `PgCommandWakeupQueries`, which samples the database clock once and returns the nonnegative delay to the earliest future
  `PENDING` or `DEFERRED` availability. The executor schedules that delay on a monotonic timer; it does not compare the
  notification timestamp with the JVM clock. The `findNotYetAvailable` read remains a bounded diagnostic list for
  `IdleReport` and is not used to schedule the executor.
- **Loss degrades to polling.** A connection that cannot be opened or is lost leaves the instances polling every
  `pollIntervalMs`. The listener logs one warning for the outage, with the exception class only and no connection details, and
  tries again once per `pollIntervalMs`. There is no liveness check and no restart logic.
- **Queue usage.** While at least one `WorkflowExecutorObserver` is bound, the listener reads `pg_notification_queue_usage()` on
  a pooled connection every five seconds, outside any transaction, and reports it as `QueueSnapshot.notificationQueueUsage`
  (a value from 0 to 1). The other fields of that snapshot are zero; the executor instances report the queue counts. A usage
  near 1 means a session that listens is not consuming notifications, and new notifications then fail at commit.
- **Factory-built engines** construct the listener with the Vert.x instance, the pool's connect options, the pool, the observers
  and the two intervals, and pass it to `WorkflowEngineParts.Builder.commandWakeups`.

### Execution probe

`WorkflowExecutionProbe` completes when an instance (or every instance) has no command in flight and none an executor could claim now. `PgWorkflowCommandRepository` answers it with plain pooled reads of `workflow_commands`: it opens no transaction on a caller's connection and takes no lock, and it judges time with the database clock (`now()`). `CommandEligibilitySql` is the one SQL rendering of the eligibility rule, composed by every reader: a command is claimable when it is at the head of its instance's queue (no earlier `PENDING`, `DEFERRED` or `CLAIMED` command blocks, where a timer before its `fire_at` and a held-back timer block nothing), is not held back, is available, and is `PENDING`, `DEFERRED`, or `CLAIMED` under an expired lease. `PARKED`, `DEAD` and settled commands block nothing. A due-date or reminder timer is held back while its task is `COMPLETING`, including under a dead-lettered completion. A timeout timer is held back while a `SIGNAL` or `COMPLETION` for its wait, recorded before the timeout's `fire_at`, is `PENDING`, `DEFERRED` or `CLAIMED`: the wait is read from the timeout command's `target_json` (the signal names the wait accepts, its `branchId` and `forkStepId`) and `task_id`, and a signal targets it when its name is among the accepted names and its branch address is the same. When the timeout's `target_json` has a `waitId`, a signal must also carry that same `waitId`, so only the answers recorded for that exact wait hold it back, under either the success or the failure name; a timeout without a `waitId` keeps the rule above. A parked or dead-lettered signal holds nothing back. A timeout whose `target_json` is null (one converted by the upgrade) is held back by any such `SIGNAL` or `COMPLETION` of its instance. A `CLAIMED` command under a live lease counts as in flight. The report lists `DEFERRED` commands that are not claimable, `PARKED` commands, and the other `PENDING` and `CLAIMED` commands that are not claimable, ordered by instance id then sequence; `stuck` lists every `DEAD` command and every `PENDING`, `DEFERRED`, `CLAIMED` or `PARKED` command whose first availability (`fire_at` for a timer, `recorded_at` otherwise, never the moving `available_at`) is older than `workflow.executor.stuckAfterSeconds`; a command may be in `stuck` and in its state list. Each list holds at most 1000 commands.

Tests that run no engine build a probe from a pool with `PgExecutionProbeSupport.probe(pool, vertx)` (test sources of this module).

---

## Module Dagger Bindings

`WorkflowPostgresqlModule` includes `WorkflowEngineModule`, `LoggingContextModule`, `WorkflowMigrationsModule` (the `workflow` migration declaration) and `DbSchemasModule` (the optional `DbSchemas` binding), and provides:

| Binding | Scope | Description |
|---|---|---|
| `PgWorkflowInstanceRepository`, `PgWorkflowHistoryRepository`, `PgWorkflowDedupRepository`, `PgWorkflowSignalWaitRepository`, `PgBranchTokenRepository`, `PgJoinStateRepository`, `PgTaskStore`, `PgTimerStore`, `PgWorkflowDefinitionRegistryStore`, `PgWorkflowRetentionRepository` | Singleton | Ten explicit providers, each built from `Optional<DbSchemas>` (the two stores in the rows below are provided the same way): placed in the schema mapped to `workflow` when the component supplies `DbSchemas` (a component that installs `DbModule` gets it from `db.schemas.workflow`), unqualified when it does not |
| The six repository SPIs, `TaskStore<SqlClient>`, `TimerStore<SqlClient>` | Singleton | Aliases of the concrete instances above, so a concrete lookup and an SPI lookup return the same instance |
| `PgTaskReservations`, `TaskReservations<SqlClient>` | Singleton | The task reservations, built from the `Pool`, the failure mapper and `Optional<DbSchemas>` like the stores, and bound as the engine's `TaskReservations` SPI |
| `WorkflowTransactionRunner<SqlClient>` | Singleton | The PostgreSQL transaction seam |
| `CommandWakeups` | Singleton | The node's `CommandNotificationListener` (see [Executor wake-up](#executor-wake-up)), built from the optional `Vertx`, the optional `PgConnectOptions` that `DbPostgresqlModule` supplies, the `Pool`, the `Set<WorkflowExecutorObserver>` and the optional `WorkflowExecutorConfig` (its `pollIntervalMs` is the reconnect interval); a graph without `Vertx` or connect options binds a source that never wakes anyone, and its executors poll |
| `PgWorkflowCommandRepository`, `WorkflowCommandRepository<SqlClient>` | Singleton | The command repository (reads, execution lock, queue sequence), built from `Optional<DbSchemas>` like the stores and from the optional `WorkflowRecordingConfig` (default lock timeout 5000 ms) and from the `DurableContextPropagator` that captures the context stored with each recorded command; the engine module builds the `WorkflowExecutionProbe` and the executor from it |
| `WorkflowInstanceHistoryService` | Singleton | `PgWorkflowInstanceHistoryService`, built from the scoped `PgWorkflowHistoryRepository` (paged enriched reads, `entry_version` and the actor and every decision column), the `Pool`, the failure mapper and `Optional<DbSchemas>` (open commands read from `workflow_commands`); it reads from the pool with no lock. The instance view of `query()` maps only the five original columns and the stored `entry_version`, so the enriched columns reach no `query()` client |
| `WorkflowInstanceQueryService`, `WorkflowRetentionService` | Singleton | Services over the same scoped instances (as is the branch query service), so queries, archive and purge follow the placement |
| `Set<MigrationDefinition>` | `@IntoSet` | The `workflow` declaration from `WorkflowMigrationsModule`: location `classpath:db/migration/workflow`, no dependencies |


**Compatibility note.** The twelve concrete store types (the ten above, `PgTaskReservations` and `PgWorkflowCommandRepository`) are provided by explicit `@Provides` methods. A component that installs this module and also provides any of them itself sees a duplicate binding; remove its own provider. The `@Inject` constructors (every store except `PgWorkflowCommandRepository`) remain for components that do not install this module; they leave the SQL unqualified.

---

## Idempotency And Deduplication

Workflow operations require caller-supplied idempotency or dedup keys where duplicate delivery is possible:

| Operation | Scope | Key |
|---|---|---|
| Start | Start scope and definition id | Start idempotency key |
| Signal | Workflow instance | Signal dedup key |
| Signal delivered by correlation key or business key | Contract name, signal name and narrowing scope, across instances | Delivery dedup key |
| Task completion | Task id | Task completion idempotency key; a committed duplicate is looked up without a lock and returns its earlier result before any payload check |
| Task reassignment | Task id | Task reassignment idempotency key |
| Branch dispatch | Workflow and branch identity | Generated dispatch key |

Matching retries resolve as success. Reusing a start or task-command key for a different logical command fails as a conflict; a signal, keyed delivery or dispatch key carries no fingerprint, so reuse is a duplicate on the key alone.

---

## Crash Safety

The engine relies on Postgres transactions, optimistic concurrency, append-only history, and transactional side-effect recording.

Important guarantees:

- A workflow transition and its side-effect records commit or roll back together.
- Waiting workflows resume from the persisted snapshot.
- Signals and task actions are deduplicated.
- Timers are commands of the executor and survive restarts with the command log.
- Outbox relay retries may redeliver messages; workflow signal and task APIs are designed for idempotent callers.

The engine does not depend on in-memory workflow state for correctness.

---

## Lock-Order Requirements

One rule keeps the engine's transactions from deadlocking on an instance's rows: **the instance's execution lock comes
first.** Every transaction that writes an instance, its history or its rows takes the execution lock before it writes
or locks any row of that instance. The rows themselves are not ordered between tables by a second rule.

```
execution lock (instance)  →  the instance's rows, in the order the path that holds the lock takes them
```

The execution lock is an exclusive, transaction-scoped PostgreSQL advisory lock in the two-integer form, derived from the
instance id in a namespace of its own; it never collides with the definition locks, which are single-bigint. Every
transaction that changes an instance takes it first (`PgWorkflowCommandRepository.lockInstance`), so one transaction at a
time changes an instance and appends to its history. The wait applies `workflow.recording.lockTimeoutMs` (default 5000, at
least 1) to that one acquisition and restores the caller's own `lock_timeout` in the same statement, so it never leaks into
the rest of the caller's transaction. A timeout (`55P03`) or a deadlock (`40P01`) fails the call with
`WorkflowPersistenceException` with `retryable()` true, and PostgreSQL rolls the caller's transaction back.
`tryLockInstance` takes the lock without waiting. `nextQueueSequence` allocates from `workflow_command_queues` under the
lock, creating the queue row on first touch (the first value is 1); a rolled-back transaction gives its value back.

How each kind of caller takes it:

| Caller | Execution lock |
|---|---|
| Recording paths: signal, signal by key or business key, task completion, task reassignment, cancel, retry, migrate | waits, up to `lockTimeoutMs`, before any row is written or locked |
| `start` | takes the lock of the instance id it is about to create, which no other caller can hold, before it inserts the instance |
| Executor: claim, defer, fail, and a segment | tries; a busy instance is skipped, never waited for; the command row of the executing command is the first row the segment locks |
| Retention (archive, purge) | tries per candidate instance; a busy instance is skipped |
| Releasing or rescheduling one command after a transient failure | not taken; one statement on the command's own row, which holds nothing else while it waits |

What follows from the rule:

- **Two transactions never wait for each other's rows of one instance.** The one that holds the execution lock is the
  only one that locks them, so the order in which a path locks timers, tasks, branch tokens, join state, the instance row
  and the command rows does not matter between paths. The paths do not agree on it (cancel and the supersede of a race
  join lock timers, then tasks, then branch tokens, then the instance; a join evaluation locks the join state before the
  instance row; a retry that resumes a failed wait locks the instance row before it re-arms the timers), and they need not.
- **A path that locks or writes rows of an instance without holding its execution lock is the defect.** It is the only
  way to deadlock against a firing executor, a concurrent signal or a cancel, and `ExecutionLockCoverageIT` fails for
  it by name for the entry points it lists (not `signalByKey`, `signalByBusinessKey`, the executor or retention).
- **Callers that touch two instances can deadlock.** Two transactions that each hold one instance and wait for the
  other's lock are detected by PostgreSQL; the victim fails with a retryable `WorkflowPersistenceException`. Take the
  instances in one order, or use the public workflow APIs, which touch one instance per call.
- **Definition-level locks are separate.** The pin admission and the lifecycle mutations lock by definition id (a
  different advisory space) and are taken after the execution lock.

Integrator rule: do not write custom transactions that change workflow tables of an instance without holding its
execution lock. Prefer the public workflow APIs or the provided transactional services.

The comments in `V1__create_workflow_tables.sql` that state a lock chain of timers, tasks and instances describe the
order the first release's paths followed; they are not the rule above. The file is not edited, because Flyway validates
its checksum.

---

## Side Effects

`WorkflowPostgresqlModule` runs installed `WorkflowSideEffectRecorder<SqlClient>` bindings during transitions. Recorders are responsible for durable handoff only.

Common side-effect modules:

| Side effect | Module |
|---|---|
| Service dispatch outbox entries | `workflow-services` |
| External workflow events | `workflow-events` |

Missing required recorders fail the transition. Optional event recording may be absent unless the registered workflows require reminders.

---

## Node Roles

Set `workflow.executor.enabled=false` for a node that only records. The adapter then contributes no `workflow-executor` deployment, so the node claims no command, and its startup writes no definition row and needs no workflow class or `vertique-workflow-schema` module; it still starts, signals, completes and reassigns tasks, cancels, migrates, queries (the contract-aware `query(id, contractName)` reads the `contract_name` of the pinned `workflow_definitions` row in its transaction through `PgWorkflowDefinitionRegistryStore.pinnedContract`) and activates, deprecates and retires versions. A node with the default `true` runs the commands any node recorded and requires the schema module's producer at startup.

## Queries And Management

The module exposes query services for workflow instances and branch state. These are read-model APIs for management screens and operational tools.

Instance and task listings filter the stored start scope by `scopeKeys`.
A null set omits the predicate. The store binds one key as a scalar and other sets as a PostgreSQL array
before ordering and pagination. An empty array matches no rows.

`PgTaskStore.findByFilter` serves the task inbox. A `TaskFilter.assignedTo` adds one parenthesized
predicate: `(assignee_type = 'USER' AND
assignee_key = $n) OR (assignee_type = 'ROLE' AND assignee_key = ANY($m)) OR (assignee_type = 'QUEUE'
AND assignee_key = ANY($k))`, leaving out the branch of an empty role or queue set, and `FALSE` for
principals that cannot match an assignment. One statement serves the page, with the usual keyset order
`(updated_at DESC, task_id ASC)`. The assignee kinds and the status are inlined as literals (constants
and an enum name, never caller text), so with `status = OPEN` the planner reads the existing partial
indexes `idx_workflow_tasks_open_by_user`, `_by_role` and `_by_queue` even under a generic prepared
plan. No migration is added: other statuses have no assignee index and are served by the keyset index
and a filter.

Management REST endpoints are intentionally separate from this persistence module. A REST management module can layer on top of the query services and public operation APIs without coupling HTTP concerns into the engine.

---

## Durable Context Propagation Seams

This module implements the workflow-side durable context propagation surfaces for timers, branches, and instance-level fill on carrier rows. The portable half of the base-wins/instance-fill model — the `WorkflowContextBinder` binder-row seam used by signal/cancel/retry/migrate/instance-owned task and timer drives — lives in `vertique-workflow-engine`, documented in `dev.vertique:vertique-workflow-engine`.

**Branch create:** `WorkflowEngine.handleForkNode` (in `vertique-workflow-engine`) captures the current durable context into `workflow_branch_tokens.metadata` under the `"WORKFLOW"` boundary. Metadata is written once and never updated.

**Executor branch drive:** a branch-addressed signal applied by the executor goes through `BranchTransitionEngine.driveExecutorBranchTransitions`, which hands the document it would bind (the explicit-carrier override, else `token.metadata()`, with the instance carrier filling the namespaces it lacks) to the binder's executor entry. That entry strips the identity-snapshot namespace from it and refuses the drive, failing the segment transiently, when a `SecurityContext` or a deferred-execution origin is already bound. The executor never binds an identity; requester drives keep the behavior below.

**Branch drive:** `BranchTransitionEngine.driveBranchTransitions` binds `token.metadata()` at the start of every per-branch drive via `InboundExecutionContextScope.installDurable(metadata, DispatchBoundary.WORKFLOW)`. The bind covers timer-step, signal-step, service-dispatch, and decision step types and closes on `Future.eventually(...)`. The substrate helper wraps the authoritative `DurableContextPropagator.bindFrom(...)` — every registered durable type absent from `token.metadata()` is cleared for the drive's scope so a downstream `mergeCaptured(...)` (e.g. the timer metadata a timer command records) cannot pick up ambient context that did not cross the workflow boundary. After the durable bind, registered `InboundContextInitializer`s run (notably the correlation seeder), so a branch whose metadata carries no encoded `CorrelationContext` still gets one bound for the duration of the drive. Empty metadata still triggers the bind. Production reaches branch-drive on a duplicated context: dispatcher entry points (event bus, Kafka per-record, cron callback, service-method invoker) are all duplicates, and `vertx-sql-client` 5.x preserves the caller's duplicate through `pool.withTransaction(tx -> …)`. `installDurable` propagates the strict `bindFrom` invariant — `IllegalStateException` on a non-duplicated Vert.x context — so tests that call into the engine directly from a JUnit thread must first switch to a duplicate.

`driveBranchTransitions` accepts an additional `@Nullable DurableMetadata effectiveBaseOverride` parameter. When non-`null` — as supplied by a branch-targeted explicit signal carrier — the drive binds that already-merged effective document instead of raw `token.metadata()`. This is the seam every branch-owned drive routes through under the bind-once routing rule: it is never additionally wrapped by the instance-path `WorkflowContextBinder`, so a branch-owned drive is bound exactly once.

**Timer metadata:** a timer recorded by a segment stores the durable context of that drive in `workflow_timers.metadata`, signed for the `workflow-timer` carrier (`WorkflowTimerCarriers` in this module, the same kind and address earlier releases used) and without the identity-snapshot namespace; the timer's command stores no context. The `TIMER` segment that fires the timer binds the metadata as an executor drive, which strips the namespace from metadata written by earlier releases too.

**Metadata immutability:** Once written at fork, `workflow_branch_tokens.metadata` is never overwritten. Every later status change, including terminal failure, carries the original value.

---

## Deadline delivery rollout and operations

A bounded definition sends its call through the outbox as a `SERVICE` row that carries an expiry. Roll it out in this order, and read the limits at the end before relying on it.

### Before activating bounded definitions

1. **Deploy the nodes that handle expiring rows first.** Roll out relays that stamp claim tokens, and maintenance and administration nodes that sweep and settle expiring rows, before any writer sets an expiry. The claim-fence trigger stalls an old relay's claim of an expiring row until lease recovery reaps it, and a current relay then delivers or skips the row. Old maintenance workers do not sweep expiring rows, so a row they leave behind is retired only once a current worker runs.
2. **Apply migrations before upgraded binaries.** See [Flyway Configuration](#flyway-configuration). `V003` adds the expiry and claim columns, the constraints and the claim fence; the constraints validate existing rows under a lock that blocks every read and write of `outbox` until it commits. On a very large outbox, add them `NOT VALID` and validate them first, as the script's header describes.
3. **Confirm readiness.** Check the schema, the outcome consumer wiring, the health of the outbox database's clock and that each target handler declares exactly one `DispatchDeadline`. A row with an expiry and a reply handle whose target lacks the parameter is held as unresolvable and retired by the expiry sweep.
4. **Keep ordinary definitions active.** They are unaffected.

### Fleet cutover

Mixed Workflow writers are unsupported. Before you publish a bounded definition:

1. **Drain** the old executors, recording nodes, maintenance and administration writers.
2. **Use separate database credentials** for the upgraded fleet.
3. **Revoke the legacy writers' grants and terminate their sessions.** Make sure no shared legacy writer can restart.
4. **Expect closed failure.** A missing capability fails registration or processing closed. The engine never reconstructs a deadline from wall time.

### Versions, migration and old attempts

- **Pins and callback maps are kept per scope.** A visit stays on the version it pinned.
- **Retrying a waiting visit** keeps its operation id, expiry and timer.
- **A migration** closes the old wait and timer and invalidates the old handles, so a late reply finds no match.
  - Before the deadline, the migration re-enters the call and admits a fresh operation id.
  - After the deadline, it takes the elapsed edge.
  - An ordinary call that waits for a mapped reply still re-drives its call.
- **Old in-flight attempts can still reach a target.** The target must guard its own effect; see "Guarding a bounded target" in the `vertique-inbox-outbox-services` module reference.

### Rollback

The product has no rollback command. To go back to an older stack:

1. Stop new admissions.
2. Keep compatible readers and recovery running until every pin, actionable row, timer, reply command and redrivable record is resolved or retired.
3. Keep the additive schema and capable workers while any of these remain.

Startup refuses the previous stack while a non-terminal instance is pinned to a version that stack lacks. Nothing stops an early rollback, so check the remaining work yourself. Never downgrade by editing the expiry or claim columns of a row. A privileged writer can still rewrite a whole row, which is why separate credentials matter.

### Redrive

A redriven row with an expiry keeps its expiry and carrier. A row redriven after its expiry is skipped as `EXPIRED`, with no send and no attempt charge.

### Clocks

The bounds use the outbox database's clock.

- Monitor that clock for discontinuities, such as a failover or a backward jump.
- While the clock is unsafe, suspend bounded admissions: stop publishing bounded definitions or stop the admitting nodes.
- Faults outside that monitoring are outside the guarantee.

### Missed notifications

`LISTEN`/`NOTIFY` wake-ups are best-effort. If the relay's listener connection is lost, the relay does not listen again until it restarts. Polling still claims rows whose wake-up was lost, within the poll interval. There is no hard wake-up bound.

### Counting settled skips

The relay's own counters cannot tell you how many bounded rows were skipped without a send. Count them from the stored rows:

```sql
SELECT skip_reason, count(*) AS settled
  FROM outbox
 WHERE expires_at IS NOT NULL
   AND state = 'PUBLISHED'
   AND skip_reason IN ('CLOSED', 'EXPIRED')
   AND published_at >= GREATEST($1, now() - make_interval(days => $3::int))
   AND published_at < $2
 GROUP BY skip_reason
 ORDER BY skip_reason
```

- **`$1`** is the start of the window by settlement time, **`$2`** its end (exclusive), and **`$3`** the published-row retention: the `inboxOutbox.cleanup.publishedRetentionDays` value (default `7`). Bind them as parameters or with `PREPARE`.
- **Query a settled window.** Settlement time is the settling transaction's start, so a settlement still committing can land just inside a window you already counted. Leave a short lag before `$2`.
- **Keep the window narrow.** The published-time index bounds the scan to published rows in the window, of every destination type.
- **Counted:** `CLOSED` and `EXPIRED` skips, including those settled by the expiry sweep.
- **Not counted:** a write that failed or was lost, dead letters, and an authorized preparation failure, which dead-letters with no reason and no send.

Why the native attempt and published counters cannot establish delivery:

- A relay skip is reported like a send, as one successful published attempt.
- A sweep settlement reaches no observer.
- A failed or lost settlement is reported as unrecorded and settled later, so counting reports counts a row twice or not at all.
- A missing skip reason does not prove a send.

Count actual sends at the target, the only place that sees one.

### What is not guaranteed

Admission, attempted delivery and the external effect are separate events. Once a call is in flight, nothing stops it, and an attempt can outlive the expiry. The target decides whether the effect happens.

---

## Upgrade notes

- **The `V1` script comments changed, so its checksum changed.** `V1__create_workflow_tables.sql` creates the same objects as before; only comments were reworded. Flyway checksums the file text, so a database that applied the earlier `V1` fails validation with a checksum mismatch: `MIGRATE` mode stops at startup while `validateOnMigrate` is `true` (the default), and `VALIDATE` mode reports the mismatch. The framework has no repair setting of its own. Run Flyway's `repair` once, before the first node of this version starts, against every history that holds the script, with the same `locations`, schemas and history table the application uses: `flyway_schema_history_workflow` in the schema of the `workflow` instance in the named layout, or `flyway_schema_history` in the single layout. `repair` realigns the recorded checksum with the shipped file and applies no migration. A new database is unaffected.
- **Bounded deadline delivery rolls out in order and has no rollback command.** Follow [Deadline delivery rollout and operations](#deadline-delivery-rollout-and-operations) before you publish a bounded definition, and keep the additive schema and capable workers until all bounded work is resolved.

---

## Invariants & Gotchas

- **Branch columns have no FK to workflow_branch_tokens.** `workflow_tasks` and `workflow_timers` carry nullable `branch_token_id` / `fork_step_id` / `branch_id` columns but no FK constraint to `workflow_branch_tokens`, by design — branch tokens are always written before the tasks and timers that name them. Each of the tasks, timers and branch tokens does carry a `workflow_id` FK to `workflow_instances` with `ON DELETE CASCADE`, so the instance cascade removes all of them.
- **Dispatch dedup lives in the engine, not the recorder.** Branch service-dispatch idempotency is enforced inside the persistence engine before the recorder runs, so the `workflow-services` boundary stays generic.
- **A timer mutation that loses the race reports the loss.** `markFired`, `markCancelled` and `markFailed` are guarded by `status = 'SCHEDULED'`. When the guard matches no row they do not fail: a follow-up read of the timer's status returns `LOST_TO_FIRED`, `LOST_TO_CANCELLED` or `LOST_TO_FAILED` for the terminal status that won (a row that no longer exists counts as `LOST_TO_FIRED`), and the caller decides what the loss means. A winning mutation returns `APPLIED`.
- **Late callbacks are swallowed deliberately.** Task / timer callbacks carrying a `branchTokenId` from a superseded branch are recorded as `BRANCH_LATE_CALLBACK_IGNORED` history entries and return without raising — preventing zombie callbacks from corrupting later state.
- **A task is completed in two transactions.** `taskCompleted` writes the dedup row, the `COMPLETION` command and the `OPEN` to `COMPLETING` reservation under the execution lock; the executor's segment completes the task (`markCompleted`), or rejects the command and reopens the task. A reservation owner is never cleared except by that reopening, and a `COMPLETING` task whose command is lost would refuse every completion and reassignment, so a command repository that settles a `COMPLETION` (an ended instance, a failure disposition) settles the reservation in the same transaction.
- **Signal recording claims the dedup key last.** `signal()` looks up a committed duplicate, reads the instance and the pinned row's declared names without the execution lock, takes the lock, raises the instance's `open_signals` count with one conditional update and only then claims the dedup key and inserts the `SIGNAL` command, so a refusal (cap, undeclared name, ended instance) leaves no dedup row. `cancel()` claims no dedup row: it takes the execution lock, then reads the instance with the non-locking `findById`, because a locking read would invert the order in which timers are locked before instances.
- **Archived rows are filtered by default.** `findFiltered` / `findByFilter` exclude `archived_at IS NOT NULL` rows unless `WorkflowInstanceQuery.includeArchived = true`.
- **Retention tries the execution lock and skips busy instances.** Each archive or purge batch is one transaction. It picks its candidates (an unarchived instance of the status past the cutoff, or an archived one past the purge cutoff; `FAILED` is a status like the others, so `archiveFailedBefore` archives failed instances, including a `PENDING` instance whose start was dead-lettered) and claims each candidate with `pg_try_advisory_xact_lock` on its execution lock (the same two integers as the executors, derived in SQL from the instance id) without waiting; the candidate rows themselves take no row lock. An instance whose lock is held is skipped and removed by a later run; it still counts against the batch limit. A second statement then reads eligibility again, with a snapshot taken after the locks were won: an instance that is no longer eligible, or that has any `PENDING`, `DEFERRED` or `CLAIMED` command, is left alone. A `RETRY` recorded on an archive-eligible failed instance therefore keeps it until the retry has run. Archiving deletes nothing; the commands, queue row and history of a purged instance go with it (foreign-key cascade) under the lock.
- **Archive and purge do not share a clock.** `archiveBefore` stamps `archived_at` from the *database* clock, while `purgeArchivedBefore` compares it against the cutoff *you* supply. Since your application drives the sweep cadence, a purge issued immediately after an archive with a cutoff read from your own clock may skip rows it just archived, whenever the database clock is running ahead. Use a cutoff meaningfully in the past — real retention horizons of hours or days make this invisible.
- **Keep `workflow_commands` statistics fresh.** The executor's peek and claim checks depend on the planner choosing `idx_workflow_commands_active_by_workflow` for the per-instance blocking probe. The table turns over quickly, and PostgreSQL's default re-analyze trigger (about 10% of the rows changed) can leave statistics stale after a burst of commands. With stale statistics the planner can choose `idx_workflow_commands_active_available_at` for that probe instead, and a peek over many queued signals then takes seconds rather than milliseconds (15.8 s against 15 ms in a measured case of 128 in-flight heads with 100 signals queued behind each). The module does not set this for you; it belongs to the database operator. Lower the table's analyze trigger, for example `ALTER TABLE <schema>.workflow_commands SET (autovacuum_analyze_scale_factor = 0.01, autovacuum_analyze_threshold = 500)`, and run `ANALYZE <schema>.workflow_commands` after a bulk load or an import of commands. Tune the values to your table size and write rate; they are a starting point, not a measured recommendation.

---

## Dependencies

- **workflow-engine** - portable orchestration runtime: `WorkflowEngine`, the 8 internal repository SPIs (including `TaskReservations`), `WorkflowTransactionRunner`, `RecorderRouter`, `WorkflowReminderComposeValidator`, `WorkflowEngineModule`. This module includes `WorkflowEngineModule`.
- **workflow-core** - public workflow APIs, plans, tasks, timers, and side-effect SPIs.
- **db-postgresql** - Postgres pool, `PgDbExceptionMapper`, `PgSqlRepository` base, and `PgTableNames`, which qualifies every table reference.
- **db-core** - `DbSchemas`, `DbSchemasModule` and `MigrationDefinition` (through db-postgresql).
- **db-flyway** - `FlywayMigrationRunner` applies the packaged migration. Declared as a dependency, but no type of this module references Flyway, so the application supplies and wires the runner.
- **context** - `DurableContextPropagator`, which the command repository uses to capture the durable context stored with each recorded command.
- **logging** - `LoggingContextModule`, included by `WorkflowPostgresqlModule`.
- **vertx-pg-client** - PostgreSQL pool and connect options; it brings the Vert.x SQL client connection and transaction types.
- **jackson-databind** - workflow state and history payload serialization.
