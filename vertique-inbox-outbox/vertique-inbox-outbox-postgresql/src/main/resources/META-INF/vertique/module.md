<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Inbox/Outbox PostgreSQL Module

> **Status:** Stable
> **Package:** `dev.vertique.inboxoutbox.postgresql`
> **Artifact:** `vertique-inbox-outbox-postgresql`
> **Depends on:** `dev.vertique:vertique-inbox-outbox-core`, `dev.vertique:vertique-db-postgresql`
> (which brings `dev.vertique:vertique-db-core` for `DbSchemas` and `MigrationDefinition`),
> `dev.vertique:vertique-core`, `dev.vertique:vertique-context`, `dev.vertique:vertique-security-core`
> (the `SecurityContextSnapshot` of listener reports), `dev.vertique:vertique-deploy`,
> `dev.vertique:vertique-logging`, `dev.vertique:vertique-services`, `dev.vertique:vertique-job-cron`
> (the maintenance cron jobs). `dev.vertique:vertique-db-flyway` is test-scope here; the application
> supplies the migration runner.

PostgreSQL persistence and relay engine for Transactional Messaging. Provides `DefaultInboxService` and `DefaultOutboxService` (the only implementations of the core write APIs), `PgInboxOutboxRepository` (claim/lease queries, stale recovery), `OutboxRelay` (relay verticle with POLLING and LISTEN_NOTIFY strategies), `PgOutboxQueryService` and `PgOutboxOperations` (the store implementations of the core `OutboxQueryService` and `OutboxOperations`), and the Flyway migration that creates the `inbox` and `outbox` tables. `InboxOutboxMigrationsModule` declares those migrations as the `inbox-outbox` migration instance for named Flyway instances, and the optional `db.schemas.inbox-outbox` setting places both tables in one schema for the migrations and the repository.

---

## Key Classes

### `PgInboxOutboxRepository`

