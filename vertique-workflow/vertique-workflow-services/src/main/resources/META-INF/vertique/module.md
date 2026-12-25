<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Workflow Services Module

> **Status:** Stable
> **Package:** `dev.vertique.workflow.services`
> **Artifact:** `vertique-workflow-services`
> **Depends on:** workflow-core, services, inbox-outbox-core, vertx-sql-client

`vertique-workflow-services` connects workflow service-dispatch steps to Vertique's transactional outbox and exposes a service contract for posting workflow signals.

Install this module when workflows dispatch service work or when service consumers need to signal workflow instances.

---

## What It Provides

| Component | Purpose |
|---|---|
| Service side-effect recorder | Persists `SERVICE` workflow intents to the outbox inside the workflow transaction |
| Signal service contributor | Registers the `workflow.signals.post` service contract |
| Composition validator | Fails startup when workflow service targets or outbox handlers are miswired |
| Source delivery bean | `WorkflowSignalSourceDelivery` records a correlated signal for a signal source, under the identity its envelope names, and runs a whole source plan to one disposition per message (see "Source Delivery" and "Source Plans") |

This module does not compile-depend on `workflow-postgresql` or `inbox-outbox-services`. The application composes those modules at the Dagger boundary.

---

## Service Dispatch

When a workflow reaches a service-dispatch step, the engine emits a service side-effect intent. The services module records that intent as an outbox entry. The downstream service call happens later through the outbox relay, after the transaction commits.

Recorder behavior:

- Resolve the workflow target id through `ServiceTargetResolver`.
- Require the target to be a one-payload, `Future<Void>` service operation, except that a target for a `call` (an intent that names a reply wait) may return a value.
- Write an outbox entry with workflow correlation headers: `x-workflow-id`, `x-workflow-step-sequence`, `x-workflow-definition-id`, `x-workflow-definition-scope` (the scope of the definition the instance is pinned to), `x-workflow-scope` (the scope the instance was started in), `x-workflow-step-id`, and the branch identity headers for a branch dispatch. A correlation header replaces an intent header of the same name.
- Write the outbox row in the scope the instance was started in: `scope_key` carries it alongside `x-workflow-scope`. The workflow client's `.scope(...)` or `StartCommand.startScope` selects that scope, and an instance started without one is in `default`. A target reads it from `TransactionalMessageContext.scopeKey()`. The scope is a label, not authorization: nothing checks it at publish, by id, or under a service principal. Row scope and the ambient `ScopeContext` are independent, so a handler that partitions data chooses one source, compares the other when both are present, fails on a mismatch, and authorizes access itself.
- Fail the workflow transaction on an unknown or invalid target.
- Treat a `null` intent header map as no headers, and fail the returned future with an `IllegalArgumentException` naming the key when an intent header has a `null` key or value.

The recorder must never make a live downstream call. The outbox row is the durable handoff.

### Bounded calls

For a bounded call the engine uses `DeadlineRecorder.recordBefore`. The service
recorder writes an ordinary `SERVICE` entry with `expiresAt` set to the
deadline and `timeToLive` set to the reply budget, through `OutboxService.publish`
on the caller's transaction. It keeps the same target, correlation, scope, actor
headers and reply handle as ordinary delivery. A header cannot select this route.

Use an immediate reply and a request/reply target with one payload parameter
in `ServiceMethodMeta.params()`. The actual handler must declare exactly one
injected `DispatchDeadline` in `handlerParams()`. For a split implementation,
declaring it only on the contract is insufficient.

The recorder forwards the precise admission time and expiry supplied by the
outbox. An `Admission.Elapsed` result means the cutoff was reached at the write:
the row is stored already settled as expired and is never sent. A failed write
fails the segment. The target receives `DispatchDeadline(expiresAt, operationId)`
only when its actual handler declares it. Ordinary `record` continues to work with a plain `OutboxService`.

---

## Signal Ingress

