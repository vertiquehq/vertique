<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Inbox/Outbox Services Module

> **Status:** Stable
> **Package:** `dev.vertique.inboxoutbox.services`
> **Artifact:** `vertique-inbox-outbox-services`
> **Depends on:** inbox-outbox-core, services, context, logging, security-core

Service adapter for Transactional Messaging. Provides two components: `TransactionalServiceClientFactory`
(authoring — records a transactional service side-effect without constructing a raw `OutboxEntry`)
and `ServiceOutboxDestinationHandler` (relay — resolves stable service target ids at relay time and
dispatches using event bus request/reply semantics).

---

## Key Classes

### `TransactionalServiceClientFactory`

Creates a **transaction-scoped** JDK dynamic proxy for a `@ServiceContract` interface. Each method
invocation on the proxy records an outbox row inside the `SqlClient` captured at `create` time;
the relay delivers the call after commit.

```java
pool.withTransaction(tx -> {
    NotificationService txNotification =
            factory.create(NotificationService.class, tx);
    return orderRepository.save(order, tx)
            .compose(v -> txNotification.sendOrderConfirmation(
                    new OrderConfirmationPayload(order.id())));
});
```

**`create(Class<T> contract, SqlClient tx)`** validates every non-`Object` method on the contract
immediately and throws `IllegalArgumentException` if any rule fails. The proxy is not
application-scoped — create it inside the open transaction and do not inject it as a singleton.

**`create(Class<T> contract, String scopeKey, SqlClient tx)`** is the same proxy with every entry it
writes stored in the given scope:

```java
NotificationService txNotification =
        factory.create(NotificationService.class, "acme", tx);
```

The two-argument form writes the `default` scope. A `null` `scopeKey`, or a key that is not a
valid core `ScopeKey` (blank, longer than 255 code points, starting or ending with whitespace, or
containing a control character, a format character or an unpaired surrogate), throws `IllegalArgumentException` when `create` is called and not when a method is
invoked. The message does not repeat the key.

Invoking a method on the returned proxy:
1. Looks up the precomputed stable service target id for that method.
2. Takes the single payload argument (proxy methods take the payload only — not `SqlClient`).
3. Calls `OutboxService.publish(tx, OutboxEntry)` with `destinationType = SERVICE` and
   `destination = stableTargetId`.
4. Returns `publish(...).mapEmpty()` — a `Future<Void>`. The contract method must itself declare
   `Future<Void>`; the proxy cannot return the outbox entry id or the eventual service result.

A `null` payload argument is not rejected by the proxy. It builds the entry with a `null` payload;
the outbox `payload` column is `NOT NULL`, so the insert fails, the returned future fails with it,
nothing is stored and the target service is never called.

Validation rules (all checked at `create`):
- Every non-`Object` method must carry `@ServiceOperation` (this is what supplies the stable target id)
- `@OneWay` operations are rejected — the relay needs request/reply confirmation
- Return type must be `Future<Void>`
- Exactly one payload parameter
- No `SecurityContext` or other dispatch-context / transport-injected parameters

### `ServiceOutboxDestinationHandler`

`OutboxDestinationHandler` implementation for `DestinationType.SERVICE`. Registered by
`TransactionalMessagingServiceModule` into the `Set<OutboxDestinationHandler>` multibinding.

**Claim scope:** Returns `ClaimScope.destinations(ServiceTargetResolver::supportedTargetIds)` from
`claimScope()`. This node claims only `SERVICE` outbox rows whose `destination` value is present in
the resolver's supported target id set — i.e., service targets locally registered on this node.
Rows for targets not reachable here are left for another node that hosts the relevant service.

At relay time:
1. Reads `destination` (stable service target id) from the `OutboxEnvelope`.
2. Resolves the current event bus address via `ServiceTargetResolver`.
3. If the target id is not resolvable (e.g., service not deployed on this node), returns
   `OutboxPublishResult.unresolvable(message)`.
4. Builds a `DispatchEnvelope` via `DispatchEnvelopeBuilder` with the payload and the application
   headers (`OutboxEnvelope.headers`, application-only). The durable propagation context is read
   from `OutboxEnvelope.metadata().context()` (NOT from headers) and decoded via
   `DurableContextPropagator.decodeToDispatchContext(metadata.context(), ...)`, then merged into
   the caller-override map — no holder write (the relay runs on the verticle's deployment context,
   not a duplicated context). The per-row carrier is reproduced from
   `metadata.delivery.outbox().carrierId()` so a transplanted identity snapshot fails closed. Apart
   from that, the service path reads only the reply control of `metadata.delivery` (see below) and, for
   a row carrying a reply handle, the entry's maximum attempts, to tell the last attempt from an earlier
   one. Before building the
   envelope, a `DeferredExecutionOrigin` (`kind = "outbox-relay"`, `reference` = the event type) is
   also merged into the caller-override map, proving the dispatch is deferred execution for the
   opt-in identity-snapshot reconstruction initializer.
