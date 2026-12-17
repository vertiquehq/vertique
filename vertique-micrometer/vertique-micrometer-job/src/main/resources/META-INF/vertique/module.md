<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# Micrometer Job Module

> **Status:** Alpha
> **Package:** `dev.vertique.micrometer.job`
> **Artifact:** `vertique-micrometer-job`
> **Depends on:** `vertique-micrometer-core`, `vertique-job-core`, `vertique-core`, micrometer-core

Provides the explicit Micrometer adapter for background jobs. It contributes one `JobInterceptor` for dispatches and
handler replies and one `JobExecutionStateTransitionListener` for persisted state changes. The job modules stay
independent of Micrometer; applications choose whether to install this adapter.

The module is Alpha: its meter names, tag values and the `metrics.job` keys may change in any release, and each break
is recorded here.

## When To Use It

Add `vertique-micrometer-job` when the application runs cron or delayed jobs and wants to see throughput, reply time,
retries and recorded outcomes. Install `MicrometerJobModule` alongside `MicrometerModule` and the application's job
modules in the Dagger `@Component`.

The adapter may be installed without `MicrometerModule`, but the application must provide the `MeterRegistry` binding
it injects. When no `MetricsConfig` binding is present, job metrics default to enabled. When `metrics.enabled=false`,
the adapter is inert: it does not read `metrics.job` and registers no meter. The adapter needs no database.

## Core Concepts

### Event meters

Runtime events (dispatches, handler replies and persisted transitions) are the adapter's only source of statistics. It
never queries a job store. History, retention and rates over time belong to the metrics backend. Events cannot yield
the exact backlog or the age of the oldest due job across restarts, so the adapter reports neither. Subtracting
counters cannot recover that missing information.

Each event meter is registered on its first observation. A missing series is not evidence that a worker is alive.

| Meter | Type | Tags | Observation |
|---|---|---|---|
| `vertique.job.dispatches` | counter | `type`, `queue` | every dispatch attempt, including one whose send then fails |
| `vertique.job.wait.time` | timer | `type`, `queue` | dispatch start minus the scheduled time, so an intentional delay is not included and a late cron fire is |
| `vertique.job.retries` | counter | `type`, `queue` | a `DELAYED` dispatch with an attempt number above zero |
| `vertique.job.executions` | timer | `type`, `queue`, `outcome`, `error.type` | one handler reply, from dispatch to reply, whether or not the outcome is persisted afterwards |
| `vertique.job.transitions` | counter | `type`, `queue`, `state` | one persisted state transition, tagged with the new state |
| `vertique.job.dead.letter` | counter | `type`, `queue` | the transitions whose new state is `DEAD_LETTER` |

`type` is a `JobType` name and `state` a `JobState` name. `outcome` and `error.type` occur only as `success`/`none`,
`failure`/`handler`, or `unknown`/`invalid_reply` for a reply that carried no result. `queue` is a name from
`metrics.job.queues` or `other`; with the default configuration every queue is `other`. Scope, job and execution
identifiers, handler addresses, attempt numbers, payloads, exception classes and messages are never tags.

Manual cron dispatch measures wait from admission, even though its stored schedule time is null.
A wait or reply sample is skipped when one of its two instants is missing or they are out of order; the dispatch is
still counted. A duration of zero is recorded.

### What the meters do and do not say

- Dispatch, reply and persistence are separate observations and are never joined. A successful reply whose state write
  fails is timed and produces no transition. A timeout without a reply produces a transition and no reply time.
- An untracked cron job has dispatch and reply meters only.
- A retry counts another dispatch attempt when it happens, not when it is scheduled. A new execution submitted as a
  replay starts at attempt zero and is not a retry.
- An attempt that fails and is re-enqueued in the same write is counted as `FAILED` (or `ABANDONED`), although the row
  then reads `ENQUEUED`.
- Dead letters are included in `vertique.job.transitions`; do not add the two counters together.
- Transition counters depend on the repository notifying `JobExecutionStateTransitionListener`s.
  `JobPostgresqlModule` does; a custom `JobRepository` binding must do the same or these counters stay absent.
- The meters are what a live process observed. A crash can lose observations; they are not an audit record.

## Configuration

| Key | Type | Default | Description |
|---|---|---|---|
| `metrics.job.queues` | list of strings | `[]` | Queues reported under their own name. At most 16 distinct names matching `[A-Za-z0-9][A-Za-z0-9._-]{0,62}`, case-sensitive; `other` is reserved; names starting with `eyJ`, `AKIA`, `ghp_`, `xoxb-` or `xoxp-` are rejected |

```json
{"metrics":{"enabled":true,"job":{"queues":["cron","mail"]}}}
```

When the application first resolves the enabled interceptor or transition listener, an invalid value fails
construction with a message naming only the key. Unknown keys under `metrics.job` are ignored. Enablement follows
`metrics.enabled` from `vertique-micrometer-core`.

## Constraints And Common Mistakes

- **The meters are a fleet-wide view.** They count work of every scope. Protect the metrics backend
  accordingly and do not serve these figures to a tenant.
- **Queue names become label values.** List only stable, non-sensitive infrastructure names. Leave the list empty when
  queue names identify tenants.
- **Common tags and cardinality limits are the host's.** `metrics.tags` and `metrics.cardinality` apply to these meters
  as to every other `vertique.*` meter and can deny series.

## Key Classes

### MicrometerJobModule

Abstract Dagger module. Install it explicitly. It contributes the interceptor and the transition listener and provides
`JobMetricsConfig`. It declares `MetricsConfig` as an optional binding.

### JobMetricsConfig

The validated `metrics.job` settings.

## Module Dagger Bindings

| Type | Qualifier | Description |
|---|---|---|
| `MetricsConfig` | optional | Declared for adapter enablement checks |
| `JobInterceptor` | `@IntoSet` | Dispatch, wait, retry and reply meters |
| `JobExecutionStateTransitionListener` | `@IntoSet` | Transition and dead-letter counters |
| `JobMetricsConfig` | `@Singleton` | The `metrics.job` settings |

The application must also provide `MeterRegistry` and a `ConfigParser`. The interceptor and listener
contributions are declared with `@RegisterIntoSet`; `vertique-codegen-dagger` emits the
`GeneratedRegistrationsModule` this module includes. `vertique-codegen-core` is a `provided` dependency, because
`@RegisterIntoSet` has source retention.

## Verification

```text
./mvnw -ntp -pl vertique-micrometer/vertique-micrometer-job -am verify
```

## Dependencies

| Artifact | Purpose |
|---|---|
| `vertique-micrometer-core` | Provides the application `MeterRegistry` and metrics configuration when `MicrometerModule` is installed |
| `vertique-job-core` | Provides `JobInterceptor` and `JobExecutionStateTransitionListener` |
| `vertique-core` | Config parsing and `ConfigurationException` |
| `micrometer-core` | Supplies counters, timers, tags and registry APIs |