`WorkflowSignalContributor` registers the `workflow.signals.post` service contract. Service delivery uses inbox deduplication before recording the signal in the same SQL transaction through `RelayedSignals<SqlClient>` (`vertique-workflow-core`), which the engine binds. `RelayedSignals` is the public `signal` form of `TransactionalWorkflowOperations` with the same transaction guard, branch guards, carrier sanitization and checks, minus one: it is never refused by the intake limit (`WorkflowIntakeRefusedException`). The signal is already durable in the outbox, and a refusal would only spend delivery attempts until it was dead-lettered while the queue it would join is the one that must drain. The public constructor that takes `Provider<TransactionalWorkflowOperations<SqlClient>>` stays and adapts the operations it receives, so the signals it records go through the public forms, which the limit applies to; the dependency graph uses the constructor that takes `Provider<RelayedSignals<SqlClient>>`.

The endpoint's reply means the signal is **recorded**, not applied: `signal` records a `SIGNAL` command of the instance and returns,
and an executor applies it afterwards in queue order. A signal the instance does not await yet is parked and applied when the instance
reaches a wait that accepts it. The call is refused only for what recording refuses: a missing or ended instance, a name the instance's
pinned definition does not declare for the addressed wait, a payload or carrier over the record-time bounds, or an instance that already
holds `workflow.recording.maxOpenSignalsPerInstance` open signals (`WorkflowSignalLimitException`). It is never refused because the
cluster holds too many due commands: an application that signals through the outbox passes the intake limit, and its backlog is bounded
by the relay and not by the limit. A refusal rolls the inbox record back
with the transaction, so the relay retries it.

**Who is logged.** The endpoint records the signal inside the dispatch context the relay rebuilt for the delivery, and the engine
logs the signal's actor from the identity of that context (see "Who asked for a command" in the engine module reference). The
actor is never read from `WorkflowSignalRequest`, its payload or its carrier. By default the relay's identity is `SYSTEM` with the
outbox row's event type as the reason; a bound `ServiceIdentityResolver` names a service instead. The user whose transaction wrote
the outbox row is not recorded. A snapshot that cannot be verified refuses the delivery under the default
degradation policy, so no command, dedup or inbox row is written; under `CONTINUE_WITHOUT_IDENTITY` the signal is recorded with the relay's actor
like any other, and the security module's own degradation event is the record of the degradation. A graph without identity carriage logs the signal with no actor.

Signal dedup happens at two layers:

| Layer | Scope | Purpose |
|---|---|---|
| Inbox dedup | Transport delivery | Handles at-least-once outbox relay retries |
| Workflow dedup | Workflow instance | Handles duplicate logical signals |

The inbox message id must include workflow identity. A caller-provided signal dedup key alone is not globally unique.

### Explicit Durable-Context Carrier

`WorkflowSignalRequest` carries an additional `@Nullable JsonObject metadata` field — the raw
`{"context": …}` carrier document produced by `DurableMetadata.toCarrier()`. All existing factory
overloads (`instance(...)`, `branch(...)`) are preserved; new overloads accept the carrier alongside
the original arguments. A `null` carrier keeps every existing call site's behavior unchanged.

`WorkflowSignalContributor.handleSignal` decodes a non-null carrier via
`DurableMetadata.fromCarrier(...)` **inside** the `InboxService.processOnce` work supplier — not
before `pool.withTransaction` is entered — and then calls the metadata-aware 8-arg
`TransactionalWorkflowOperations.signal` overload instead of the legacy 7-arg one. This placement
has two consequences:

- **Decode failure is a failed future, not a thrown exception.** A malformed `context` section or
  namespace body raises `MalformedDurableMetadataException` (a `ValidationException` subtype),
  which propagates through the normal async error-handling path.
- **First-delivery decode failure rolls back the inbox insert.** Because the decode runs inside the
  same transaction as the inbox insert, a poison message on its first delivery never commits a dedup
  record — every redelivery re-decodes and re-fails identically. An **already-committed** duplicate
  (whose first delivery succeeded) is skipped by the dedup check before decode is attempted, so a
  legitimate duplicate delivery of a previously-successful carrier is never re-decoded.