PostgreSQL repository that owns the inbox and outbox SQL: inserts, claim queries, state transitions, lease recovery and retention cleanup. The table DDL and the `LISTEN/NOTIFY` trigger belong to the packaged migration (see [Database Schema](#database-schema)), and the `LISTEN` connection belongs to `OutboxRelay`. Extends `PgSqlRepository`.

**Constructors:**

```java
@Inject
public PgInboxOutboxRepository(Pool pool, PgDbExceptionMapper exceptionMapper)

public PgInboxOutboxRepository(Pool pool, PgDbExceptionMapper exceptionMapper, DbSchemas schemas)
```

The two-argument constructor leaves every table unqualified, so `inbox` and `outbox` resolve through the connection's default schema. The three-argument constructor qualifies every inbox and outbox table reference, in every statement, with the schema that `schemas` maps to `inbox-outbox`; with no `inbox-outbox` entry its SQL is the same as the two-argument constructor's. Statements are built once at construction. The mapping is validated then: a schema that is not a single valid PostgreSQL identifier (or is reserved by PostgreSQL) throws `IllegalArgumentException` before any query runs (see `PgTableNames` in `dev.vertique:vertique-db-postgresql`). Column qualifiers inside the SQL, such as `outbox.id`, name the table within the statement and are never schema-qualified. SQL in this document is shown with unqualified table names.

Mapped or not, `tryInsert` and `insert` run on the `SqlClient` the caller passes, so the inbox or outbox row commits or rolls back with the application's own writes.

**Inbox operations:**
- `tryInsert(String messageId, String source, SqlClient tx)` — inserts the inbox row in the caller's transaction; returns `true` for new messages, `false` when the `(messageId, source)` pair was already recorded
- `cleanup(int retentionDays, int batchSize)` — batch-deletes inbox rows older than the retention threshold, together with any recorded `result_id`

The statements that write and read `inbox.result_id` are package-private and used only by `DefaultInboxService`. They address the same, possibly schema-qualified, `inbox` table.

**Outbox operations.** Every `mark*` method is fenced by the row id, the `PROCESSING` state, the `claimed_by` owner
and the claim token of the claim the caller holds, and returns `Future<Boolean>`: `false` means this claim is no
longer the row's current one, so a callback of an earlier claim, even one of the same node, cannot settle a row that
was reclaimed and claimed again. Every settlement ends the token.
- `insert(OutboxEntry entry, OutboxMetadata metadata, UUID carrierId, SqlClient tx)` — inserts the outbox row in the caller's transaction and returns an `OutboxAdmission` naming it. An entry that carries `expiresAt` or `timeToLive` takes the guarded write described under [Expiring entries](#expiring-entries). The row's `scope_key` is `entry.scopeKey()`, stored as given
- `insertBefore(OutboxEntry entry, OutboxMetadata metadata, UUID carrierId, Instant deadline, long budgetMillis, SqlClient tx)` — the guarded write of the reserved `WF_DEADLINE_V1` type, in the caller's transaction (see [`DefaultOutboxService`](#defaultoutboxservice)); returns the written row's id and times, or empty when the deadline had passed
- `claimBatch(int batchSize, String claimedBy, RelayCapabilities capabilities)` — short transaction: selects eligible `PENDING` rows with `FOR UPDATE SKIP LOCKED`, marks them `PROCESSING` and stamps a fresh `claim_token` on each; the token and the row's `expires_at` come back in `OutboxRecord.claimToken()` and `expiresAt()`
- `markPublished(long entryId, String claimedBy, UUID token)` — transitions the claimed row to `PUBLISHED`
- `checkClaim(long entryId, String claimedBy, UUID token)` — one statement, no row lock: `LOST` unless the row is `PROCESSING`, owned by `claimedBy` and holds `token`; otherwise `EXPIRED` when the row has an expiry at or before `clock_timestamp()` read in that same statement; otherwise `CURRENT`
- `markSkipped(long entryId, String claimedBy, UUID token, SkipReason reason)` — settles a claimed row of any destination type as `PUBLISHED` with `skip_reason` (`CLOSED` or `EXPIRED`), keeping the attempt count and clearing `last_error` and `error_type`; the claim is released like an ordinary terminal row (the token ends, `claimed_by` and `claimed_at` stay); `false` means the claim was no longer current
- `markRetry(long entryId, String claimedBy, UUID token, int newAttempt, Instant availableAt, String lastError, String errorType)` — transitions the claimed row back to `PENDING` with the incremented attempt and backoff
- `markDeadLetter(long entryId, String claimedBy, UUID token, String lastError, String errorType)` — transitions the claimed row to `DEAD_LETTER`
- `markUnresolvable(long entryId, String claimedBy, UUID token, Duration delay)` — returns the claimed row to `PENDING` after the delay without incrementing attempt (the `unresolvable` outcome)

The settlements without a token no longer exist. An ordinary row that reaches `PUBLISHED` or `DEAD_LETTER` keeps its
`claimed_by` and `claimed_at`; a retry, a deferral and every settlement of a reserved row clear them. All of them clear
`claim_token`.
- `reclaimStale(Duration leaseTimeout)` — returns stale `PROCESSING` rows to `PENDING` without incrementing attempt; deliberately unguarded, because its job is to take rows from nodes that are gone
- `sweepExpired(int batchSize)` settles a batch of expired pending rows of any destination type as `PUBLISHED` with `skip_reason = EXPIRED`, earliest expiry first. The returned count excludes malformed `WF_DEADLINE_V1` rows moved to dead letter.
- `cleanupPublished(int retentionDays, int batchSize)` — batch-deletes `PUBLISHED` rows past retention
- `cleanupDeadLetter(int retentionDays, int batchSize)` — batch-deletes `DEAD_LETTER` rows past retention; candidates are locked with `FOR UPDATE SKIP LOCKED` and the delete re-checks state and age, so a row an operator is retrying is skipped or kept
- `cleanupDiscarded(int retentionDays, int batchSize)` — the same for `DISCARDED` rows, aged from the moment they were discarded

**Claim eligibility filter (applied in SQL):**
- `state = 'PENDING'`
- `available_at <= NOW()`
- `scheduled_at IS NULL OR scheduled_at <= NOW()`
- Dynamic destination-eligibility disjunction built from `RelayCapabilities.byType()` — see below.

**Dynamic destination-eligibility disjunction:** `claimBatch` builds the capability filter at call time from `RelayCapabilities.byType()` (a `Map<DestinationType, ClaimScope>`). Each registered scope contributes one SQL predicate:

| Scope | SQL predicate contributed |
|-------|--------------------------|
| `ClaimScope.All` | `(o.destination_type = $n)` |
| `ClaimScope.Destinations` (non-empty snapshot) | `(o.destination_type = $n AND o.destination = ANY($m))` |
| `ClaimScope.Destinations` (empty snapshot) | _(no predicate — claims nothing for that type)_ |
| No registered scopes, or all Destinations scopes yielded empty sets | `FALSE` — zero rows claimed |

All capability filter type ids and target values are bound as prepared-statement parameters (`$n` / `ANY($m)`) — never concatenated into the SQL string. The fixed prefix binds `$1` (batchSize) and `$2` (claimedBy); dynamic parameters start at `$3`. The `Destinations` supplier is evaluated once per claim cycle; validation rules are enforced by `buildClaimEligibility` (see `ClaimScopeException` section below).

The read path uses `DestinationType.of(...)` (lenient factory) when mapping rows from the database — an unrecognised but well-formed `destination_type` value maps cleanly rather than throwing.

**Aggregate ordering:** A row waits for every earlier `PENDING` or `PROCESSING` row of the same aggregate, except that two rows carrying reply control in delivery metadata do not block each other. Thus reply rows run together, but wait behind earlier rows without a reply handle, and later rows without a reply handle wait for all earlier reply rows. Different aggregates and null aggregates may proceed concurrently. Availability and destination eligibility do not remove a blocker.

**Sharp edge — unregistered destination types:** An ordinary destination type with no registered handler or scope stays `PENDING` indefinitely. Maintenance settles an expired pending row of any destination type independently of its handler. Because of the per-aggregate head-of-line subquery, an unclaimable row without a reply handle blocks younger claimable siblings of the same aggregate until that type's handler and claim scope are registered. An unclaimable reply row blocks younger rows without a reply handle, but not younger reply rows. This is intentional ordering behavior, not a bug.

**Scope:** `insert` writes `OutboxEntry.scopeKey()` to `outbox.scope_key`, and every read maps it to `OutboxRecord.scopeKey()`, including the rows `claimBatch` returns after a retry or a stale-lease reclaim. The claim predicate, the claim ordering, the lease recovery and the retention cleanup do not read it, so a relay claims rows of every scope. The head-of-line ordering above keys on `aggregate_id` alone and is therefore global across scopes: two scopes that reuse an `aggregateId` order against each other. Keep aggregate ids unique across scopes, for example `<scope>:<id>`.

### `DefaultInboxService`

Default `InboxService` implementation backed by `PgInboxOutboxRepository`. It supports all four `processOnce` overloads; the API contract, including transaction ownership and identifier rules, is documented in `dev.vertique:vertique-inbox-outbox-core`.

| Call | Inbox data statements, new message | Inbox data statements, duplicate |
|------|------------------------------------|----------------------------------|
| Without `referenceId` | Claim `INSERT` | Claim `INSERT` |
| With `referenceId` | Claim `INSERT`, then `UPDATE` of `result_id` | Claim `INSERT`, then `SELECT` of `result_id` |

The managed and reference overloads reject a message ID, source or result ID that cannot be stored
unchanged in `VARCHAR(255)`. This includes excess trailing spaces. These failures are nonretryable
`InboxOutboxPersistenceException`s. A null or empty extracted ID fails with `IllegalStateException`.

The overloads without a client open their transaction on the injected `Pool`. At READ COMMITTED a duplicate that waited for a concurrent winner reads the identifier the winner committed; stronger isolation levels can fail with a serialization error instead, and the caller decides whether to repeat the whole transaction.

```java
pool.withTransaction(tx ->
    inboxService.processOnce("msg-abc-123", "payments", tx, () ->
        orderRepository.markPaid(orderId, tx)
    )
);
```

### `DefaultOutboxService`

Default `OutboxService` implementation backed by `PgInboxOutboxRepository`. Inserts the outbox row in the caller's transaction and returns an `OutboxAdmission` naming it.

```java
outboxService.publish(tx, OutboxEntry.builder()
    .aggregateType("Order")
    .aggregateId(orderId)
    .eventType("order.confirmed")
    .destinationType(DestinationType.KAFKA)
    .destination("orders")
    .payload(event)
    .build())
    .onSuccess(id -> log.info("Outbox entry {} recorded", id));
```

**Scope selection.** The entry names its scope with `OutboxEntry.builder().scopeKey("acme")`; omitting it stores `default`. `publish` validates the key as a core `ScopeKey` before it writes anything: a `null` key (an explicit `scopeKey(null)`) and an invalid one (blank, longer than 255 code points, containing a control character, an unpaired surrogate or a format character, or starting or ending with whitespace) return a failed future with an `IllegalArgumentException` whose message does not repeat the key, and nothing is inserted. The ambient `ScopeContext` never selects the row's scope; it is captured into `metadata.context` like any other durable context.

The scope is a label, not authorization. Nothing checks the caller's right to a scope at publish, by id, or under a service principal. Row scope and `ScopeContext` are independent, so a handler that partitions data chooses one source, compares the other when both are present, fails on a mismatch, and authorizes access itself. Inbox deduplication is not scoped: `inbox` rows key on `(message_id, source)` only.

A custom `OutboxRepository` must persist `scopeKey` with the row and return it on every read; a store that drops it returns rows that read `default`.

**Reserved type.** `publish` refuses an entry of destination type `WF_DEADLINE_V1` with an `IllegalArgumentException` and inserts nothing. A plain `INSERT` of that type that carries no timing or reply control, through `PgInboxOutboxRepository.insert` or SQL, is refused by the table (see [Database Schema](#database-schema)) and fails the statement, which aborts the caller's transaction. The constraints check the shape and timing consistency of the row only. Only `publishBefore` guarantees admission timing. The table cannot tell how a row was admitted.

The reply handle must have the form `instanceId:waitId`. Both UUIDs must use canonical lowercase text.
The wait UUID must be version 4 with the RFC variant. Before any database write, `publishBefore`
rejects a malformed handle with an `IllegalArgumentException` that omits the handle.
Raw SQL can still store a malformed nonblank handle. The delivery decoder quarantines that row as invalid control.

**Guarded write (`publishBefore`).** The existing Dagger binding for `OutboxService` supplies
the package-private `DefaultOutboxService`, which also implements the internal `DeadlineOutbox`
capability. There is no separate `DeadlineOutbox` binding. The service validates the entry,
deadline and budget before database access and prepares the carrier and context as for `publish`.

The repository uses the caller's connection throughout admission.

1. Open a savepoint and acquire `ROW EXCLUSIVE` on the outbox table. Ordinary inserts use
   the same lock mode, so unrelated writers can proceed.
2. Run a conditional `INSERT ... SELECT` using one materialized `clock_timestamp()` reading.
   Insert only before the deadline. The row stays private while the insert waits on an index or trigger.
3. After the insert returns, check the row id, carrier, reserved type, pending state and cutoff.
   Use one fresh materialized reading in a conditional `UPDATE`. Only a reading strictly before
   the cutoff can set `admitted_at` and `available_at` to that reading and recompute `expires_at`.
   The insert trigger queues one notification. The update queues none.
4. If either check reaches the deadline, roll back to the savepoint and release it. This cancels
   the row and notification together. Otherwise release the savepoint and return the stored times.
   The surrounding transaction still controls commit.

The repository compares the remaining microseconds with the budget before adding any interval.
It uses hours, minutes and seconds to avoid time-zone-dependent day arithmetic. Java checks
the stored expiry against the exact earlier of admission plus budget and the cutoff.

A missing or backwards clock reading, missing or mismatched row, unexpected write count,
incorrect stored times or database failure fails the future. Roll back the enclosing work.
The admission guarantee assumes no application triggers on the finalizing update.
Commit can finish after the cutoff, so delivery requires its own permission check.

### Expiring entries

`DefaultOutboxService.publish` validates the entry and prepares the carrier and context as for any entry. For an entry
with `expiresAt`, `timeToLive` or both it refuses, before any database work, a `timeToLive` that is not positive, an
`expiresAt` outside the years 0001 to 9999 UTC, a `scheduledAt` at or after `expiresAt` and the reserved type.
`PgInboxOutboxRepository.insert` then writes the row inside a savepoint of its own, with the lock an ordinary insert
takes: a provisional insert that always writes the row, then one conditional update of the same private row from a fresh
database clock reading A taken after every wait of the insert. Before the effective expiry the row stays pending with
`expires_at` set and `available_at` the latest of A, the entry's `availableAt` and `scheduled_at`, and the result is
`Admitted(id, A, expiry)`. At or after it the same update settles the row as `PUBLISHED` with `skip_reason = EXPIRED`,
`published_at = A` and no attempt, and the result is `Expired(id, A, expiry)`; no relay can claim it. A `scheduled_at`
at or after the end of a `timeToLive` fails the future with an `IllegalArgumentException` and the savepoint removes the
row. `admitted_at` and `deadline_at` stay `NULL` on such a row. Java checks the stored times against the exact earlier of
the absolute expiry and the admission time plus the lifetime, and any other result fails the future. A database error
is never reported as `Expired`.

**Transaction.** Given a `Pool`, an entry with expiry is written in a transaction of its own (`Pool.withTransaction`),
which gives no atomicity with your business data; an ordinary entry on a `Pool` is inserted as before. Any other client
is treated as the caller's transaction and is never begun or committed by the write. On a connection with no open
transaction the savepoint fails: an entry with expiry fails with `InboxOutboxPersistenceException` and writes nothing,
while an ordinary entry is inserted with autocommit.

**Result check.** For an entry with expiry the service fails the future with an `IllegalStateException` when the
repository returns `Admitted` with a null expiry or one later than the entry's own `expiresAt`, or `Expired` with a
null expiry.

**Notification.** The insert still fires its wake-up notification on commit, so a relay may wake and find nothing to
claim for a row expired at the write. No publish observer is notified for such a row.

**The in-tree relay and expiring rows.** The relay stamps a claim token on every claim, so the claim fence described
under [Database Schema](#database-schema) lets it claim an expiring row of any type; the fence still stops a relay of
an earlier release, which stamps no token. The relay refuses a claimed record that carries no token: it calls no
handler, notifies no observer, writes nothing, releases the entry's slot at once and logs one `ERROR` that names only
the repository class. The row stays `PROCESSING` until stale-lease recovery returns it without an attempt.

**The delivery gate.** An expiring row is never sent without a check. Before it calls a handler or builds an envelope,
the relay runs one gate for every claimed row that has an expiry or a reply handle (a row of `WF_DEADLINE_V1` keeps its
own path and bypasses the gate; a row with neither is delivered as before). The relay also projects the row's expiry into
the `expiresAt` component of the relay control handed to the handler. The gate:

1. A row with a reply handle first needs an outcome consumer. With none bound the row is deferred unsent, with the same
   60-second backoff and the same `UNRESOLVABLE` notice as before (a row with expiry is then retired by the sweep at
   its expiry). Otherwise the relay calls the consumer's `awaits(handle)`, one unlocked read; `false` skips the row as
   `CLOSED`.
2. The relay then calls `checkClaim`. A lost claim writes nothing and notifies nobody; an expired row is skipped as
   `EXPIRED`; a current claim sends the row through its handler.

A skip is `markSkipped`: `PUBLISHED` with the reason, no attempt charged, no outcome reported, handler never called.
Observers are told once, after the skip has committed, with outcome `SUCCESS`, disposition `PUBLISHED` and the reason
in `skipReason`; `dispositionRecorded` is `false` when the skip call failed, and a skip that updates no row (the claim
was lost) notifies nobody. A published row with a skip reason means the entry is settled, not that it was delivered.

A check that throws, fails its future or answers nothing (from the consumer or the repository) grants no permission, and
a claimed record that cannot be read at all runs the gate too, so it fails the same way:
nothing is sent and the row is charged one retryable attempt with ordinary backoff, `last_error` the fixed text
`Delivery permission check failed` and `error_type` the class name of the cause, never the cause's message, a handle, a
wait id or an operation id. A check that answers nothing is recorded as an `IllegalStateException`. On the last attempt
the row dead-letters like any exhausted retryable failure, and no outcome is reported to the consumer. The entry's slot
is held through the gate and released exactly once. The gate's wait (the consumer's read and the claim check) is part
of the in-flight attempt: a send answered after a stop still calls the handler, as other in-flight attempts are not
interrupted. The settlement of a gated row is written even if the envelope for the observers cannot be built; in that
case nobody is notified. The consumer stays optional: a stack without the services module
binds none, and the relay then defers reply rows.

**Counting skips.** The relay's counters cannot show how many rows were skipped without a send, because a skip is
reported as one successful published attempt. To count them, read the committed rows: the query below counts settled
expiring rows by their skip reason for a half-open window of the settlement time (`$1` start, `$2` end, exclusive) and
within the retention of published rows (`$3` days), whatever their destination type.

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

### Deadline claims and recovery

The reserved destination `WF_DEADLINE_V1` uses normal notification, polling, capacity
and aggregate ordering. Every claim of every row gets a new UUID in `claim_token`. Every worker
write, including release on shutdown, requires the current processing row, owner and
token. A previous callback from the same node cannot settle a new claim.

For a new attempt, lock the workflow instance first and check the exact unanswered wait.
Then call `DeadlineClaim.check` in the same transaction. It locks the outbox row, checks
the current identity and control, and uses fresh database time after the lock wait.
Only a committed `SEND` permits immediate service I/O outside the transaction.
A lost claim makes no write. A skip records `CLOSED` or `EXPIRED` in `skip_reason` and
sets `PUBLISHED` without incrementing the attempt. A failed settlement leaves recovery
to the lease mechanism.

Each stale-lease recovery pass also examines up to one relay batch of expired pending
rows of any destination type in expiry and id order. It skips locked rows and rechecks expiry under lock.
This runs even without a matching handler or a free relay slot, including for rows with
future availability. A live processing row stays with its owner.

The decoder requires a canonical reply handle with a version-4 wait id.
Invalid delivery control isolates the row in `DEAD_LETTER` with `INVALID_CONTROL`.
Retry validates the locked row again, including after discard. Invalid control raises
`ValidationException("Invalid outbox delivery control")` without a write or notification.
Restore only the original authoritative values. If those are unavailable, discard the row.
Retry never renews the carrier or the deadline. A repaired but expired row can only be skipped.
The relay stores fixed failure text for deadline rows to keep handler error details private.

### `OutboxRelay`

Vert.x `AbstractVerticle` that polls the repository and dispatches claimed rows to registered `OutboxDestinationHandler` instances. Deployed in `SERVICES` phase at priority 100.

**Capability derivation:** `OutboxRelay.deriveCapabilities(handlerMap)` builds the `RelayCapabilities` passed to every `claimBatch` call. It iterates the deduped handler map (produced by `buildHandlerMap`), calls `OutboxDestinationHandler.claimScope()` on each handler, and collects the results into a `RelayCapabilities` keyed by the same `DestinationType` the dispatch path uses for handler lookup. Fails fast at startup with a `NullPointerException` (naming the offending destination type) if any handler returns `null` from `claimScope()`. `TransactionalMessagingPostgresqlModule` no longer injects `@ServiceTargetIds`- or `@DelayedJobTargetIds`-qualified `Set<String>` bindings — capability sourcing lives entirely in the handlers.

**Relay strategies:**

| Strategy | Description |
|----------|-------------|
| `POLLING` | Fixed-interval timer fires `claimBatch()` on every cycle |
| `LISTEN_NOTIFY` | PostgreSQL `LISTEN` on `transactional_outbox_channel` triggers immediate claim; periodic polling acts as a safety net for missed notifications or reconnects |

When `LISTEN_NOTIFY` is configured but the notification channel is unavailable or disconnected, the relay falls back transparently to polling-only mode. No manual intervention required.

**Ordinary relay cycle.** The reserved handler follows the [deadline claim rules](#deadline-claims-and-recovery)
and receives the claim separately through `publishClaimed`. A thrown exception, failed future or
missing result there defers without an attempt charge. The following steps apply to ordinary handlers.

1. `claimBatch()` — short transaction selects and marks `PROCESSING` rows.
2. A claimed row with an expiry or a reply handle passes the delivery gate (see [Expiring entries](#expiring-entries)) first and is sent only on a current claim. For each row that is sent, build `OutboxEnvelope` before the handler lookup, so a row whose destination type has no handler has an envelope too — application `headers` (app-only), durable context in `metadata.context`, and relay control projected into `metadata.delivery.outbox` from the row columns (no framework keys merged into `headers`).
3. Call `OutboxDestinationHandler.publish(envelope)` — outside the claim transaction.
4. On success: `markPublished()`, under the claim token.
5. On retryable failure: `markRetry()` with incremented attempt and backoff-computed `availableAt`.
6. On permanent failure or exhausted attempts: `markDeadLetter()`.
7. On `unresolvable`: `markUnresolvable()` with a 60-second delay; attempt count unchanged.
8. A failed future from `publish()` is treated as retryable.
9. A handler that throws synchronously from `publish()` — an exception, an `AssertionError` or a `LinkageError` — returns `null` instead of a future, or completes its future with `null` is treated as retryable too: it costs that one entry an attempt, the rest of the claimed batch is still delivered, and polling continues.
10. When the `mark*` call of steps 4–7 has settled — succeeded, failed, or thrown — every registered `OutboxPublishObserver` (see `dev.vertique:vertique-inbox-outbox-core`) is notified once with the attempt's facts and the envelope from step 2. The callback runs on the relay's context: when the `mark*` call settles on another context or thread, the relay hops back to its own context before it notifies. `dispositionRecorded` is `true` only when the `mark*` call returned `true`.
11. A row the gate skips (step 2) is not an attempt: the observers are notified once with the skip reason when `markSkipped` has settled, as described under the gate.
12. When a claim has completed, every registered observer is also told through `onClaimCompleted` how long the claim took and how many entries it returned, on the relay's context, after the entries are dispatched. A claim that failed is not reported.

**Draining a backlog.** A claim that returns as many rows as the relay had free slots is followed by another almost at once, and so is a freed slot after a cycle that found more work than it could take: with every slot busy the relay claims nothing and waits, and the next slot to free asks for the pass. A cycle that comes back short or empty keeps the interval pacing and its backoff. A `NOTIFY` that arrives while a claim is in flight does not start a second claim; it makes that claim be followed by a pass. There is one claim in flight per relay instance, so the rate at which one instance drains is bounded by `batchSize` and handler latency, not by `pollingIntervalMs`.

The relay releases the entry's in-flight slot and schedules the next poll as soon as the `mark*` call has been made; only the observer notification waits for it to settle. A `mark*` call or a backoff computation that throws is handled as a failed `mark*` call: the slot is released, polling continues, and observers are notified with `dispositionRecorded` `false`. A claimed entry without a token is refused before the envelope is built. If building the envelope throws, the slot is released, the row stays claimed until stale-lease recovery, and — with no envelope and no attempt — observers are not notified. Every poll cycle schedules the next one whatever happens in it: a `claimBatch` that throws, returns `null` or completes with a `null` list (handled as an empty batch) leaves the loop running. A handler that throws a `StackOverflowError` from `publish` is a failed attempt like any other handler throw; any other `VirtualMachineError` propagates after the slot has been released and the next poll scheduled.

**`ClaimScopeException` (package-private, extends `InboxOutboxConfigurationException`):** When a `ClaimScope.Destinations` supplier misbehaves during `buildClaimEligibility`, the WHOLE claim cycle is aborted with a `ClaimScopeException`. The returned future is failed with zero rows claimed. Failure conditions:

| Condition | Reason in exception message |
|-----------|-----------------------------|
| Supplier — or its returned set (`size()`/`iterator()`/`toArray()`) — throws | `"supplier or its result failed"` |
| Supplier returns `null` | `"produced a null target set"` |
| Any element is `null` or blank | `"contains a null or blank element"` |
| Any element exceeds 255 characters | `"element exceeds maximum length of 255"` |
| More than 10,000 elements | `"target set exceeds limit of 10000"` |

The exception message names only the destination TYPE and reason category — never the offending target value — and carries no cause, so the relay's full-throwable failure log cannot leak target ids into observability pipelines. `ClaimScopeException` is not routed through `PgDbExceptionMapper`; callers can distinguish a misconfigured handler from a transient database error.

**`PgInboxOutboxExceptionMapper` (stage-2, package-private):** `DefaultOutboxService.publish` and `DefaultInboxService.processOnce` wrap any `DataAccessException` that escapes the repository, and `processOnce` also a failure to acquire, begin or commit a transaction it owns, into `InboxOutboxPersistenceException` (via `PgInboxOutboxExceptionMapper.translate`), so these public APIs never expose raw `DataAccessException` to callers. The `retryable()` signal on `InboxOutboxPersistenceException` is `true` for transient and locking failures (deadlock, optimistic/pessimistic lock) and `false` for all other data-access failures. In `processOnce`, the wrapping `recover` is chained on the `tryInsert` future **before** the `.compose` that runs the caller's `work` supplier — so a failure from `work` or from a reference extractor propagates unwrapped; the same placement is used for the `result_id` update and read. `OutboxMaintenanceException` (an INTERNAL seam, raised by the maintenance service for cleanup failures) extends `InboxOutboxTechnicalException` directly and is not processed by `PgInboxOutboxExceptionMapper`.

**Stale lease recovery:** A background cron job calls `reclaimStale(leaseTimeout)` to return rows stuck in `PROCESSING` beyond `leaseTimeoutMs`. Multiple relay nodes may share the same database safely.

**Per-publish metadata model:**
- Application `headers` are stored and relayed as-is — application/transport headers only; no framework keys are merged in.
- Headers are stored in the `headers` column as one JSON object with a text value per key (`NULL` when the entry has no headers). A JSON object has unique keys and JSONB does not keep key order, so headers come back from storage in no guaranteed order.
- `OutboxService.publish` rejects headers that cannot be delivered before it inserts anything: a `null` key, a `null` value, or a key with the reserved `vertique-` prefix fails the returned future with an `IllegalArgumentException` that names the key (never the value; control characters in the key are replaced by `_` and the key is cut to 128 characters, here and in the relay's WARN for a dropped header), so the caller's transaction can still roll back. A `null` header map means no headers.
- When a stored header value is JSON `null` (a row written without `OutboxService.publish`), that header is dropped on read — it does not become the text `"null"` — so the relay logs one WARN with the entry id and the header key, and delivers the rest.
- Durable propagation context bound at publish is captured into `metadata.context` and, at the Kafka boundary, projected to reserved `vertique-<namespace>` headers (e.g. `vertique-correlation`).
- Relay control (message id, `eventType`, `aggregateType`, `aggregateId`) is exposed at relay time via `metadata.delivery.outbox` (projected from the row columns) — it is **not** merged into `headers` and is internal to the relay. `aggregateId` is still used as the Kafka message key.

**Shutdown:** On `stop()`, the poll timer and LISTEN connection are closed. In-flight publish calls complete independently. A claim that is still in flight when the relay stops delivers nothing: the entries it returns go back to `PENDING`, available at once and with their attempt count unchanged, so the next relay (or another node) takes them. If that release fails, stale lease recovery resets the entries.

### `PgOutboxQueryService` and `PgOutboxOperations`

The store implementations of the core `OutboxQueryService` and `OutboxOperations`; the API, its rules and its failure types are documented in `dev.vertique:vertique-inbox-outbox-core`. The module binds both, and `OutboxQueryConfig` (`inboxOutbox.query.maxPayloadBytes`; a value outside 1 to 16777216 fails with `InboxOutboxConfigurationException`), through `TransactionalMessagingPostgresqlModule`. A binding exposes no endpoint: an administration adapter has to be installed to use it.

| Behaviour | What the implementation does |
|-----------|------------------------------|
| Schema placement | At construction the services qualify `outbox` using the same `inbox-outbox` schema mapping as `PgInboxOutboxRepository`. Each list call adds its filters to the qualified summary SELECT before paging. |
| Listing | One keyset-paged select through the shared `pagedQuery` of `vertique-db`, ordered by `updated_at` or `created_at` and then `id`. The state filter is written as a literal from the `OutboxEntryState` constants (never from caller text) so the partial indexes match; every other filter is a bound parameter. It selects no payload, headers or metadata, and returns `scope_key` as a label. A `PENDING` or `PROCESSING` listing has no index for its sort and reads every entry in the state (see the core reference for a measurement). Finite grants in `visibleTo` add `scope_key = ANY($n)` with one bound text array before paging. Empty grants add `FALSE`. All or omitted grants add no scope predicate or binding. No dedicated index serves this filter. |
| Detail and payload | `getById` selects no payload, headers, metadata or `last_error`. `getPayload` measures the combined UTF-8 size of payload and headers and returns the text, together with `last_error` cut in the database at 4096 characters, in the same statement only when it fits; the cut error text is left out of the measured size. |
| Commands | One transaction: READ COMMITTED set explicitly, `SET LOCAL lock_timeout` of 30 seconds, `SELECT state ... FOR UPDATE`, a state check against the caller's expectation, validation of delivery control for reserved retries, then an update that names the state again. A lock timeout is a retryable `InboxOutboxPersistenceException`. |
| Retry | Sets `PENDING`, `attempt = 0`, clears `claimed_at`, `claimed_by`, `claim_token`, `skip_reason`, `last_error` and `error_type`, sets `available_at` to the later of now and `scheduled_at`, and sends `pg_notify('transactional_outbox_channel', id)` inside the transaction, so the wake-up is delivered only when the retry commits. |
| Discard | Sets `DISCARDED` and clears the lease; `attempt`, `last_error` and `error_type` stay as the record of why the entry was dropped. |
| Listener reports | `PgOutboxOperations` reports each command to the contributed `Set<OutboxOperationListener>` (contract in `dev.vertique:vertique-inbox-outbox-core`). The call id, the instant and the `SecurityContextSnapshot` of the `SecurityContext` bound in the `ContextHolder` are captured at the start of `retry` or `discard`, before any asynchronous hop; with no listener nothing is captured. The committed report is sent when `pool.withTransaction` has confirmed the commit, never before; every other ending, including a refusal before the transaction starts, a rollback and a commit that fails, is reported as failed. Each listener call is isolated and its failure is reported through `ObserverFailureReporter` by class name; the caller's result is the same with or without listeners. |
| Races | The relay's claim uses `FOR UPDATE SKIP LOCKED`, so a locked row is skipped; a row a command has moved no longer matches the claim. A command that finds the row claimed waits for the claim to commit and then reports `OutboxEntryStateException` with the new state. |
| Relay ordering | A claim lets an entry go first only if no older entry of its aggregate is `PENDING` or `PROCESSING`. `DEAD_LETTER` and `DISCARDED` entries do not hold later entries back, so discarding the oldest `PENDING` entry releases the rest of its aggregate. A retried entry is again the oldest, so it can be claimed while a later entry of its aggregate is `PROCESSING`, and the later `PENDING` entries then wait behind it. |

### `OutboxRelayConfig` (owned by `dev.vertique:vertique-inbox-outbox-core`)

This module provides its Dagger binding, deserialized from the `inboxOutbox.relay` section; the type
itself belongs to the core artifact.


Deserialized from `inboxOutbox.relay`.

| Field | Default | Description |
|-------|---------|-------------|
| `strategy` | `LISTEN_NOTIFY` | `POLLING` or `LISTEN_NOTIFY` |
| `pollingIntervalMs` | `1000` | Milliseconds between poll cycles. An empty cycle backs this off — doubling up to 4×, capped at 60 s. A cycle that claims as many rows as the relay had free slots is followed by another almost at once, so this interval no longer caps how fast a backlog drains |
| `batchSize` | `50` | Maximum rows to claim per cycle |
| `leaseTimeoutMs` | `30000` | Stale lease recovery threshold in ms |
| `maxAttempts` | `20` | Attempt limit stored with each outbox row whose `OutboxEntry` set none, applied when the entry is published; an entry's own `maxAttempts` wins. A change affects entries published afterwards, not rows already stored. A value below `1` fails startup with `InboxOutboxConfigurationException` naming `inboxOutbox.relay.maxAttempts` |
| `backoffBaseDelayMs` | `1000` | Base delay for exponential backoff |
| `backoffMaxDelayMs` | `300000` | Maximum backoff cap in ms |
| `instances` | `1` | Number of `OutboxRelay` verticle instances to deploy |

### `InboxOutboxCleanupConfig` (owned by `dev.vertique:vertique-inbox-outbox-core`)

This module provides its Dagger binding, deserialized from the `inboxOutbox.cleanup` section; the type
itself belongs to the core artifact.


Deserialized from `inboxOutbox.cleanup`.

| Field | Default | Description |
|-------|---------|-------------|
| `publishedRetentionDays` | `7` | Days to retain `PUBLISHED` outbox rows before cleanup |
| `deadLetterRetentionDays` | `30` | Days to retain `DEAD_LETTER` outbox rows before cleanup |
| `discardedRetentionDays` | `7` | Days to retain `DISCARDED` outbox rows before cleanup; the window an operator has to undo a discard. A value outside 1 to 3650 fails with `InboxOutboxConfigurationException` |
| `inboxRetentionDays` | `30` | Days to retain processed inbox dedup records before cleanup |
| `cleanupBatchSize` | `1000` | Maximum records deleted per cleanup batch, across each table |

---

### Framework seams

`OutboxMaintenanceService`, `OutboxMaintenanceContract`, `OutboxMaintenanceCron`,
`OutboxMaintenanceException`, and `InboxOutboxPostgresqlComposeValidator` are public for the
framework's wiring; their Javadoc marks them INTERNAL and they are outside this module's
compatibility promise. Applications install `TransactionalMessagingPostgresqlModule` and
`CronPersistenceModule`, tune the maintenance through configuration, and never call these types.

The cluster-singleton maintenance path they implement: `OutboxMaintenanceCron` is the `@CronJob` entry point (hence
this module's compile dependency on `dev.vertique:vertique-job-cron`); it delegates to
`OutboxMaintenanceService`, which reclaims stale leases and applies the retention cleanups (published, dead letter, discarded, inbox) through
`PgInboxOutboxRepository`; a failure message says how many of the four failed. `OutboxMaintenanceContract` is the service contract the cron target
resolves.

Scheduled maintenance fails with `CancellationException` if it observes cancellation before starting.
A deadline that already recorded `ABANDONED` keeps that result. The cleanups run concurrently and the job
awaits all four once launched. Progress counts settled operations, including failures. Stale lease
recovery reports one operation. Each job buffers a summary in the execution log. A summary
written after the deadline's final drain may never reach the database.

Each PostgreSQL cleanup and stale lease recovery uses a separate transaction. The statement limit
is 60 seconds and the idle transaction limit is 10 seconds. Shorter server limits still apply.
These limits also apply to direct repository calls and do not limit connection acquisition.

## Database Schema

The Flyway migration creates two tables and associated indexes. **`V1__create_inbox_outbox_tables.sql`
is frozen from this Stable release.** Every later schema change ships as `V2+`, never as an edit to
`V1`; the one exception is a comment-only edit that changed its checksum (see [Upgrade notes](#upgrade-notes)).

- `V1__create_inbox_outbox_tables.sql` — the `outbox` and `inbox` tables, their indexes and the `LISTEN/NOTIFY` trigger.
- `V002__add_outbox_scope.sql` — adds `outbox.scope_key VARCHAR(255) NOT NULL DEFAULT 'default'`, so every existing row reads `default`. The default is a constant, so PostgreSQL 11 and later add the column without rewriting the table. The script sets `lock_timeout` to 30 s, which bounds only the wait for the table lock, and is safe to rerun. No index and no check constraint are added; `inbox` is unchanged.
- `V003__add_outbox_listing_indexes.sql` — adds the nullable column `inbox.result_id VARCHAR(255)` (no default, no index, no row rewrite; its short exclusive lock on `inbox` is taken last in the script) and three partial indexes: `idx_outbox_listing_updated` on `(updated_at DESC, id DESC)` and `idx_outbox_listing_created` on `(created_at DESC, id DESC)`, both for the states `DEAD_LETTER` and `DISCARDED` only, and `idx_outbox_discarded` on `updated_at` for `DISCARDED`. Rows enter those two states rarely, so the indexes add no cost to the relay's insert, claim and publish path. `PENDING` and `PROCESSING` listings use the relay's existing indexes and a sort, and `PUBLISHED` rows are deliberately not indexed, and cannot be listed. `state` has no check constraint, so the new `DISCARDED` value needs no change to existing columns. The index builds hold a lock that blocks inserts for the duration of the scan and `lock_timeout` bounds only the wait for it; a very large installation can create the indexes concurrently, under the same names, before it applies the script. The script sets `lock_timeout` to 30 s and is safe to rerun.
- The same `V003` script adds the timing of the reserved deadline destination type to `outbox`: five nullable columns with no default (`admitted_at`, `deadline_at`, `expires_at`, `claim_token`, `skip_reason`; a catalog-only change, no row is rewritten), the partial index `idx_outbox_expiring_pending` on `(expires_at ASC, id ASC)` for pending rows that carry an expiry, the claim-fence trigger described below, and two check constraints, `outbox_deadline_timing_ck` and `outbox_skip_reason_ck`. A row of type `WF_DEADLINE_V1` must have `admitted_at`, `expires_at` and `deadline_at` set and finite with `admitted_at < expires_at <= deadline_at`, and a `metadata.delivery.reply` control whose `handle` is a non-blank string and whose `completesLater` is absent or `false`. Any other row must have `admitted_at` and `deadline_at` `NULL`, an `expires_at` that is `NULL` or finite, and a `skip_reason` that is `NULL`, `CLOSED` or `EXPIRED`; its `claim_token` is not constrained. Table-wide, `skip_reason` is `NULL` or one of `CLOSED`, `EXPIRED` and `INVALID_CONTROL`. Each condition is tested `IS TRUE`, so a missing or mistyped JSON value refuses the row instead of passing. The constraints protect the shape and timing consistency of a row only: SQL that supplies consistent values is accepted, because the table cannot tell whether a row was admitted by the guarded write. Adding the constraint validates every existing row under a lock that blocks every read and write of `outbox`, and the script fails if a row of the reserved type already exists. Once the first `ALTER TABLE` on `outbox` has run, the transaction keeps that lock through the index builds and the validation scan; `lock_timeout` bounds only the wait for it. A very large installation can add the constraints with `NOT VALID` and validate them first, under the same names; the script then finds them. The script is safe to rerun, in a fresh, a mapped and an upgraded schema.
- The same `V003` script adds the claim fence: the function `skip_unfenced_expiring_claim()` (returns `NULL`) and the row trigger `outbox_expiring_claim_fence`, `BEFORE UPDATE OF state` on `outbox`. Its `WHEN` clause holds the whole predicate: the update moves a row from `PENDING` to `PROCESSING`, the row has an `expires_at`, and the update leaves `claim_token` `NULL` or unchanged. The function then returns `NULL`, which skips that one update, so the row stays pending. A claim that stamps a token different from the row's earlier one passes, as does any row without an expiry: an ordinary row never enters the function, so ordinary delivery pays nothing. The function and the trigger are created in the schema the script runs against, resolved through the search path as the notify trigger of `V1` is, so a mapped schema gets its own. The fence stops a relay of an earlier release, which claims with an update of `state` alone, from taking an expiring row; it is a safety net, and every relay, maintenance and administration node should run the gated version before an application writes expiring rows. The in-tree relay stamps a token on every claim, so it passes the fence for an expiring row of any type.

**`outbox` table** — relay rows:

| Column | Type | Description |
|--------|------|-------------|
| `id` | `BIGSERIAL PK` | Auto-assigned outbox entry id |
| `carrier_id` | `UUID NOT NULL UNIQUE` | Framework-generated per-row durable carrier identity, allocated before insert and never derived from application input; a durable identity snapshot is signed against it |
| `aggregate_type` | `VARCHAR(255)` | Logical aggregate type |
| `aggregate_id` | `VARCHAR(255)` | Aggregate instance id |
| `event_type` | `VARCHAR(255) NOT NULL` | Event type |
| `destination` | `VARCHAR(255) NOT NULL` | Stable target id or topic |
| `destination_type` | `VARCHAR(32) NOT NULL` | Open value type — any id matching `[A-Za-z0-9_-]{1,32}` (built-ins: `SERVICE`, `DELAYED_JOB`, `KAFKA`) |
| `payload` | `JSONB NOT NULL` | Event payload |
| `headers` | `JSONB` | Application and transport headers only, as one JSON object of text values; no framework keys are merged in |
| `metadata` | `JSONB NOT NULL DEFAULT '{}'` | Structured document `{"context": …, "delivery": …}` — durable propagation context and relay control |
| `scheduled_at` | `TIMESTAMPTZ` | Optional scheduled publish time |
| `available_at` | `TIMESTAMPTZ NOT NULL DEFAULT NOW()` | Earliest publish time. At insert it is the later of the entry's `availableAt` (`NOW()` when absent) and `scheduled_at`, so a row scheduled for later sits behind every row that can be claimed now and an idle claim does not walk it. A retry backoff sets it to the computed retry time |
| `state` | `VARCHAR(32) NOT NULL DEFAULT 'PENDING'` | Relay state |
| `attempt` | `INTEGER NOT NULL DEFAULT 0` | Current attempt count |
| `max_attempts` | `INTEGER NOT NULL DEFAULT 20` | Max attempts |
| `claimed_at` | `TIMESTAMPTZ` | Claim timestamp |
| `claimed_by` | `VARCHAR(255)` | Node that claimed the row |
| `published_at` | `TIMESTAMPTZ` | Publish timestamp |
| `last_error` | `TEXT` | Last error message |
| `error_type` | `VARCHAR(500)` | Last error type |
| `scope_key` | `VARCHAR(255) NOT NULL DEFAULT 'default'` | Scope label chosen at publish. Deadline checks validate the label. It does not select eligible rows or affect their order. Added by `V002` |
| `admitted_at` | `TIMESTAMPTZ` | Database time at which a guarded write admitted the row; `NULL` for every other row. Added by `V003` |
| `deadline_at` | `TIMESTAMPTZ` | The cutoff the row was admitted against; `NULL` for every other row. Added by `V003` |
| `expires_at` | `TIMESTAMPTZ` | The time after which the row is no longer delivered; `NULL` for a row without an expiry. Any destination type may carry it. Added by `V003` |
| `claim_token` | `UUID` | Token of the claim that last took the row, stamped by every claim of a relay that knows the token and ended by every settlement and by lease recovery; `NULL` for a row no such claim took. Added by `V003` |
| `skip_reason` | `VARCHAR(24)` | Fixed reason a row was settled or quarantined without a delivery; `NULL` otherwise. Added by `V003` |
| `created_at` | `TIMESTAMPTZ NOT NULL DEFAULT NOW()` | Row creation time |
| `updated_at` | `TIMESTAMPTZ NOT NULL DEFAULT NOW()` | Row last-modified time |

Indexes: `idx_outbox_pending` (partial, `state = 'PENDING'`, on `available_at ASC, id ASC`), `idx_outbox_processing` (partial, `state = 'PROCESSING'`, on `claimed_at ASC`), `idx_outbox_aggregate` (partial, pending/processing non-null aggregates), `idx_outbox_published`, `idx_outbox_dead_letter`; `V003` adds `idx_outbox_listing_updated`, `idx_outbox_listing_created`, `idx_outbox_discarded` and `idx_outbox_expiring_pending` (partial, pending rows with a non-null `expires_at`, on `expires_at ASC, id ASC`).

**`inbox` table** — dedup log:

| Column | Type | Description |
|--------|------|-------------|
| `message_id` | `VARCHAR(255) NOT NULL` | Inbound message id; primary key is the composite `(message_id, source)` |
| `source` | `VARCHAR(255) NOT NULL` | Logical source name; part of the composite primary key |
| `processed_at` | `TIMESTAMPTZ NOT NULL DEFAULT NOW()` | When the message was first seen |
| `result_id` | `VARCHAR(255)` | Identifier recorded by a `processOnce` call with a reference extractor; `NULL` otherwise. Added by `V003` |

Index: `idx_inbox_processed_at` (for cleanup queries).

**LISTEN/NOTIFY trigger:** `transactional_outbox_notify` fires `AFTER INSERT ON outbox` and calls `pg_notify('transactional_outbox_channel', NEW.id::text)`.

**Placement.** The migration scripts are unqualified, so the migration instance's default schema decides where the tables, indexes, the `outbox_id_seq` sequence, the `notify_transactional_outbox` function and the trigger land. In named Flyway mode with a `db.schemas.inbox-outbox` entry, that schema is the default, and the repository qualifies every table with it, so both agree. In single mode the migration lands where the single-run configuration says (see [Flyway Configuration](#flyway-configuration)). The `transactional_outbox_channel` notification channel is **database-wide**: PostgreSQL channels are not schema-scoped, so every relay listening on the database receives every notification. Treat the channel as a wake-up hint, not a tenant boundary; a relay still claims rows only from its own mapped `outbox` table.

---

## Flyway Configuration

The inbox/outbox migration is declared once, by `InboxOutboxMigrationsModule`, and can be run two ways.
The declaration is metadata only: it names the `inbox-outbox` instance and the location
`classpath:db/migration/inbox-outbox`, has no dependencies and needs no connection pool, so a
migration-only component can include it on its own. `TransactionalMessagingPostgresqlModule` includes it,
so an application that wires the repository contributes the declaration automatically.

### Named instances

Give the inbox and outbox tables their own schema and history table:

```json
{
  "db": {
    "schemas": { "inbox-outbox": "messaging" }
  },
  "flyway": {
    "mode": "MIGRATE",
    "named": true,
    "instances": { "inbox-outbox": {} }
  }
}
```

`"named": true` turns on named mode; `instances` only carries per-instance overrides and may be omitted
(`"named": true` alone runs every wired declaration with the root settings). `instances` without
`"named": true` is a configuration error.

- **One setting places everything.** `db.schemas.inbox-outbox` is the instance's default schema and
  history schema, and `PgInboxOutboxRepository` qualifies every inbox and outbox table with it, so the
  migrations and every statement use one schema. The tables, indexes, the `outbox_id_seq` sequence, the
  notify function and its trigger all land there, and the history table is
  `flyway_schema_history_inbox_outbox` in that schema.
- **Run it through the named runner.** A migration component installs `DbModule`, `DbFlywayModule` and
  `InboxOutboxMigrationsModule` (plus the configuration and Vert.x modules the application already
  uses), and calls `FlywayMigrationRunner.run(vertx)`; `FlywayMigrationStartupStep` runs the same engine
  at startup. The component needs no connection pool. `dev.vertique:vertique-db-flyway` documents
  `instances()`, `run(Vertx)`, reports and failures.
- **Without a `db.schemas.inbox-outbox` entry** the migration uses the first entry of the instance's
  Flyway `schemas` list, or the connection's default schema, and the repository stays unqualified.
  Configure the migration and runtime connections to the same default schema.
- **Include `DbModule` in the migration component** (or bind `DbSchemas` yourself). A named migration
  component without either ignores `db.schemas`, and the tables can land in a different schema than a
  runtime component with `DbModule` queries.
- **The application's own migrations** are a separate instance with a disjoint location such as
  `classpath:db/migration/app`. A broad `classpath:db/migration` location overlaps
  `classpath:db/migration/inbox-outbox` and is rejected.
- **A dedicated DDL user** is set with `flyway.user` and `flyway.password` (both, or neither), or per
  instance with `flyway.instances.inbox-outbox.user` and `flyway.instances.inbox-outbox.password`.
  Without them the migration uses the `db` pool credentials.

`dev.vertique:vertique-db-flyway` documents the full instance configuration, the agreement rules between
`db.schemas` and Flyway schema lists, and the failure model.

### Single Flyway configuration

Without `flyway.named`, the default `classpath:db/migration` location already includes the
bundled `db/migration/inbox-outbox` scripts, so no extra location is needed. Every bundled adapter ships its own `V1` script, so one history can hold only one of them (a second would fail with a duplicate version); to run several adapters, set `"named": true`. Wired migration declarations are ignored in a single run, so adding another adapter module never switches the mode. The single-history example:

```json
{
  "flyway": {
    "mode": "MIGRATE",
    "user": "ddl_user",
    "password": "ddl_secret"
  }
}
```

If you override `locations`, list the inbox/outbox directory next to an application directory that does
not contain it, for example `["classpath:db/migration/inbox-outbox", "classpath:db/app"]`. Do not list
both `classpath:db/migration` and `classpath:db/migration/inbox-outbox`: the first already covers the
second.

In this mode the migration lands where the single-run configuration says, and nothing checks it against
`db.schemas`. If `db.schemas.inbox-outbox` is also set, the repository queries that schema, so make the
`flyway.schemas` list (first entry) or the connection default match it, or the repository will
look in a schema the migration never filled.

### Runtime placement

- **The repository reads placement from `DbSchemas`.** A runtime component that installs `DbModule`
  gets it from `db.schemas`, with no Flyway module or Flyway configuration. A component that installs
  neither `DbModule` nor its own `DbSchemas` binding keeps unqualified SQL.
- **Check the keys yourself.** `db.schemas` keys are open and are not validated, so a misspelled key
  (`inbox_outbox` or `inboxoutbox` for `inbox-outbox`) leaves the placement unmapped and the SQL
  unqualified, with no error. Compare `DbSchemas.mappings()` with the instance names before deploying.
- **The runtime database role needs `USAGE` on the mapped schema**, besides the usual privileges on the
  tables.
- **An invalid mapping fails at construction.** A mapped schema that is not a single valid PostgreSQL
  identifier throws `IllegalArgumentException` when the repository is created, not on the first query.
- **The notification channel is database-wide.** `transactional_outbox_channel` is shared by every
  schema in the database, so it is not a tenant boundary (see [Database Schema](#database-schema)).
- **Your own tables.** An application can inject `DbSchemas` and place its own tables with the same
  mapping mechanism; see `dev.vertique:vertique-db-core` (`DbSchemas`) and `PgTableNames` in
  `dev.vertique:vertique-db-postgresql`.
- **One source of `DbSchemas`.** A component that binds `DbSchemas` itself cannot also install
  `DbModule`: Dagger reports a duplicate binding at compile time, with no silent precedence.

---

## Upgrade notes

- **The `V1` script comments changed, so its checksum changed.** `V1__create_inbox_outbox_tables.sql` creates the same objects as before; only comments were reworded. Flyway checksums the file text, so a database that applied the earlier `V1` fails validation with a checksum mismatch: `MIGRATE` mode stops at startup while `validateOnMigrate` is `true` (the default), and `VALIDATE` mode reports the mismatch. The framework has no repair setting of its own. Run Flyway's `repair` once, before the first node of this version starts, against every history that holds the script, with the same `locations`, schemas and history table the application uses: `flyway_schema_history_inbox_outbox` in the schema of the `inbox_outbox` instance in the named layout, or `flyway_schema_history` in the single layout. `repair` realigns the recorded checksum with the shipped file and applies no migration. A new database is unaffected.

---

## Dagger Wiring

Two modules are available:

- **`InboxPostgresqlModule`** (`dev.vertique.inboxoutbox.postgresql`) — the inbox only. It provides `InboxService`, `InboxRepository` and `PgInboxOutboxRepository`, and includes `InboxOutboxMigrationsModule` and `DbSchemasModule`. It needs the database bindings (`Pool`, `PgDbExceptionMapper`) and no cron wiring, and starts no relay and no scheduled job. Nothing deletes expired inbox rows in such a component: arrange periodic calls to `InboxRepository.cleanup`, or run the full module in a separate maintenance deployment against the same schema, or accept unbounded growth. Apply the migrations before using a `processOnce` overload with a reference extractor.
- **`TransactionalMessagingPostgresqlModule`** — inbox, outbox, relay and maintenance. It includes `InboxPostgresqlModule`, so installing both yields the same single bindings.

`TransactionalMessagingPostgresqlModule` includes `InboxPostgresqlModule`, `TransactionalMessagingModule` (core), `ContextRuntimeModule`, `LoggingContextModule` and `DbSchemasModule` (the optional `DbSchemas` binding), and provides, directly or through `InboxPostgresqlModule`:

| Binding | Type | Description |
|---------|------|-------------|
| `InboxService` | Singleton | `DefaultInboxService` backed by `PgInboxOutboxRepository` |
| `OutboxService` | Singleton | `DefaultOutboxService` backed by `PgInboxOutboxRepository` |
| `PgInboxOutboxRepository` | Singleton | PostgreSQL repository, built from `Optional<DbSchemas>`: placed in the schema mapped to `inbox-outbox` when the component supplies `DbSchemas` (a component that installs `DbModule` gets it from `db.schemas.inbox-outbox`), unqualified when it does not. The `InboxRepository` and `OutboxRepository` bindings, both services, the maintenance cron and every relay instance resolve to this one instance, so they share one node identity (each relay instance appends a counter suffix to it for `claimed_by`) |
| `OutboxQueueProbe` | Singleton | The same `PgInboxOutboxRepository`: one read-only statement counts the due entries (by their own state, without applying the relay's handler scope or aggregate order), ages the oldest of them and counts the dead-lettered ones; the partial indexes on `PENDING` and `DEAD_LETTER` keep its cost with the backlog, not the table |
| `Set<MigrationDefinition>` | `@IntoSet` | The `inbox-outbox` declaration from `InboxOutboxMigrationsModule`: location `classpath:db/migration/inbox-outbox`, no dependencies |
| `PgOutboxOperations` / `OutboxOperations` | Singleton | Built from `Optional<DbSchemas>`, the `ContextHolder` bound by the included `ContextRuntimeModule` (no extra holder binding is needed or declared) and the contributed `Set<OutboxOperationListener>`, which is empty by default |
| `PgOutboxQueryService` / `OutboxQueryService` | Singleton | Built from `Optional<DbSchemas>` and `OutboxQueryConfig`, so its statements address the same `outbox` table as the repository |
| `OutboxQueryConfig` | Singleton | Query configuration deserialized from `inboxOutbox.query`; an absent section yields the defaults |
| `OutboxRelayConfig` | Singleton | Relay configuration deserialized from `inboxOutbox.relay` |
| `InboxOutboxCleanupConfig` | Singleton | Cleanup configuration deserialized from `inboxOutbox.cleanup` |
| `Set<VerticleDeployment>` | `@ElementsIntoSet` | `OutboxRelay` verticle; SERVICES phase, priority 100. Every relay instance is given the contributed `Set<OutboxPublishObserver>`, sorted once per instance by `OrderedExtension` order. Building it refuses a handler registered for `WF_DEADLINE_V1` that is not the framework's own (see [Reserved destination type](#reserved-destination-type)) |
| `@DeadlineConsumer.Framework Set<DeadlineHandler>` | `@Multibinds` | Internal binding for the framework handler. Empty by default. |
| `@Services Set<Object>` | `@IntoSet` | `OutboxMaintenanceCron` — provides cluster-singleton `@CronJob` entry points for stale-lease recovery and table cleanup |
| `Set<ComposeValidator>` | `@IntoSet` | `InboxOutboxPostgresqlComposeValidator`, the cron-wiring check described under [Configuration](#configuration) |

**Compatibility note.** `PgInboxOutboxRepository` is now provided by an explicit `@Provides` method. A component that installs this module and also provides `PgInboxOutboxRepository` itself sees a duplicate binding; remove its own provider. The `@Inject` two-argument constructor remains for components that do not install this module.

#### Reserved destination type

The services adapter contributes the reserved handler only when this node
can authorize attempts and has an eligible operation. At startup the relay
checks for duplicate destination types, then verifies that the handler for
`WF_DEADLINE_V1` is the same instance the framework supplied through
`@DeadlineConsumer.Framework`. A lone application handler or a duplicate
fails startup with `IllegalStateException` before the relay can claim rows.

This check assumes trusted Dagger bindings. Leave the qualified set to
the framework. Register custom destinations through the usual
`OutboxDestinationHandler` set. Ordinary service claims keep their scope.

`RelayCapabilities` are derived at startup by `OutboxRelay.deriveCapabilities(handlerMap)` from the registered `Set<OutboxDestinationHandler>`. No `@ServiceTargetIds`- or `@DelayedJobTargetIds`-qualified `Set<String>` bindings are provided by this module — each adapter handler owns its own claim scope.

```java
@Component(modules = {
    VertxModule.class,
    DispatchModule.class,
    DbModule.class,                              // supplies DbSchemas from db.schemas
    DbPostgresqlModule.class,
    DbFlywayModule.class,
    CronPersistenceModule.class,                 // required by the maintenance cron jobs
    TransactionalMessagingPostgresqlModule.class,
    TransactionalMessagingServiceModule.class,   // optional: SERVICE adapter
    TransactionalMessagingKafkaModule.class,     // optional: KAFKA adapter
    AppModule.class
})
public interface AppComponent { ... }
```

---

## Configuration

```json
{
  "inboxOutbox": {
    "relay": {
      "strategy": "LISTEN_NOTIFY",
      "pollingIntervalMs": 1000,
      "batchSize": 50,
      "leaseTimeoutMs": 30000,
      "maxAttempts": 20,
      "backoffBaseDelayMs": 1000,
      "backoffMaxDelayMs": 300000,
      "instances": 1
    },
    "cleanup": {
      "publishedRetentionDays": 7,
      "deadLetterRetentionDays": 30,
      "discardedRetentionDays": 7,
      "inboxRetentionDays": 30,
      "cleanupBatchSize": 1000
    }
  },
  "cron": {
    "jobs": {
      "outbox-cleanup":              { "cron": "0 0 */6 * * *" },
      "outbox-stale-lease-recovery": { "cron": "*/30 * * * * *" }
    }
  }
}
```

The previous `cleanupIntervalHours` field on `InboxOutboxCleanupConfig` is removed; the configuration object still accepts it for upgrade compatibility (`@JsonIgnoreProperties(ignoreUnknown = true)`) but the value is ignored. Maintenance cadence is now controlled by `cron.jobs.outbox-cleanup.cron` (default `0 0 */6 * * *` — every 6h on wall-clock boundaries) and `cron.jobs.outbox-stale-lease-recovery.cron` (default `*/30 * * * * *` — every 30s). The cron periods match the prior `setPeriodic` defaults, but first-fire timing is wall-clock-aligned rather than uptime-relative.

`InboxOutboxPostgresqlComposeValidator` requires `CronJobRegistrar`, `CronScheduler`, and `CronPersistenceMarker`. The marker is bound exclusively by `CronPersistenceModule`, so installing `TransactionalMessagingPostgresqlModule` without it — including the case where the in-memory `CronModule` is installed instead — fails at Dagger codegen.
