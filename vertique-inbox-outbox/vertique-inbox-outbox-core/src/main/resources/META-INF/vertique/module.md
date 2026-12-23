<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Inbox/Outbox Core Module

> **Status:** Stable
> **Package:** `dev.vertique.inboxoutbox`
> **Artifact:** `vertique-inbox-outbox-core`
> **Depends on:** `dev.vertique:vertique-core`, `dev.vertique:vertique-db-core`, `dev.vertique:vertique-security-core`

Provides the core write APIs and relay contracts for Transactional Messaging. `InboxService` deduplicates inbound messages within the same transaction as business logic. `OutboxService` records outbound side-effects atomically with business writes. The relay SPI (`OutboxDestinationHandler`) allows adapter modules to publish recorded entries to their respective destinations after commit.

This module has no dependency on `services`, `job-delayed`, or `kafka` — those are optional adapter modules.

---

## Key Classes

### `InboxService`

Deduplicates inbound messages in the same transaction as the business work. The dedup `INSERT` and the application work share one `SqlClient` — if the transaction rolls back, both roll back together. Four overloads make two independent choices: who owns the transaction, and whether an identifier for the result is recorded.

```java
public interface InboxService {
    // Caller owns the transaction
    <T> Future<InboxResult<T>> processOnce(
        String messageId, String source, SqlClient tx, Supplier<Future<T>> work);

    default <T> Future<InboxResult<T>> processOnce(
        String messageId, String source, SqlClient tx, Supplier<Future<T>> work,
        Function<? super T, String> referenceId);

    // The service owns the transaction
    default <T> Future<InboxResult<T>> processOnce(
        String messageId, String source, Function<SqlClient, Future<T>> work);

    default <T> Future<InboxResult<T>> processOnce(
        String messageId, String source, Function<SqlClient, Future<T>> work,
        Function<? super T, String> referenceId);
}
```

The three default methods return a future failed with `UnsupportedOperationException`, without claiming the message or calling either function, so an implementation that provides only the first method keeps linking. The PostgreSQL implementation supports all four.