**Security.** `WorkflowSignalEndpoint.post` is an internal-relay-only endpoint. The `metadata`
carrier is stored with the recorded signal, without its identity-snapshot namespace, and the executor binds it as the *authoritative* durable-context base for the signal's drive — it is never
populated from untrusted or end-user input, only from the relay that produced it via
`DurableMetadata.toCarrier()`. The carrier's provenance is not independently authenticated against
the caller's identity — a future revision may derive the tenant namespace from the authenticated
`SecurityContext` instead of trusting it verbatim off the carrier.

---

## Source Delivery

`WorkflowSignalSourceDelivery` is a singleton bean that records one correlated signal for a signal source, in process. It is added to the graph by `WorkflowSourceModule`, which `WorkflowServicesModule` includes. A node that only receives signals installs `WorkflowSourceModule` alone: the module needs `TransactionalWorkflowOperations<SqlClient>`, an `InboxService`, `Pool`, `Vertx` and `InboundExecutionContextScope`, and no outbox module. The inbox is required on every node that runs a source, a recording-only node included: install the inbox module with its migration and its cleanup job (`vertique-inbox-outbox-postgresql`). A graph without an `InboxService` does not compile.

**INTERNAL.** `WorkflowSignalSourceDelivery`, `SourceEnvelope`, `SourceDisposition`, `SignalSourcePlan` and `AbstractSignalSourceBuilder` are internal seams, outside the maturity promise of `vertique-workflow-services`. They are public only because a transport in another repository needs them; application code does not depend on them. The stage interfaces (`SignalStages`, `SourceStages`, `SignalTargetStage`, `KeyedTargetStage`) carry no such mark: they are the surface a transport's own builder exposes.

The caller passes resolved values only, in a `SourceEnvelope`: the transport (`kafka` or `camel`), the `SecurityContext` to record under, an optional `CorrelationContext`, the `InvocationOrigin`, and a function from a signal's resolved dedup key to its `SignalProvenance`. For each signal the bean:

- creates its own duplicated Vert.x context, from the root of the context it was called on, so a value bound on the caller's context never reaches the recording;
- installs exactly the envelope's security context, correlation (when there is one) and origin on that context through `InboundExecutionContextScope.installDispatch`, so the recorded command's actor comes from the envelope's security context, as it does for every recording, and two deliveries in flight never see each other's values;
- runs `signalByKey` or `signalByBusinessKey` in its own transaction, with the provenance built for the signal's own dedup key;
- closes the binding when the recording's future completes, whether it succeeded or failed, and also when the operations throw synchronously.

**Idempotency.** Each target of a message, one signal with its contract, signal name and narrowing scope, writes one inbox row in the transaction that records it, so a message that runs again ends as it did the first time. The identity is a 64-character digest of the logical contract, the signal, the narrowing scope and the message's dedup key. It leaves out the instance or key the signal resolved to, the position of the target in the source and the source's name, so a replay from a dead-letter topic meets the same identity.

- A target whose row exists is done: nothing is recorded and the outcome is `DEDUPLICATED`.
- Otherwise the row is inserted and the signal recorded in the same transaction. A delivery that fails, or that the node refuses, rolls the transaction back with its row, so a failed target leaves no row and its next attempt runs normally.
- A target that recorded nothing and is done, a no-match under a policy that ignores it or an empty key or lookup, commits its row in a transaction of its own, so a replay stays ignored and a later wait cannot make it record a signal. A crash between the rolled-back recording and that row leaves the message to run again; if the row cannot be written the target is retried.
- A message that `when` excludes, or whose `scope` answers empty, addresses no target and writes no row; both stages run again on a replay.
- The inbox retention (30 days by default) bounds the window: an ignored message replayed after it is treated as new. `when`, the key and payload functions, `dedupBy`, `dispatchAs` and the lookups run again on a replay, so they must have no side effects.

The returned future completes on the context the caller delivered from, after the binding is closed, and a failure from the operations reaches the caller as the same exception instance. Nothing blocks, and the bean logs no key, header or payload.