5. Sends via event bus request/reply with the service's configured timeout.
6. On a successful reply: returns `OutboxPublishResult.success()`.
7. On a failed reply from the service: returns `OutboxPublishResult.retryable(message, cause)`. A
   failed reply whose cause carries the framework's permanent-failure marker returns
   `OutboxPublishResult.permanent(message, cause)` instead, so the entry moves to `DEAD_LETTER`
   immediately rather than being retried.
8. Rejects `@OneWay` service targets — any operation resolving to a `@OneWay` method returns
   `OutboxPublishResult.permanent(...)`.
9. A stored payload that cannot be decoded to the target's payload type, or a durable propagation
   context that cannot be decoded, returns `OutboxPublishResult.retryable(message, cause)`; nothing
   escapes `publish`. The message names the target and the payload type and never the payload
   content; the decode failure is the cause. It is retried because during a rolling deploy an older
   node can claim an entry that only a newer node can decode — a later attempt lets the newer node
   deliver it — while the entry's maximum attempts still dead-letter one that no node can decode.

#### Scope at delivery

The envelope's `scopeKey` is passed through unchanged as `TransactionalMessageContext.scopeKey`, so a
service target reads the scope the entry was published in by declaring the context as a parameter of its
`ServiceHandler` implementation method, not of the transactional contract:

```java
public Future<Void> handleOrderPlaced(OrderPlacedEvent event, TransactionalMessageContext ctx) {
    String scope = ctx.scopeKey();
    // ...
}
```

- **Omitted means `default`.** Entries written without a scope, including every row that existed
  before scope was added, read `default`.
- **A scope is a label, not authorization.** Nothing checks the caller's right to a scope when the
  entry is published, when it is fetched by id, or under a service principal; the target
  authorizes access itself.
- **Row scope and `ScopeContext` are independent.** The relay does not bind `ScopeContext` from the
  row, and a `ScopeContext` captured into the durable context is restored independently of
  `scopeKey`. A handler that partitions data by scope chooses one source, compares the other when
  both are present, fails on a mismatch, and authorizes access itself. Do not assume the two agree.
- **Kafka adds no scope header.** The Kafka destination does not publish the row scope; it is not
  part of the record headers.

`SERVICE` delivery guarantee: at-least-once handoff to the service. The service must be idempotent
or use `InboxService` for dedup if needed.

---

The reply handle and completion mode reside in the row’s delivery metadata, never in headers or forwarded to the target as headers. A target reads the handle through `TransactionalMessageContext.replyHandle()`.

For a service row carrying a reply handle, the handler checks whether its wait is still open before
calling the service. A closed wait settles the row as `PUBLISHED` without delivering it. If the
consumer is unavailable, the row is deferred without spending an attempt. A successful immediate
reply is recorded before settlement; a final failure is forwarded before dead-lettering. A service
that completes later settles on acceptance and supplies its outcome separately. Rows without a
reply handle retain the ordinary delivery behavior.

### Bounded-call delivery

An ordinary `SERVICE` row with an expiry is delivered after the relay's
delivery gate has checked the wait and the claim; the handler does not read the
wait itself. The relay projects the row's expiry into the relay control. When
the actual handler declares exactly one `DispatchDeadline`, it receives
`DispatchDeadline(expiresAt, carrierId)`, built from that control only. A row
with an expiry and a reply handle whose target does not declare the parameter
is held as unresolvable: it is not sent and spends no attempt, and the expiry
sweep retires it. A propagated `DispatchDeadline` copy is removed, and a copy
that contradicts the row's expiry makes the row unresolvable. A row without an
expiry never gets the parameter.

The remainder of this section describes the reserved handler that older rows
may still use.

The service adapter contributes the reserved handler only when the outcome
consumer can authorize attempts and at least one local operation accepts a
deadline. The actual handler method must accept exactly one injected
`DispatchDeadline`. For split services, declaring the parameter on the
contract alone is insufficient. Ordinary service claims keep their scope.

1. The handler matches the entry, carrier, target, operation and scope to the
   relay control and resolved target. It requires an immediate reply handle
   and an expiry at or before the deadline. Inconsistent control defers the row.
2. It checks the wait. An already closed wait settles with skip reason
   `CLOSED`. A failed or missing answer defers the row without charge.
3. It decodes the payload and durable context and builds the request.
   A propagated deadline that conflicts with the claim defers the row.
4. It asks for fresh permission, including when preparation failed.
   A broken check defers the row. A closed or expired answer records a
   skip. A lost claim leaves the row untouched.