| Parameter | Description |
|-----------|-------------|
| `messageId` | Unique identifier for the inbound message, chosen by the application — for example an id the producer carries in its own message header. The framework supplies no message id header: relay control stays out of `headers` (see [Header model](#header-model)) |
| `source` | Logical source name (e.g., `"payments"`, `"orders"`) |
| `tx` | Caller-provided transaction; dedup insert participates in this transaction. Omitted by the overloads where the service owns the transaction |
| `work` | Business logic to execute only for new messages. In the overloads without `tx` it receives the transaction's client |
| `referenceId` | Optional. Extracts the identifier to record from the successful work value; a later duplicate returns it |

Processing steps:
1. Attempt `INSERT INTO inbox (message_id, source)`.
2. If the insert succeeds, execute `work`. Without `referenceId`, return `InboxResult.Processed(value)`. With it, apply it once to the value, store the returned identifier on the row and return `InboxResult.Processed(value, resultId)`.
3. If the message already exists (unique constraint), skip `work` and `referenceId`. Without `referenceId`, return `InboxResult.Duplicate()` without reading the row. With it, read the row in a second statement on the same client and return `InboxResult.Duplicate(resultId)`.

**Transaction ownership**

- **With `tx`** the service never begins, commits or rolls back. Its result is provisional: propagate a failure out of the transaction and commit only after the returned future succeeded. Committing after a failure can leave a claimed message with no work done and no identifier.
- **Without `tx`** the service opens one transaction, commits it (also for a duplicate) and completes successfully only after the commit is confirmed. On a processing failure it rolls back and fails with that failure; a rollback failure is logged separately. The work must return all of its asynchronous work in its future and must not commit, close or retain the client. Only operations on that client are part of the transaction.
- **A lost commit confirmation** leaves the outcome unknown. Repeat the call with the same pair while the row is retained: a committed attempt comes back as a duplicate, a rolled-back one runs again. The service never retries by itself.
- **External effects** (sends, calls to other systems) belong after the confirmed commit.

**Recording an identifier**

```java
Future<InboxResult<Order>> result = inboxService.processOnce(
    commandId, "shop.order.create.v1",
    tx -> orders.create(order, tx),
    saved -> saved.id().toString());
// first delivery: Processed(order, id); a retry: Duplicate(id)
```

- **The keys** must each fit 255 PostgreSQL characters. The new overloads reject overlong keys before claiming, even if the excess characters are spaces. Use a typed `SqlClient` or callback when an untyped mock would match both four-argument overloads.
- **The identifier** is nonempty and at most 255 characters, and is stored as given. The extractor must be synchronous and free of side effects.
- **A duplicate can have no identifier**, because the original delivery used an overload without `referenceId` or predates the column. That never permits running the work again.
- **The pair is the only key.** There is no scope, caller or payload comparison: different input under the same pair returns the first identifier. Authorize every attempt before calling the service, put tenant, operation and distinguishing parameters into an application-owned message id or source, and never take the source directly from a caller. Use identifiers that are not secrets; reading the resource they name needs its own access check, and the resource may no longer exist.
- **The identifier lives as long as the inbox row.** Retention cleanup removes both together, after which the pair is new again. Keep the retention window longer than the retry interval.

**Failures**

| Failure | Outcome |
|---------|---------|
| `work` or `referenceId` throws, or the work future fails | The same failure, unwrapped. `referenceId` is not called after failed work |
| New overload: the work returns a `null` future, or `referenceId` returns `null` or `""` | `IllegalStateException` |
| Claim, identifier update or identifier read fails in the database, including an identifier that is too long | `InboxOutboxPersistenceException`. `work` is not called after a failed claim or read |
| The row is deleted between the conflict and the identifier read | `InboxOutboxPersistenceException` with `retryable() == true`; `work` is not called |
| The identifier update does not affect exactly one row, or the database would store a different value | `InboxOutboxTechnicalException` |
| Without `tx`: connection acquisition, begin or commit fails | `InboxOutboxPersistenceException`; on an acquisition or begin failure neither function is called |

```java
KafkaRecordContext record = KafkaRecordContext.current().orElseThrow();
// "event-id" is an application header the producer put in its OutboxEntry headers
String messageId = Objects.requireNonNull(record.headers().asMap().get("event-id"), "event-id");

pool.withTransaction(tx ->
    inboxService.processOnce(messageId, "payments", tx, () ->
        orderRepository.markPaid(orderId, tx)
            .compose(v -> outboxService.publish(tx, OutboxEntry.builder()
                .aggregateType("Order")
                .aggregateId(orderId)
                .eventType("send-order-confirmation")
                .destinationType(DestinationType.SERVICE)
                .destination("integration.notification.send-order-confirmation")
                .payload(orderConfirmation)
                .build()))
    )
).onSuccess(result -> {
    if (result.isDuplicate()) {
        log.info("Duplicate message {} skipped", messageId);
    }
});
```

### `InboxResult<T>`

Sealed interface with two variants. Use `isDuplicate()` / `isProcessed()` or pattern match. `resultId()` is available on both and is `null` when no identifier applies.

| Variant | Description |
|---------|-------------|
| `Processed(T value, @Nullable String resultId)` | New message; `work` ran and returned `value`. `Processed(value)` creates one without an identifier |
| `Duplicate(@Nullable String resultId)` | Already-seen message; `work` was skipped. `Duplicate()` creates one without an identifier. `value()` throws `IllegalStateException` |

Both records reject an empty `resultId` with `IllegalArgumentException`. Equality and hashing include `resultId`. `toString()` redacts the identifier and the work value. A record pattern that deconstructs a variant needs the trailing `resultId` component.

### `OutboxService`

Records an outbound side-effect atomically within the caller's transaction. Returns an `OutboxAdmission` that names the written row.

```java
public interface OutboxService {
    Future<OutboxAdmission> publish(SqlClient tx, OutboxEntry entry);
}
```

The insert participates in the caller's transaction. If the transaction rolls back, the outbox row rolls back with it. The relay engine only sees committed rows.

`publish` fails the returned future with an `IllegalArgumentException`, before anything is written, for an entry whose destination type is `WF_DEADLINE_V1`. That id is reserved for the framework's deadline-guarded write (see [Deadline-guarded write](#deadline-guarded-write)); a row of that type cannot be created through `publish`. The PostgreSQL store's table constraints also refuse a row of that type whose timing or reply control is missing or inconsistent, but they check the shape of the row and not how it was admitted.

#### Expiring entries

An entry of any destination type other than `WF_DEADLINE_V1` can carry an expiry: `expiresAt` (an absolute
cutoff), `timeToLive` (a positive lifetime counted from admission) or both. There is one write method for every entry,
`OutboxService.publish(tx, entry)`. The effective expiry is the earlier of `expiresAt` and the admission time plus
`timeToLive`. An entry with an expiry is never delivered after it.

`publish` returns the sealed `OutboxAdmission`, which has exactly two cases and names the one row it wrote:

- `Admitted(entryId, admittedAt, expiresAt)`: the row was written. For an entry without expiry `expiresAt` is `null` and
  `admittedAt` is the row's `created_at`. For an entry with expiry the database read its clock after every wait of the
  insert, that reading is `admittedAt`, and the relay delivers the row before `expiresAt` or retires it.
- `Expired(entryId, checkedAt, expiresAt)`: that reading was at or after the effective expiry. The row is stored already
  settled as published with the skip reason `EXPIRED`, is never claimed and is never sent. The result is the explicit
  case, never an empty value.

Both cases describe the row as written in your transaction and hold only if it commits: a rollback removes the row
whichever case was returned. The two cases are closed, so a `switch` needs no default branch; repository
implementers construct them through the public record constructors. A failed future is never `Expired`; roll back the
enclosing work.

- **Transaction.** The write joins the caller's transaction and owns a savepoint inside it. Given a `Pool`, an entry
  with expiry is written in a transaction of its own, so it gives no atomicity with your other work, as an ordinary
  entry on a `Pool` does not either; an ordinary entry on a `Pool` is inserted as before. Any other client is treated as
  your transaction, and `publish` never begins or commits on it. On a connection with no open transaction an ordinary
  entry is inserted with autocommit as before, while an entry with expiry fails with a database error
  (`InboxOutboxPersistenceException`) and nothing is written.
- **Refusals.** Each fails the future with an `IllegalArgumentException` and writes nothing: a `timeToLive` that is not
  positive, an `expiresAt` outside the years 0001 to 9999 UTC, a `scheduledAt` at or after `expiresAt`, the reserved
  type `WF_DEADLINE_V1` and anything else `publish` refuses (headers, scope). A `scheduledAt` at or after the end of the
  `timeToLive` is refused after the write is attempted and leaves no row; it is a caller error, not an expiry.
- **Availability.** The row becomes available at the latest of the admission time, `availableAt` and `scheduledAt`, as
  for an ordinary entry. An `availableAt` at or after the expiry is not refused; the row is swept at the expiry.
- **Precision.** `expiresAt` and `timeToLive` are cut down to whole microseconds, the database precision, so the stored
  expiry is never later than asked. A `timeToLive` shorter than a microsecond therefore expires at admission and the
  result is `Expired`. A `timeToLive` that moves the expiry beyond the range the database stores fails the future with
  a database error and writes nothing.
- **Notification and observers.** The insert's wake-up notification still fires on commit, so a relay may wake and find
  nothing to claim for an expired row. No publish observer is notified for a row expired at the write: observer events
  are per relay attempt, and that row is not an attempt.
- **Result check.** `DefaultOutboxService` checks what the repository returns for an entry with expiry. A repository
  or decorator that ignores the expiry fails the future with an `IllegalStateException` and never yields an
  `Admitted`: that is the case for `Admitted` with a null `expiresAt` or one later than the entry's own `expiresAt`,
  and for `Expired` with a null `expiresAt`.
- **Storage.** A custom `OutboxRepository.insert` must implement the same rule for an entry with expiry: check the
  expiry against fresh database time after every wait of the insert, keep the row private until then, settle a late row
  as expired in that same step, and return the exact persisted values.
- **Rollout.** Do not write an entry with expiry until every relay, maintenance and administration node of the
  deployment runs a version that gates expiring rows. The PostgreSQL migration adds a database fence that keeps a relay
  without the gate from claiming such a row, so the row stays pending; the fence is a safety net, not a substitute for
  upgrading every node first.
- **Delivery.** The relay never calls a handler for a claimed entry with an expiry, or with a reply handle, before a
  gate: it asks the bound `OutboxOutcomeConsumer` whether a reply wait is still open (`awaits`; with none bound a reply
  entry is deferred unsent), then asks the repository to check the claim. A closed wait or an expired entry is settled
  as published with the skip reason `CLOSED` or `EXPIRED`, with no attempt, no handler call and no outcome; a lost claim
  writes nothing. A check that fails charges one retryable attempt with the fixed `last_error` `Delivery permission
  check failed` and the class of its cause. The relay also retires every pending entry of any destination type whose
  expiry has passed, a batch at a time, so an expired entry never holds back later entries of its aggregate. Publish
  observers receive one notice per skip, with its `skipReason` (see [`OutboxPublishObserver`](#outboxpublishobserver)).

#### Deadline-guarded write

Applications use `OutboxService`. The internal `DeadlineOutbox` capability extends that service with
`Future<Optional<DeadlineWrite>> publishBefore(SqlClient tx, OutboxEntry entry, Instant deadline, Duration budget)`.
It is outside the module's compatibility promise. Read the stored row id, admission time and expiry
through the accessors on `DeadlineWrite`. Later releases may add record components.

- **Inputs.** Use `DeadlineOutbox.DESTINATION_TYPE` (`WF_DEADLINE_V1`) with an immediate reply
  handle of the form `instanceId:waitId`. Both UUIDs must use canonical lowercase text.
  The wait UUID must be version 4 with the RFC variant. Omit `scheduledAt`, `availableAt`
  and delayed-job control. The cutoff must
  be representable in whole microseconds in UTC years 0001–9999. The budget must be positive
  and fit a signed `long` in whole milliseconds. Invalid arguments fail the future before database
  work. Headers, scope, attempt limit, carrier allocation and context capture follow `publish`.
- **Admission.** Use the caller's transaction. The database checks the cutoff before inserting
  and again after any insert waits. If either reading reaches the cutoff, the result is empty.
  The caller's other work survives, with no new row or notification. A failed future requires
  rollback. Only an empty result means elapsed.
- **Expiry.** The reply budget starts at the final database reading. Expiry is the earlier of
  that reading plus the budget and the absolute cutoff. Use the stored expiry for the reply wait.
  A commit can finish later. Delivery still requires a separate check.
- **Storage.** The default `OutboxRepository.insertBefore` fails. Existing stores keep working
  for ordinary publication. A supporting store must enforce both checks, preserve microseconds
  even for a budget of `Long.MAX_VALUE` milliseconds and return the exact persisted values.

#### Deadline delivery

Only a framework `DeadlineHandler` can handle `WF_DEADLINE_V1`. Its ordinary `publish`
method fails. The relay passes a fresh `DeadlineClaim` separately to `publishClaimed` for
each claim. Keep the claim out of persisted metadata, envelopes, logs and observer events.
The ordinary `SERVICE` capability cannot claim these rows.

- **Registration** requires a `DeadlineConsumer` and at least one operation
  that accepts a deadline. The PostgreSQL relay refuses an application handler
  for this type at startup, even if it is the only handler for the type.
  Other destination types retain their usual handlers and scopes.
- **Authorization** uses `DeadlineConsumer.authorize(handle, claim)`. A failed
  or null future, a null answer or an uncertain commit defers the row without
  charge. A committed `Permit.SEND` allows one send or one chargeable
  preparation failure. Each retry needs fresh permission.
- **Attempt** uses the existing publish result and retry rules. A broken handler that throws,
  fails its future or returns a null future or result causes an uncharged deferral.
- **Skip** settles a closed or expired entry without an attempt, service call or reply.
  Observers see success with a proposed disposition of `PUBLISHED`. Check `recorded` to
  tell whether the write succeeded.
- **Lost** leaves storage alone and reports the same proposed disposition with
  `recorded=false`. A later claim must obtain its own permission.

A committed permission only authorizes the immediate handoff. A pause or a slow network
can delay the request beyond expiry. Targets with an irreversible effect must enforce the
cutoff themselves and deduplicate retries.

### `OutboxEntry`

Lombok `@Builder` value object describing a single outbound side-effect.

| Field | Required | Description |
|-------|----------|-------------|
| `aggregateType` | No | Logical aggregate/entity type (e.g., `"Order"`) |
| `aggregateId` | No | Aggregate instance id; used for ordering and Kafka default key |
| `eventType` | Yes | Event/message type identifier (e.g., `"send-order-confirmation"`) |
| `destinationType` | Yes | `DestinationType` open value type identifying the adapter to use (e.g., `DestinationType.SERVICE`) |
| `destination` | Yes | Stable service target id, durable delayed-job target id, or Kafka topic |
| `payload` | Yes | Jackson-serializable payload; stored as JSONB |
| `headers` | No | Additional outbound metadata; may carry adapter-specific snapshot data. A `null` map given to the builder reads back as an empty map. Keys and values must not be `null`, and keys must not start with the reserved `vertique-` prefix — `OutboxService.publish` fails for such an entry. See [Header model](#header-model) |
| `maxAttempts` | No | Attempts before the row dead-letters. An entry that sets none is stored with `inboxOutbox.relay.maxAttempts` (default `20`) when it is published through the PostgreSQL outbox service; an entry's own limit always wins, including `20`. `maxAttempts()` reads `20` for an entry without its own limit. The builder rejects a limit below `1` with `IllegalArgumentException`; reading one from JSON fails with a `JsonMappingException` caused by it |
| `scheduledAt` | No | Time after which the relay may publish |
| `availableAt` | No | Internal retry scheduling override; applications normally omit |
| `expiresAt` | No | Absolute expiry. Any destination type may carry it; `publish` writes the row, stored already expired if the expiry has passed. See [Expiring entries](#expiring-entries) |
| `timeToLive` | No | Positive lifetime counted from admission; the builder rejects a zero or negative value with `IllegalArgumentException`. See [Expiring entries](#expiring-entries) |
| `scopeKey` | No | Scope label stored with the row; defaults to `"default"` (`ScopeKey.DEFAULT.value()`). `OutboxService.publish` validates it as a core `ScopeKey`. See [Scope](#scope) |

For `SERVICE` destinations, `destination` must be a stable service target id (not a raw event bus address). For `DELAYED_JOB` destinations, `destination` must be a durable delayed-job target id. For `KAFKA` destinations, `destination` is the Kafka topic name. For custom adapter destinations, the meaning of `destination` is defined by the adapter's `OutboxDestinationHandler`.

#### Scope

Every outbox row carries a `scopeKey`, the application's partition label for the entry (a tenant, project or workspace). Select it on the entry:

```java
OutboxEntry.builder()
    .eventType("order.placed")
    .destinationType(DestinationType.SERVICE)
    .destination("orders/handle-order-placed")
    .payload(new OrderPlacedEvent(orderId))
    .scopeKey("acme")
    .build();
```

- **Omitted means `default`.** An entry that never calls `scopeKey(...)` is stored in the `default` scope, and so is every row that existed before the column was added.
- **An explicit `null` fails.** `OutboxService.publish` returns a failed future with an `IllegalArgumentException`, before any write, for a `null` key and for one that is not a valid core `ScopeKey` (blank, longer than 255 code points, starting or ending with whitespace, or containing a control character, a format character or an unpaired surrogate). The message does not repeat the key. The entry itself holds the text as given and does not validate it.
- **The ambient `ScopeContext` does not select it.** Publishing under a bound `ScopeContext` still stores `default` unless the entry names a scope. The context is captured into the durable `metadata` like any other durable context, independent of the row's scope.
- **A scope is a label, not authorization.** Nothing checks the caller's right to a scope at publish, by id or under a service principal; the application authorizes access itself.
- **Row scope and `ScopeContext` are independent.** A handler that partitions data by scope chooses one source, compares the other when both are present, fails on a mismatch, and authorizes access itself. Do not assume the two agree.
Reply control resides in delivery metadata and is never forwarded as a header. Service targets read the handle through `TransactionalMessageContext.replyHandle()`.

- **`aggregateId` ordering is global across scopes.** Entries that share an `aggregateId` order across scopes, except that rows both carrying reply control in delivery metadata may run together. A row without a reply handle blocks later rows, and waits for all earlier live rows. Two scopes that reuse an id therefore share this barrier. Keep aggregate ids unique across scopes, for example `<scope>:<id>`.
- **A custom `OutboxRepository` must persist `scopeKey`.** `OutboxRepository.insert` receives the entry; an implementation that drops `scopeKey` returns rows that read `default`.
- **A custom `OutboxRepository` must implement `cleanupDiscarded`.** It deletes `DISCARDED` entries past the retention window, in batches, and must not delete an entry an operator brought back in the meantime; `OutboxMaintenanceService` calls it with the dead-letter and published cleanups.
- **A custom `OutboxRepository` must stamp and honour a claim token.** `claimBatch` returns every record with a fresh `claimToken()`, and the four settlements `markPublished`, `markRetry`, `markDeadLetter` and `markUnresolvable` take that token and change the row only while its id, `PROCESSING` state, owner and token all match, ending the token. The defaults of the four fail, and the settlements without a token no longer exist. The relay refuses a claimed record that has no token: it makes no call to a handler, notifies no observer and writes nothing, and the row waits for stale-lease recovery. It also calls `checkClaim(entryId, claimedBy, token)`, which answers `CURRENT`, `EXPIRED` or `LOST` in one read without a row lock, and the `SkipReason` form of `markSkipped`, which settles a claimed entry of any destination type as published with a skip reason under the same token fence and returns `false` when the claim is no longer current. Both defaults fail and write nothing, so a store or decorator that does not override them cannot deliver an entry that carries an expiry or a reply handle.
- **Inbox deduplication is not scoped.** `InboxService` keys on `(messageId, source)` only.

#### Header model

Outbox headers are a `Map<String, String>` on `OutboxEntry`, `OutboxRecord` and `OutboxEnvelope`, with the same rules on all three:

- **Text only.** A header value is a `String`; there are no binary values.
- **Unique keys.** One value per key — a header cannot repeat.
- **No ordering guarantee once stored.** The copy an entry takes keeps the iteration order of the map it was given, but storage does not preserve it, so a destination must not rely on header order.
- **Copied immutably.** `OutboxEntry` takes an unmodifiable copy when the entry is built, and `OutboxRecord` and `OutboxEnvelope` take one when they are constructed. Changing the map you passed in afterwards does not change the entry, and the map returned by `headers()` throws `UnsupportedOperationException` on mutation. A `null` map reads back as an empty map.
- **No reserved prefix, no `null`.** A key must not start with the reserved framework prefix `vertique-`, and neither a key nor a value may be `null`. The entry itself carries such a header, but `OutboxService.publish` rejects it before anything is inserted.

### `OutboxRecord`

Domain record representing a persisted outbox row. Carries all relay state fields including attempt count, lease fields, and error details. The relay reads `OutboxRecord` instances from the repository and wraps them in `OutboxEnvelope` before dispatching to adapters.

| Field | Type | Description |
|-------|------|-------------|
| `id` | `long` | Auto-assigned outbox entry id |
| `carrierId` | `UUID` | Row carrier id allocated when the entry was published and stored in its own column; internal to the relay |
| `aggregateType` | `String` | Logical aggregate type |
| `aggregateId` | `String` | Aggregate instance id |
| `eventType` | `String` | Event type |
| `destination` | `String` | Stable target id or topic |
| `destinationType` | `DestinationType` | Open value type; built-ins are `SERVICE`, `DELAYED_JOB`, `KAFKA`; adapter-declared types are also valid |
| `payload` | `Object` | Payload as read from JSONB storage — a `JsonObject`; a non-object payload is stored wrapped as `{"_v": …}`. Destination handlers decode it with `PayloadCodec.decode(JsonObject)` or `PayloadCodec.decode(JsonObject, Class)`, which unwrap the wrapper |
| `headers` | `Map<String, String>` | Application/transport headers only (no framework keys); an unmodifiable copy — see [Header model](#header-model) |
| `metadata` | `OutboxMetadata` | Durable propagation context plus delivery control, as described for `OutboxEnvelope` below |
| `scheduledAt` | `Instant` | Optional scheduled publish time |
| `availableAt` | `Instant` | Earliest publish time after backoff |
| `state` | `OutboxEntryState` | `PENDING`, `PROCESSING`, `PUBLISHED`, `DEAD_LETTER`, `DISCARDED` |
| `attempt` | `int` | Current attempt count (incremented at retry) |
| `maxAttempts` | `int` | Maximum attempts before dead-letter |
| `claimedAt` | `Instant` | When the relay claimed this row |
| `claimedBy` | `String` | Node id that claimed this row |
| `publishedAt` | `Instant` | When the row transitioned to `PUBLISHED` |
| `lastError` | `String` | Last error message |
| `errorType` | `String` | Last error type |
| `createdAt` | `Instant` | When the row was inserted |
| `updatedAt` | `Instant` | When the row last changed state |
| `scopeKey` | `String` | Scope label chosen when the entry was published; never `null` — a `null` component reads `default`. See [Scope](#scope) |
| `deadlineClaim` | `DeadlineClaim` | Internal permission check for a claimed `WF_DEADLINE_V1` row, otherwise null |

The canonical record now has 24 components. The 22- and 23-argument constructors still work
and supply no claim. The shorter one also supplies the default scope. Update record patterns
to include the trailing component or use accessors.

### `OutboxEntryState`

Relay state machine for outbox rows.

| State | Description |
|-------|-------------|
| `PENDING` | Waiting for relay to claim |
| `PROCESSING` | Claimed by relay; publication in progress |
| `PUBLISHED` | The handler settled successfully. A closed wait or expired deadline can settle without delivery. |
| `DEAD_LETTER` | Exhausted attempts, permanent failure or invalid deadline control |
| `DISCARDED` | Dropped by an operator through `OutboxOperations.discard`; never claimed by the relay and removed after the discarded retention period |

`DISCARDED` is new: a `switch` over `OutboxEntryState` that has no default branch stops compiling until it handles it, and code that parses a stored state must accept it.

### `OutboxEnvelope`

Immutable record passed to `OutboxDestinationHandler.publish()` at relay time.

| Field | Description |
|-------|-------------|
| `entryId` | Outbox row id |
| `aggregateType` / `aggregateId` / `eventType` | Row columns (used e.g. for the Kafka message key) |
| `destination` / `payload` / `scheduledAt` / `attempt` / `createdAt` | Delivery fields from the row |
| `headers` | Application/transport headers only (`OutboxEntry.headers`) — no framework keys; an unmodifiable copy — see [Header model](#header-model) |
| `metadata` | `OutboxMetadata`: durable propagation context (`context`) plus delivery control (`delivery.outbox`: `OutboxRelayControl`, relay control projected from the row columns; `delivery.delayedJob`: scheduling; `delivery.reply`: the internal reply control of a workflow reply row, when the row has one) |
| `scopeKey` | Scope label read from the row; never `null` — a `null` component reads `default`. The relay does not bind it as the ambient `ScopeContext`. See [Scope](#scope) |

The envelope is the canonical 12-component form with `scopeKey` last; a public 11-argument constructor without it remains and reads `default`.

Framework relay control (`x-message-id`, `eventType`, `aggregate*`) is **not** merged into `headers`; it lives in `metadata.delivery.outbox`. Durable context lives in `metadata.context`, not headers.

### `OutboxPublishResult`

Sealed interface returned by `OutboxDestinationHandler.publish()`. The relay uses the result to drive the state machine.

| Factory Method | Variant | Effect |
|----------------|---------|--------|
| `success()` | `Success()` | Transition to `PUBLISHED`, set `publishedAt` |
| `retryable(String message, Throwable cause)` | `RetryableFailure(String message, Throwable cause)` | Transition back to `PENDING`, increment attempt, apply backoff, record error — or to `DEAD_LETTER` once the incremented attempt reaches `maxAttempts` |
| `permanent(String message, Throwable cause)` | `PermanentFailure(String message, Throwable cause)` | Transition to `DEAD_LETTER`, record error |
| `unresolvable(String message)` | `Unresolvable(String message)` | Return to `PENDING` with short delay; does NOT increment attempt |

These four factories are the complete set — there are no overloads. `cause` may be `null` when no
exception is available. Handlers do **not** supply an error type string: on a failure outcome the
relay records `message` in the row's `lastError` column and derives `errorType` from the class name
of `cause` (`null` when no cause was supplied).

The `unresolvable` outcome is a safety net for rare races during rolling deploys. Under normal operation the capability-aware claim filter prevents unresolvable rows from being claimed.

### `DestinationType`

An **open value type** (`public final class`) wrapping a validated string id. Not a closed enum — a new destination adapter registers by declaring `DestinationType.of("its-id")` as a constant in the adapter module; no edit to this class is required.

```java
public final class DestinationType {
    // Built-in constants (ids equal their former enum names)
    public static final DestinationType SERVICE    = DestinationType.of("SERVICE");
    public static final DestinationType DELAYED_JOB = DestinationType.of("DELAYED_JOB");
    public static final DestinationType KAFKA       = DestinationType.of("KAFKA");

    @JsonCreator
    public static DestinationType of(String id) { ... }

    @JsonValue
    public String id() { ... }
}
```

| Member | Description |
|--------|-------------|
| `of(String id)` | Sole factory (`@JsonCreator`). Validates `^[A-Za-z0-9_-]{1,32}$`; `null` → `NullPointerException`; malformed → `IllegalArgumentException`. Built-in ids return their canonical constant; other valid ids return a fresh (non-interned) instance. |
| `id()` | String accessor (`@JsonValue`). The persisted `destination_type` column value and the JSON wire form. |
| `equals` / `hashCode` | By `id` string equality. A `DestinationType` read from the database via `of("SERVICE")` is equal to `DestinationType.SERVICE` even as a distinct instance — load-bearing for handler dispatch. |

The three built-in constants keep the same string ids as their former enum names (`"SERVICE"`, `"DELAYED_JOB"`, `"KAFKA"`), so the database wire form and JSON representation are unchanged — no migration required.

**Lenient read semantics.** An unrecognised-but-valid id (e.g., a row written by a Camel adapter before the Camel handler is deployed) does not throw at mapping time. The relay finds no handler for that type and leaves the row `PENDING` — correct behaviour for an unregistered destination.

#### Invariants & Gotchas

- There is no `name()`, `valueOf()`, `values()`, or `ordinal()` — those were enum APIs. Use `id()` and `of(...)`.
- `of()` does not intern arbitrary ids. The three built-in constants are canonical; any other valid id returns a fresh instance each call. Use `equals()`, never `==`, when comparing `DestinationType` values that may have come from `of()`.
- The error message on a malformed id does not echo more than 32 characters of the input — the factory is called from the JSON/DB read path where the input is untrusted.
- `WF_DEADLINE_V1` is reserved for the framework's deadline-guarded write. `OutboxService.publish` refuses it. The PostgreSQL store's table constraints refuse a row of that type without consistent timing and a valid reply control; they do not stop SQL that supplies consistent values.

### `ClaimScope`

Sealed interface (`permits All, Destinations`) that each `OutboxDestinationHandler` returns from `claimScope()` to declare which rows of its destination type this relay node is eligible to claim.

```java
public sealed interface ClaimScope permits ClaimScope.All, ClaimScope.Destinations {

    static ClaimScope all() { ... }
    static ClaimScope destinations(Supplier<Set<String>> claimableTargets) { ... }

    record All() implements ClaimScope {}

    record Destinations(Supplier<Set<String>> claimableTargets) implements ClaimScope {}
}
```

| Variant | Claim behaviour |
|---------|----------------|
| `All` | Every row of the associated destination type is claimable by this node. Use for globally deliverable types (e.g., Kafka topics, cluster-wide addresses). |
| `Destinations(Supplier<Set<String>> claimableTargets)` | Only rows whose `destination` column value is in the supplier's set are claimable. The supplier is evaluated lazily at each claim cycle so it reflects the live registration state. An empty set claims nothing. |

**Supplier contract (fail-closed).** The store adapter validates the supplier result before use — in
`dev.vertique:vertique-inbox-outbox-postgresql` that is `PgInboxOutboxRepository`, which raises
`ClaimScopeException`; the limits below are this module's contract, enforced at the store. Any of the following causes the entire claim cycle to fail closed (zero rows claimed for this cycle; the relay retries on the next tick):
- The supplier throws
- The supplier returns `null`
- Any element is blank or `null`
- Any element exceeds 255 characters
- The set exceeds 10,000 elements

The exception message names only the destination type and the failure category — it never includes the offending value, so target ids do not appear in logs.

### `RelayCapabilities`

Value object passed to `OutboxRepository.claimBatch` at each claim cycle. Carries the per-type `ClaimScope` derived from the registered handler set; the claim query uses this map to build a dynamic destination predicate so only rows this node can actually deliver are claimed.

```java
public record RelayCapabilities(Map<DestinationType, ClaimScope> byType) {}
```

The relay constructs this record from the registered `OutboxDestinationHandler` set at startup: each handler contributes a `(destinationType(), claimScope())` pair. A destination type absent from `byType` is not claimed — "not in the map" means "claim nothing for this type", never "claim everything".

### `TransactionalMessageContext`

Publish-side access to the application/transport headers for an outbound message (application-only). Framework durable context (correlation, trace, locale, …) is NOT carried here — it is captured from the ambient bound context into `OutboxMetadata.context` at publish. Outbox relay fields (message id, `eventType`, aggregate ids) are delivery control surfaced at relay time via `metadata.delivery.outbox`, not via this context.

| Field | Description |
|-------|-------------|
| `messageId` / `eventType` / `aggregateType` / `aggregateId` | Row columns of the originating entry |
| `headers` | Application/transport headers, an unmodifiable copy |
| `scopeKey` | Scope label read from the row; never `null` — a `null` component reads `default`. Independent of the ambient `ScopeContext`. See [Scope](#scope) |
| `replyHandle` | The reply handle of a row that carries one, `null` otherwise; its `toString()` masks the value. See [Completing an accepted service call](#completing-an-accepted-service-call) |

The record is the canonical seven-component form with `scopeKey` and `replyHandle` last; public five- and six-argument constructors without them remain and read `default` and `null`.

### `DispatchDeadline`

Declare one `DispatchDeadline` parameter on the service handler to receive
the timing of a bounded call. The relay builds the value from the reserved
row and its durable carrier. Headers cannot supply it. The framework does
not propagate it onward. The target still authenticates and authorizes its caller.

| Field | Description |
|-------|-------------|
| `deadline` | Absolute cutoff of the call |
| `expiresAt` | Exclusive cutoff for authorizing an attempt, at or before `deadline` |
| `operationId` | Durable carrier UUID shared by every attempt of the row. Use it to deduplicate retries. |

The constructor throws `NullPointerException` for a missing field and
`IllegalArgumentException` for an expiry after the deadline. `toString()`
masks the operation id. A permitted request can still arrive after expiry.
The target must enforce its own cutoff before applying an effect.

### Reading and administering entries

`OutboxQueryService` and `OutboxOperations` are the in-process API an administration adapter (for example a REST module) uses to look at outbox entries and act on them. They are programmatic only: this module exposes no endpoint, and neither service performs authorization or takes an acting identity. The adapter authorizes the caller and records who acted. Neither service decides which scopes a caller may see. A listing narrows to the caller's scopes when the query carries `visibleTo` (below), and an adapter checks a single entry's `scopeKey` against the same scopes before it reads or acts on it; a query without `visibleTo` lists every scope, so a caller that has not resolved its scopes must not rely on it for isolation. Carrier, security and context metadata are never returned.

```java
public interface OutboxQueryService {
    Future<PagedResult<OutboxEntrySummary>> list(OutboxQuery query, PageCursor cursor);
    Future<Optional<OutboxEntryDetail>> getById(long entryId);
    Future<Optional<OutboxEntryPayload>> getPayload(long entryId);
}

public interface OutboxOperations {
    Future<OutboxTransition> retry(long entryId, OutboxEntryState expectedState);
    Future<OutboxTransition> discard(long entryId, OutboxEntryState expectedState);
}
```

**Listing.**

- **State is required.** An `OutboxQuery` names at least one `OutboxEntryState`, and never `PUBLISHED`: published entries are the largest set, no index serves them, and nothing needs to browse them, so listing them fails with `ValidationException` (`getById` still reads one). The other filters are optional exact matches: `destinationType`, `destination`, `eventType`, `aggregateType`, `aggregateId`, plus `createdFrom`/`createdBefore` and `updatedFrom`/`updatedBefore` ranges (start inclusive, end exclusive).
- **Caller scopes.** Supply the resolved `ScopeGrants` in `OutboxQuery.visibleTo`. A finite set restricts the listing before paging. An empty set matches nothing. Both `ScopeGrants.all()` and an omitted restriction list every scope. An administration adapter must enforce its operation and principal rules and pass explicit grants on each request. Use `grants.permits(entry.scopeKey())` before returning a single entry, reading its payload or acting on it.
- **Order.** `OutboxSort` is `UPDATED_AT_DESC` (default), `UPDATED_AT_ASC`, `CREATED_AT_DESC` or `CREATED_AT_ASC`, always tie-broken by entry id in the same direction. `updatedAt` is when the entry entered its current state, so for a dead letter it is when it failed.
- **Paging.** Keyset paging with `dev.vertique.db.query.PageCursor` and `PagedResult`, as in the workflow query service. A page size is 1 to 200 (`OutboxQueryService.MAX_PAGE_SIZE`); 50 is the default. A cursor that is not shaped like a listing cursor fails with `ValidationException`. A cursor holds only a position and is not bound to the query that produced it: the query is applied as given, so send the same query with each cursor. An adapter that hands cursors to clients protects them with a `CursorCodec`, as the pagination contract describes, and takes the query and `visibleTo` from each request.
- **Live reads.** Each page reads the live table, so an entry that changes state between two pages can be missed or repeated.
- **Indexes.** `DEAD_LETTER` and `DISCARDED` listings are served by partial indexes, so listing dead letters stays cheap however large the table is. `PENDING` and `PROCESSING` entries have no index for the listing sorts, so each page reads and sorts every entry in the state: the cost follows the size of the backlog, and a backlog is largest when the relay is stopped. Against a table of 300,000 rows with 294,000 `PENDING` entries, a first page took about 45 ms on a local PostgreSQL 16; measure before relying on it at your size, and narrow the listing with a destination, event or aggregate filter or a time range when the backlog is large. The listing indexes cover only the two states that rarely change, so they add nothing to the relay's insert, claim and publish path.
- **What a row carries.** `OutboxEntrySummary` holds identity, state, destination, event and aggregate, the `scopeKey` label (`default` when the entry selected none; a returned field, not a filter), attempt counts, `errorType`, `createdAt` and `updatedAt`. `OutboxEntryDetail` adds `availableAt`, `scheduledAt`, `publishedAt`, the relay lease (`claimedAt`, `claimedBy`, set only while the entry is `PROCESSING`, so a dead letter does not show its last lease holder's host name). Neither carries payload, headers, metadata or the application's error text: the error text can quote payload fragments, so it is returned by `getPayload`.
- **Payload and error text.** `getPayload` returns the stored JSON text, the application headers and the last error text (`lastError`, cut at 4096 characters, with `lastErrorTruncated`). It is the one read that exposes entry content, so an adapter gives it the higher privilege and `getById` the metadata one. The size check and the read are one statement, so content larger than `inboxOutbox.query.maxPayloadBytes` (default 1 MiB, at most 16 MiB) is never transferred and the call fails with `OutboxPayloadTooLargeException`; the error text of that entry is not returned either. Raise the limit, up to 16 MiB, if oversized entries need triage.

**Commands.** Each runs in its own transaction, locks the row, and takes the state the caller last saw, so a stale decision never acts on an entry that has moved on.

| Command | Accepted expected state | Result |
|---------|-------------------------|--------|
| `retry` | `DEAD_LETTER`, `DISCARDED` | Entry returns to `PENDING`: attempt reset to 0, lease and last error cleared, available now (or at its `scheduledAt` when that is still ahead), relay woken when the transaction commits. |
| `discard` | `PENDING`, `DEAD_LETTER`, `DISCARDED` | Entry becomes `DISCARDED`: attempt count and last error kept, lease cleared. An already `DISCARDED` entry succeeds with `changed = false`, whatever state the caller expected. |

- **Failures.** An id that is not positive or an expected state a command cannot act on fails with `ValidationException`; an unknown id with `OutboxEntryNotFoundException`; an entry that is not in the expected state with `OutboxEntryStateException`, whose `current()` says where it is. `PROCESSING` and `PUBLISHED` entries are never touched.
- **Deadline entries.** After checking the expected state, retry rejects malformed delivery control with `ValidationException("Invalid outbox delivery control")`, including after discard. The refusal changes nothing and sends no notification. A valid retry preserves the carrier and expiry. Elapsed entries settle without delivery.
- **A second retry** finds the entry `PENDING` and fails with `OutboxEntryStateException`; a caller can read that as "already requeued".
- **Discarding `PENDING` drops a promise.** The row was recorded by a committed business transaction and nothing tells the code that recorded it, so for example a workflow still waits for the result of a discarded side effect. Discarding the oldest `PENDING` entry of an aggregate also releases the later entries of that aggregate to the relay.
- **Retry can reorder an aggregate.** A retried entry is delivered after later entries of the same aggregate that were delivered while it was parked.
- **Retry makes the entry the head of its aggregate again, at once.** The relay holds an aggregate's later entries behind its oldest `PENDING` or `PROCESSING` entry, and a retried entry is the oldest. So it can be claimed while a later entry of the same aggregate is still `PROCESSING`, and the older and the newer one are then delivered at the same time; the later `PENDING` entries wait until the retried one is delivered or dead-letters again, which can take its whole retry budget. Retry an entry whose aggregate must stay in order only when nothing later of that aggregate is in flight.
- **A retried entry keeps its own attempt limit.** `retry` resets the attempt count but keeps the stored `maxAttempts`, so a later change of `inboxOutbox.relay.maxAttempts` does not apply to it.
- **Dead-letter gauges.** An entry that is discarded or retried leaves the dead-letter count read by `OutboxQueueProbe`, and `DISCARDED` entries are not counted anywhere in the sample, so discarding a dead letter clears an alert on `vertique.outbox.dead.letters`.
- **Undo.** `retry` on a `DISCARDED` entry brings it back until the maintenance job removes it after `inboxOutbox.cleanup.discardedRetentionDays` (1 to 3650; a value outside that range fails with `InboxOutboxConfigurationException` when the config is built, because zero would purge every discarded entry at the next cleanup).
- **Upgrade every node before using `retry`.** The maintenance job runs on one node chosen by the cron coordination, and an earlier release's cleanup deleted dead letters by id without checking the state again, so it could delete an entry that `retry` had just requeued. Run the release that adds these services on every node that can run maintenance before any caller, including application code, retries an entry. An older node also does not purge `DISCARDED` entries.
- **Failures from the store** leave the services as `InboxOutboxPersistenceException` with a message that carries no SQL, driver text or payload; `retryable()` is `true` for a lock timeout.

#### Listening to commands

An `OutboxOperationListener` is told how each `retry` and `discard` ended. Contribute one with `@Provides @IntoSet`; the set is declared by `TransactionalMessagingModule` and is empty by default. An administration adapter that has to record who acted on an entry listens here instead of wrapping the service.

```java
public interface OutboxOperationListener {
    void onOutboxEntryChanged(OutboxEntryChange change);
    default void onOutboxCommandFailed(OutboxCommandFailure failure) {}
}
```

- **Committed or failed.** `onOutboxEntryChanged` is called only after the command's transaction commit is confirmed, with the entry id, the `previous` and `current` state and `changed`. A discard of an already `DISCARDED` entry is still reported, with `changed = false`. `onOutboxCommandFailed` is called for a command that was refused as invalid, found no entry, found the entry in another state, hit a persistence failure, or whose commit failed or could not be confirmed. For a persistence failure the outcome of a commit lost on the way may be unknown: read the entry's state in the table.
- **One call, one id.** Both events carry the same `callId` for the same call, so a consumer can pair them; every call has its own id. `expectedState` of a failure is `null` only when the caller passed `null`, which the command refuses as invalid.
- **Security snapshot.** `security` is the standard `dev.vertique.security.SecurityContextSnapshot` of the `SecurityContext` bound in the `ContextHolder` when the command was called, taken before any asynchronous hop, so rebinding the context later does not change it. It is `null` when no `SecurityContext` was bound to the call, in both events: a system caller such as a workflow executor or a job binds none, so its commands are reported without a snapshot and otherwise behave the same. A system caller that wants attribution must bind its own `SecurityContext` before calling. `occurredAt` is stamped with it when the call was made, not when the transaction committed (a failure's `occurredAt` is when it was observed). `toString()` of both events never shows the snapshot.
- **No content.** Events carry no payload, headers, last-error text or message text. A failure carries only the simple class name of the failure the caller receives (`errorType`), never its message.
- **At most once.** A crash between the commit and the notification loses the event; the entry's state in the table is the source of truth. A listener runs on the thread that completes the command, which is not ordered relative to the caller's own result future, and it must not block. Every listener gets every event, in no particular order.
- **Isolation.** A listener that throws never changes what the caller receives and never stops the other listeners. An `Exception`, `LinkageError`, `AssertionError` or `StackOverflowError` is logged by class name (the failure itself at debug level) and swallowed, as for `OutboxPublishObserver`; any other `Error` is not caught.
- **Default branch.** `OutboxOperationType` (`RETRY`, `DISCARD`) grows additively, so a listener must have a default branch for a value it does not know.
- **The relay is separate.** Nothing is reported to the relay's `OutboxPublishObserver`: it sees publish attempts, not operator commands.

```java
@Provides
@IntoSet
static OutboxOperationListener operatorAudit(AuditTrail audit) {
    return new OutboxOperationListener() {
        @Override
        public void onOutboxEntryChanged(OutboxEntryChange change) {
            audit.record(change.operation().name(), change.entryId(), change.callId(), change.security());
        }

        @Override
        public void onOutboxCommandFailed(OutboxCommandFailure failure) {
            audit.recordFailure(failure.operation().name(), failure.entryId(), failure.callId(), failure.errorType());
        }
    };
}
```

### Exceptions

| Exception | Extends | Description |
|-----------|---------|-------------|
| `InboxOutboxConfigurationException` | core `ConfigurationException` | Configuration or contract failure raised during inbox/outbox startup or wiring — e.g. an invalid claim-scope supplier or a misconfigured destination handler. |
| `InboxOutboxTechnicalException` | core `TechnicalException` | Technical root for inbox/outbox infrastructure failures. |
| `InboxOutboxPersistenceException` | `InboxOutboxTechnicalException` | Raised when an inbox/outbox operation fails because of a persistence-layer error. Adapter modules translate the underlying data-access failure into this type at the API boundary, so callers of `InboxService`/`OutboxService` see inbox/outbox exceptions rather than raw data-access exceptions. `retryable()` reports whether re-attempting the operation has a reasonable chance of succeeding — `true` for transient infrastructure failures (deadlock, lock timeout, optimistic/pessimistic locking), `false` otherwise. |

---

A service may implement `OutboxPermanentFailure` on an exception to stop retries for a permanent failure. A workflow reply target takes its failure route with reason `PERMANENT`, without the exception message.

### Framework seams

`OutboxBackoff`, `RelayStrategy`, `OutboxDeliveryMetadata`,
`DelayedJobControl`, `OutboxRelayControl`, `OutboxReplyControl`, `OutboxOutcome`,
`OutboxOutcomeConsumer`, `DeadlineConsumer` (with its `Framework` qualifier), `DeadlineHandler`, `DeadlineClaim`,
`Permit`, `DeadlineOutbox`, `DeadlineWrite`, and `TransactionalMessagingModule` are public for the
inbox-outbox adapters and sibling framework modules; their Javadoc marks them INTERNAL and they are
outside this module's compatibility promise. Applications install the store adapter module
(`TransactionalMessagingPostgresqlModule`, which includes the core wiring, or `InboxPostgresqlModule`
when they use only the inbox), alongside the
destination adapters they need (`TransactionalMessagingServiceModule`,
`TransactionalMessagingKafkaModule`, `TransactionalMessagingDelayedJobModule`), and program against `OutboxService`, `InboxService`, `OutboxQueryService`, `OutboxOperations`, `OutboxOperationListener`, the
record and result types, `ClaimScope`, `DestinationType`, `RelayCapabilities`, and the extension
points below.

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
    },
    "query": {
      "maxPayloadBytes": 1048576
    }
  },
  "cron": {
    "jobs": {
      "outbox-cleanup": { "cron": "0 0 */6 * * *" },
      "outbox-stale-lease-recovery": { "cron": "*/30 * * * * *" }
    }
  }
}
```

Cleanup cadence is owned by the framework's cron infrastructure, not by the cleanup config block itself. The legacy `cleanupIntervalHours` field was removed from the cleanup config; configs that still set it are accepted (and the value ignored) via `@JsonIgnoreProperties`. Tune cadence via `cron.jobs.<id>.cron` — e.g. `cron.jobs.outbox-cleanup.cron` (default above) and `cron.jobs.outbox-stale-lease-recovery.cron`.

Config classes: `OutboxRelayConfig` (`inboxOutbox.relay`), `InboxOutboxCleanupConfig` (`inboxOutbox.cleanup`), `OutboxQueryConfig` (`inboxOutbox.query`, a record). A value outside the accepted range of `maxPayloadBytes` or `discardedRetentionDays` fails with `InboxOutboxConfigurationException` naming the key.

---

## Extension Points

### `OutboxDestinationHandler`

SPI for publishing outbox entries to a specific destination type. Register via Dagger `@IntoSet` multibinding.

```java
public interface OutboxDestinationHandler {
    DestinationType destinationType();
    ClaimScope claimScope();
    Future<OutboxPublishResult> publish(OutboxEnvelope envelope);
}
```

`claimScope()` is **mandatory** — there is no default. The absence of a default is deliberate: fail-closed means an adapter that forgets to implement the method does not compile rather than silently never claiming rows or silently claiming all rows. Return `ClaimScope.all()` for globally deliverable types (e.g., Kafka topics) and `ClaimScope.destinations(resolver::supportedTargetIds)` for resolver-scoped types.

A failed future from `publish()` is treated as a retryable adapter failure unless the adapter returned an explicit `permanent` or `unresolvable` result.

```java
@Provides @IntoSet
static OutboxDestinationHandler serviceHandler(ServiceOutboxDestinationHandler handler) {
    return handler;
}
```

The relay routes each claimed `OutboxRecord` to the handler whose `destinationType()` matches the row's `destination_type`. If no handler is registered for a type, the row is treated as unresolvable.

#### Implementing a custom destination

A new destination type registers entirely within the adapter module — no edit to `vertique-inbox-outbox-core` or `vertique-inbox-outbox-postgresql` is required:

```java
@Singleton
public class ExternalOutboxDestinationHandler implements OutboxDestinationHandler {

    public static final DestinationType EXTERNAL = DestinationType.of("EXTERNAL");

    private final ExternalPublisher publisher;

    @Inject
    ExternalOutboxDestinationHandler(ExternalPublisher publisher) {
        this.publisher = publisher;
    }

    @Override
    public DestinationType destinationType() {
        return EXTERNAL;
    }

    @Override
    public ClaimScope claimScope() {
        // All rows of type EXTERNAL are deliverable by any relay node.
        return ClaimScope.all();
    }

    @Override
    public Future<OutboxPublishResult> publish(OutboxEnvelope envelope) {
        return publisher.send(envelope.destination(), envelope.payload())
            .map(ignored -> OutboxPublishResult.success())
            .recover(err -> Future.succeededFuture(
                OutboxPublishResult.retryable(err.getMessage(), err)));
    }
}
```

### `OutboxQueueProbe`

Read-only SPI that returns the size of the outbox queue for monitoring. `sample()` returns a
`Future<OutboxQueueSample>`; it claims, locks and changes nothing, and is meant to be called on a timer
by one caller that does not start a new read while the last is running. The PostgreSQL module binds it to
its repository; an application with its own `OutboxRepository` binds its own probe.

`OutboxQueueSample` carries three components:

| Component | Meaning |
|-----------|---------|
| `due` | `PENDING` entries whose scheduled time and retry delay have passed, whatever their destination type and whatever entries ahead of them in their aggregate |
| `oldestDueAge` | How long the oldest due entry has been due; `Duration.ZERO` when none is due |
| `deadLetter` | Entries in the `DEAD_LETTER` state |

Entries waiting for a scheduled time or a retry delay are not counted as due. Entries in the `PROCESSING`
state are neither due nor dead-lettered. `vertique-micrometer-outbox` publishes these figures as gauges.

### `OutboxPublishObserver`

Observer-only SPI for every outbox publish attempt, of every destination type. The relay calls it
exactly once per claimed entry per attempt, after it has asked the repository to record the entry's
next state and that call has settled. Register via Dagger `@IntoSet` multibinding; the set is declared
by `TransactionalMessagingModule` and is empty by default.

```java
public interface OutboxPublishObserver extends OrderedExtension {
    default void onPublishCompleted(OutboxPublishCompletedEvent event, OutboxEnvelope envelope) {}
    default void onClaimCompleted(Duration duration, int claimed) {}
}
```

The relay also calls `onClaimCompleted` once per claim that completed, with or without entries, on the same context and with the
same observer-only contract. `duration` is the time from asking the repository for a batch to its completion and `claimed` is the
number of entries it returned (zero for an empty claim); a claim that failed is not reported. The report carries no entry,
aggregate id or payload.

**Aggregate-cardinality guidance.** The claim admits a row only when no earlier live row of its aggregate blocks it; reply rows may run together, so a claim that is slow
for the number of entries it returns is the sign of many entries queued behind few aggregates, such as many service dispatches of
one workflow instance. Record `duration` and `claimed` as plain figures, for example a timer and a counter with no tag. An
aggregate id, a destination or an entry id must never become a metric label: the cardinality is unbounded, and the claim has none to
report. Reply calls dispatched by parallel branches can deliver together; ordinary dispatches sharing an aggregate remain ordered.

```java
@Provides @IntoSet
static OutboxPublishObserver publishMetrics(PublishMetricsObserver observer) {
    return observer;
}
```

`OutboxPublishCompletedEvent` carries framework facts only — no payload, headers, failure message or
cause. The payload, headers and metadata are on the `OutboxEnvelope` passed alongside it: the same
envelope the relay built for the destination handler, also present when no handler is registered for
the destination type.

| Component | Description |
|-----------|-------------|
| `entryId` | The outbox entry id, as a string |
| `destinationType` | The entry's `DestinationType` |
| `destination` | The entry's destination, equal to `envelope.destination()` |
| `attempt` | Attempts made before this one, `0` for the first; equal to `envelope.attempt()` |
| `maxAttempts` | The entry's attempt limit, as stored with the entry |
| `outcome` | `OutboxPublishOutcome`: `SUCCESS`, `RETRYABLE_FAILURE`, `PERMANENT_FAILURE`, `UNRESOLVABLE` |
| `disposition` | `OutboxEntryDisposition`: `PUBLISHED`, `RETRY_SCHEDULED`, `DEAD_LETTERED`, `DEFERRED` |
| `dispositionRecorded` | `true` only when the repository confirmed the state change; `false` when the repository call failed, threw, or reported that this relay no longer owned the entry |
| `nextAttemptAt` | Earliest time of the next attempt for `RETRY_SCHEDULED` and `DEFERRED`; `null` otherwise, and when the relay could not compute it. Approximate for `DEFERRED`: the relay computes it from its own clock, while the row is deferred from the database clock |
| `errorType` | Class name of the failure's cause; `null` when the attempt did not fail or the failure has no cause |
| `elapsed` | Time from the call to `publish` until its result; zero when no handler is registered for the destination type |
| `completedAt` | Time the relay notified the observers |
| `skipReason` | `SkipReason` (`CLOSED` or `EXPIRED`) when the relay settled the entry as skipped without calling its handler, on the one notice that follows the skip; `null` for every other notice. A notice with a skip reason is not an attempt: `outcome` is `SUCCESS`, `disposition` is `PUBLISHED`, and `dispositionRecorded` is `false` when the repository did not confirm the skip. The record's older constructor leaves it `null` |

`outcome` is how the attempt ended; `disposition` is what the relay did with the entry. They differ
when a retryable failure uses up the last attempt: `RETRYABLE_FAILURE` with `DEAD_LETTERED`. A handler
that throws, returns a failed future, returns `null` instead of a future, or completes its future with
`null` is reported as `RETRYABLE_FAILURE`. An entry whose destination type has no registered handler
is reported as `UNRESOLVABLE` with `DEFERRED`.

#### Invariants & Gotchas

- **Observer-only.** Exceptions thrown by the callback are caught, logged, and swallowed; they do not
  affect the enclosing operation. An `AssertionError`, a `StackOverflowError` or a `LinkageError` is
  swallowed the same way. An observer changes neither the entry's state transition nor the relay's
  in-flight count or poll loop, and the observers after it still run. A swallowed failure is logged at
  WARN by class name, with the failure itself at DEBUG; a `LinkageError` is logged at ERROR at a
  limited rate per observer class — the first time, then at most once every five minutes.
- **The envelope is shared.** The destination handler and every observer receive the same
  `OutboxEnvelope` instance. Its payload object is not copied: do not modify it. It carries the
  payload, the headers and the durable context (which can include an identity snapshot), and its
  `toString()` prints all three: do not log the envelope or put it into an exception. Do not block
  in the callback, and do not keep the envelope after the callback returns — copy what you need.
- **Order.** `OrderedExtension`: phase, then ascending `priority()`, then `orderKey()`.
- **`attempt` is not a unique key.** A deferral and a reclaim of a stale claim leave the stored
  attempt count unchanged, so the same `entryId` and `attempt` can be notified more than once. Use
  `completedAt` to tell notifications for one entry apart.
- **The framework constructs the event.** Components may be added in later releases; read the
  accessors and do not construct the record or deconstruct it with a record pattern.
- **No notification** for an attempt whose handler future never settles, whose repository call never
  completes, or that is in flight when the relay stops and never completes. Nor for a claimed entry
  whose envelope the relay could not build: no attempt was made, and the entry stays claimed until
  stale-lease recovery.
- **Threading.** The callback runs on the relay's context — the event-loop context of the relay
  instance that made the attempt — whichever thread completes the repository call. Do not block in
  it. Several relay instances, each on its own context, may call one observer concurrently.
- **Outbox depth is not bounded by anything here.** Neither the claim report nor the workflow intake limit bounds the number of
  outbox entries: a command that runs can move its backlog into the outbox. Watch the claim report, and the age of pending entries
  in the table, to see it grow.

---

## Dependency Graph

`inbox-outbox-core` is deliberately minimal. Applications compose it with adapter modules:

```
inbox-outbox-core  <--  inbox-outbox-postgresql  (persistence + relay verticle)
                   <--  inbox-outbox-services     (SERVICE adapter)
                   <--  inbox-outbox-delayed-job  (DELAYED_JOB adapter)
                   <--  inbox-outbox-kafka        (KAFKA adapter)
```

### Completing an accepted service call

A service handling a call that completes later reads `TransactionalMessageContext.replyHandle()` and stores the latest handle with its work. The handle is a bearer value: anyone holding it can complete that one wait, so protect it when sending or storing it outside the application. It survives a restart. A migration can issue a new handle; retain the latest one.

Inject `OutboxReplies` (bound by `vertique-workflow-services`; the inbox/outbox modules alone do not provide it) and call `complete(handle, value)` or `fail(handle)` when the work ends. `RECORDED` means the outcome was recorded; `DUPLICATE` means the same outcome was already recorded, and `STALE` means the wait ended, a different outcome won, or the value was refused. An invalid handle fails with `IllegalArgumentException` without echoing the handle. A refused value records a `REPLY_REFUSED` failure when the wait remains open. The service's initial successful return settles the outbox row without completing the wait.

A service exception implementing `OutboxPermanentFailure` is classified as permanent and dead-lettered without further attempts.