`admitting()` answers whether this node accepts new signals now, from the transactional operations. A transport that can hold a message back asks it before it delivers one: the Kafka source's dispatch gate does, so a node that refuses intake keeps its records in the topic and spends no retry.

`report(SignalSourceEvent)` tells every `SignalSourceObserver` in the `Set<SignalSourceObserver>` multibinding about an outcome. It isolates each observer: an `Exception`, `LinkageError`, `AssertionError` or `StackOverflowError` from one observer is reported by observer class and callback name, never by its message, and does not stop the others or reach the caller. A transport reports its own outcomes through it. `WorkflowSourceModule` declares the set, so an application with no observer still resolves the bean.

The bean adds no service operation and no event-bus address: only code in the application's JVM can call it. The only service entry of this module stays `workflow.signals.post`.

---

## Source Plans

A `SignalSourcePlan<T>` describes a transport-neutral signal source, and `WorkflowSignalSourceDelivery.deliver(plan, message, envelope)` runs it for one message and answers one `SourceDisposition` (`DONE`, `RETRY`, `DEFER` or `TERMINAL`, with the type of the failure that decided it). A plan is immutable. Obtain a plan builder from `SignalSourcePlan.builder(sourceName, messageType)`; a transport instead extends `AbstractSignalSourceBuilder<T, SELF, R>` with its own builder as `SELF`, adds only its own stages, and implements `build()` as `plan(sourceName)`, so every transport applies one set of construction checks. The plan exposes `sourceName()`, `lookupTimeoutMs()` and `restoresCorrelationFromHeaders()` for a transport that builds the envelope.

**Stages.** `SignalStages<T, SELF, R>` declares `when`, `scope`, `anyScope`, `dedupBy`, `lookupTimeoutMs`, `dispatchAs`, `restoreCorrelationFromHeaders`, `signal(contract, name)` and `build()`. `SourceStages` adds `onNoMatch(policy)`, the source's default. Each `signal` is followed by exactly one key source (`key`, `keyFrom`, `businessKey`, `businessKeyFrom`) and an optional `payload`; the `KeyedTargetStage` that follows offers no second key source and declares its own `onNoMatch` for that signal alone. A stage written after the first `signal` applies to the whole source.

**Construction rules.** `build()` fails with an `IllegalStateException` that names the source, never a key, for a source that declares no signal, a signal with no key source, a message type that differs from the signal's parameter type with no `payload`, a business-key signal with no `dedupBy`, `scope` beside `anyScope`, a `lookupTimeoutMs` below 1 (the default is 5000), and a signal the contract does not declare. A source with no stated message type needs a `payload` on every signal. `build()` is idempotent: it returns the same plan, and a stage called after it fails.