5. A committed send permit allows one sender call. If preparation failed,
   the handler instead consumes the permit to classify that failure.
   Permanent and exhausted failures are reported before settlement.
   Retries and recovered claims require fresh permission.

The target receives `DispatchDeadline` alongside `TransactionalMessageContext`.
The deadline comes from the claimed row. Headers cannot supply it. Ordinary
sends strip any deadline decoded from durable context. The handler omits
the deadline from reply outcomes.

The target still authenticates and authorizes the caller. A request can
arrive after expiry, so the target must guard its own effect and deduplicate
retries using the stable operation id. The relay uses fixed failure messages
for reserved rows.

#### Guarding a bounded target

The deadline is a bound, not a permission. A target that accepts
`DispatchDeadline` takes these steps on every attempt, including its own
internal retries:

1. **Authorize before anything else, including a stored result.** Require
   the service identity your `ServiceIdentityResolver` gives the exact
   `outbox-relay` origin for this operation, that origin itself, and a
   non-null `DispatchDeadline`. Read the origin from the `ContextHolder`
   before the first asynchronous step. Never trust headers, the user who
   started the workflow, workflow attribution or the scope label. Missing
   or incomplete context is a refusal. Configure the same identity on
   every node.
2. **Take the tenant from your own record.** Lock the business record in the
   effect transaction and use its tenant. Require your configured grant for
   that tenant and operation. Refuse a request tenant that differs.
3. **Deduplicate durably.** Key stored outcomes by issuer, tenant, operation
   and `operationId`, plus a business key when different visits mean the
   same action. Keep them for at least as long as a retry or manual
   replay can arrive. A repeat returns the stored result with no new effect.
4. **Guard the change in one statement.** Change the record only while it is
   open and while fresh database time (`clock_timestamp()`, not the
   transaction start) is before both `expiresAt` and the business closure.
   Commit the stored outcome with the change. The bounds come from the
   outbox database's clock. If your clock is a different one, subtract a
   verified worst-case skew, and refuse when you have no trusted bound.
5. **Refuse with a constant message.** Leave out the tenant, operation id and
   times. Map unexpected failures, such as a database error whose detail
   names a key, to the same refusal.

This assumes a trusted in-deployment event bus: no untrusted publishers,
bridges or shared buses. It covers only the guarded operation. Once an
external call is in flight, nothing here stops it, so a later external
system must enforce the cutoff itself. Make the target's tests fail when
its authorization check is removed. The framework cannot inspect handler
bodies.

## Extension Points

None beyond the `OutboxDestinationHandler` SPI already defined in `inbox-outbox-core`.
`ServiceOutboxDestinationHandler` is the concrete extension point implementation for `SERVICE`
destinations.

---

## Dagger Wiring

`TransactionalMessagingServiceModule` includes `ContextRuntimeModule` and `LoggingContextModule`.
It contributes the destination handler and declares an optional binding for the framework-internal
outcome consumer that reply-carrying rows use (`vertique-workflow-services` binds it; rows without a
reply handle never read it). `TransactionalServiceClientFactory` is a `@Singleton` with an `@Inject`
constructor and is JIT-bound — there is no `@Provides` factory method.

```java
@Module(includes = {ContextRuntimeModule.class, LoggingContextModule.class})
public abstract class TransactionalMessagingServiceModule {

    @BindsOptionalOf
    abstract OutboxOutcomeConsumer outcomeConsumer();

    @Provides @IntoSet
    static OutboxDestinationHandler serviceHandler(
            ServiceOutboxDestinationHandler handler) {
        return handler;
    }
}
```

The module also contributes the reserved bounded-call companion of the service handler (see Bounded-call
delivery). It contributes it only when the bound outcome consumer can authorize a delivery attempt and this node
hosts at least one deadline-ready operation; with any other consumer, or none, the set of handlers is exactly the
ordinary one. An application cannot supply its own handler for the reserved destination type: the relay refuses
that at startup.

Include alongside `TransactionalMessagingPostgresqlModule` and `DispatchModule`:

```java
@Component(modules = {
    VertxModule.class,
    DispatchModule.class,
    DbPostgresqlModule.class,
    DbFlywayModule.class,
    TransactionalMessagingPostgresqlModule.class,
    TransactionalMessagingServiceModule.class,
    AppModule.class
})
public interface AppComponent { ... }
```

A reply-producing call must finish within both the service `sendTimeoutMs` and the outbox relay lease; each defaults to 30,000 ms, and the relay defaults to 20 attempts. Set the send timeout below the lease. Retries run for about an hour by default; the wait timeout is the overall deadline, and a shorter timeout takes the timeout route, not `onFailure`. For longer work, use a deferred completion handle and a workflow timeout. A row settled by the wait check is `PUBLISHED` but was not delivered.