**Per-message order.** `deliver` runs `when`, then the dedup key (`dedupBy`, else the envelope's default), so an excluded or blank-keyed message never reaches identity; then `dispatchAs` unless the envelope's identity was contributed (an empty answer keeps the envelope's identity); then `scope`; then each signal in turn: its key, its payload, and its recording. A message's signals run one at a time, every signal is attempted, and the message's fate is the most severe of them: `DEFER` over `TERMINAL` over `RETRY` over `DONE`. A refused target (`DEFER`) outranks every failure, so a message with a refused target goes back unattempted, spends no retry and dead-letters no target; its failed targets run again and decide on a later run, once none is refused.

**Threading.** `deliver` captures its calling context once and completes on it. Every synchronous stage (`when`, `scope`, `key`, `businessKey`, `dedupBy`, `payload`) and every lookup (`keyFrom`, `businessKeyFrom`) runs on a fresh duplicate of that context with the envelope's correlation and origin bound, and the scope bound for the key stages, and no identity. `dispatchAs` runs on its own duplicate and binds nothing. An application future may complete on another context, so `deliver` returns to the captured context before it starts the next stage. `dispatchAs` and each lookup are bounded by `lookupTimeoutMs`, and a timeout counts as a failed stage. Stage functions run on the event loop and must not block.

**Outcomes and fates.** Each signal reports one `SignalSourceEvent` through `report`, and a stage that ends the message before a signal is chosen reports once with null contract and signal names.

| Cause | Outcome | Fate |
|---|---|---|
| Recorded | `RECORDED` | `DONE` |
| No match | `NO_MATCH` | `DONE`, or `RETRY` under the signal's policy |
| More than one match | `AMBIGUOUS` | `TERMINAL` |
| Duplicate receipt | `DEDUPLICATED` | `DONE` |
| `when` rejects; a key that is null or empty, or a lookup answering empty | `IGNORED` | `DONE` |
| `scope` answers empty | `SCOPE_EMPTY` | `DONE` |
| Anonymous identity, whether the envelope carried it or `dispatchAs` answered it, `WorkflowSignalActorException`, or `SignalSourceRefusal` from `dispatchAs`, also when wrapped in another exception | `REFUSED_IDENTITY` | `TERMINAL` |
| A key, scope or payload the type or database refuses (blank, over 255 characters, NUL, SQLSTATE class `22`); a payload that cannot be encoded as JSON; a null or blank dedup key | `INVALID_INPUT` | `TERMINAL` |
| `WorkflowSignalLimitException` | `LIMITED` | `RETRY` |
| `WorkflowIntakeRefusedException` | `LIMITED` | `DEFER` |
| `WorkflowInvalidPayloadException` (oversized payload) | `OVERSIZED` | `TERMINAL` |
| A stage that throws before it returns | `STAGE_FAILED` | `TERMINAL` |
| A lookup or `dispatchAs` future that fails or times out; any other failure, such as a database outage | `STAGE_FAILED` | `RETRY` |

`DEFER` means the message is fine and the system is busy: a transport delivers it again without spending a retry, or treats it as `RETRY` when it has no way to wait.

`UNDECODABLE` is raised and reported by a transport itself. A failed stage is forwarded by exception class only, a `SignalSourceRefusal` by its `errorType()` alone, a refused input by the refusing exception's class, and a blank dedup key as `BlankDedupKey`; a message, which can hold the key, is never logged, put in a disposition or put in an event.

**Identity log.** When the identity in force is not a system identity and a message ends without recording a command, at any stage and for any outcome except `RECORDED`, `DEDUPLICATED` and `IGNORED` (no match, ambiguity, a limit, a refusal, an empty scope, a refused key, scope or payload, or a failure), `deliver` writes one log record naming the actor id, contract, signal and outcome, because no command row then shows who attempted it. An outcome reached before a signal is chosen names no contract or signal. The actor id is logged as supplied; the key and the message are never logged. A system identity writes none.

---

## Required App Wiring

An app that uses service-dispatch workflows needs the workflow services module plus transactional messaging modules:

```java
@Singleton
@Component(modules = {
    WorkflowCoreModule.class,
    WorkflowPostgresqlModule.class,
    WorkflowServicesModule.class,
    TransactionalMessagingPostgresqlModule.class,
    TransactionalMessagingServiceModule.class,
    DbPostgresqlModule.class,
    DbFlywayModule.class,
    AppModule.class
})
public interface AppComponent {
    WorkflowOperations workflowOperations();
}
```

`TransactionalMessagingServiceModule` is required for the `SERVICE` outbox destination handler. Without it, service-dispatch intents cannot be delivered after commit.

`WorkflowOutboxComposeValidator` is a per-plan `WorkflowDefinitionValidator` that `WorkflowServicesModule` contributes into the registry's validator set, so the registry runs it once for every plan it builds, at startup and for a definition loaded or published later. A plan that dispatches to a service (a service-dispatch or compensation step) is refused when no `SERVICE` outbox handler is bound, or when a target id does not resolve or has the wrong shape (`@OneWay`, a return type other than `Future<Void>` for an ordinary dispatch or a return type that differs from a reply wait, other than one payload parameter).

For a bounded call the validator also checks the immediate reply and the actual
handler's deadline parameter. Other ready targets cannot satisfy that check. A
bounded call is an ordinary expiring `SERVICE` row, so it needs the same `SERVICE`
handler as any other dispatch.

A graph whose plans dispatch to no service starts without a `SERVICE` handler.
A failed check aborts startup for a code plan or refuses publication for a document.
The `IllegalStateException` identifies the failed rule. For a bounded call, locate
the target using the definition, version and step. Deadline-specific diagnostics
omit the target id.

The validator is no longer a `ComposeValidator`, no accessor is needed on the component, and `OutboxSideEffectRecorder` no longer takes it as a constructor dependency. Its two-argument constructor takes the outbox destination handlers and the `ServiceTargetResolver` and supports plans without replies. For reply plans, use its constructor that also takes the shared `WorkflowTypeNames` index; the application graph supplies it automatically.

---

## Extension Points

| Extension point | Purpose |
|---|---|
| `@WorkflowRecorders` | Receives the service side-effect recorder |
| `ServiceContractContributor` | Receives the workflow signal service contract |
| `ServiceTargetResolver` | Resolves stable workflow service target ids |
| `OutboxDestinationHandler` | Delivers outbox entries after commit |

Applications normally provide service contracts and destination handlers; this module provides the workflow bridge.

---

## Operational Notes

- Service dispatch is transactional. If the workflow transaction rolls back, no downstream service call is published.
- Unknown or shape-incompatible service targets fail startup or the workflow transition; there is no best-effort relay.
- The module boundary is intentionally narrow. `workflow-services` consumes core SPIs and messaging-core APIs, but the app decides which persistence and relay modules are installed.

---

## Dependencies

- **workflow-core** - workflow side-effect recorder SPI and transactional signal operations.
- **services** - service contract contribution and target resolution.
- **inbox-outbox-core** - outbox and inbox APIs; a signal source writes its inbox rows through `InboxService`.
- **vertx-sql-client** - `SqlClient` appears in public integration signatures.

When a service intent names a reply wait, the outbox recorder accepts a value-returning target, writes its opaque wait handle in the row’s delivery metadata, never in or forwarded as a header, and uses the workflow instance ID as its aggregate ID. A call that completes later also carries its completion mode. An ordinary dispatch continues to require a void target. Reply rows of an instance run alongside each other, wait behind earlier rows without a reply handle, and hold later rows without a reply handle until they settle. Rows without a reply handle include ordinary dispatches, compensations and workflow events; an earlier event row held by a broker outage delays reply calls. A reply row deferred because no node has the consumer also holds later rows without a reply handle. This is a delivery barrier, not proof of business completion: a `completesLater` call releases it when accepted.

A reply call is recorded by the in-process reply consumer in a separate transaction under the internal system identity, with the outbox correlation and provenance. A closed wait settles its row without another service call; a duplicate also settles without recording again. A reply that finds no open wait it may answer (the wait timed out, its cutoff passed, or the opposite outcome was already recorded) is reported as `late`, never as `stale`, and adds a `REPLY_LATE_IGNORED` entry to the instance history in the same transaction: the wait id, `success` or `failure`, and `relay` or `completion`, never the value or the handle. `stale` is reported only by the pre-send check below. A reply that cannot be recorded as a payload takes the failure route with `REPLY_REFUSED`.

For a row with an expiry, the outbox relay's delivery gate asks the reply consumer whether the wait is still open
(`awaits`, one unlocked read in a short transaction under the internal system identity) and then checks the claim in
the outbox. A closed wait settles the row as skipped without a service call; an expired row settles the same way. A
failed check sends nothing and charges one retryable attempt. Ordinary replies and completions keep their existing
behavior.

A call marked `completesLater()` must target a `Future<Void>` service and declare a timeout; its reply type is independent of the service return type. The service stores the latest `TransactionalMessageContext.replyHandle()` and completes it through `OutboxReplies`. Completions run in their own transaction on a fresh context, under the caller's non-anonymous identity or the internal system identity when none is present, and return to the caller's context. A caller's degraded identity marker is retained. They require no outbox row and can run after restart. The handle is a bearer value and must be protected.

Every node handling a reply-producing service target, or completing a deferred handle, installs `WorkflowServicesModule` and reaches the workflow database. The reply consumer runs in process; it cannot forward a plain call (one without `completesLater`) to another node.
