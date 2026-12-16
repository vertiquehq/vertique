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
handler replies, one `JobExecutionStateTransitionListener` for persisted state changes and, when enabled, a timer that
reads the due delayed work through `JobQueueProbe`. The job modules stay independent of Micrometer; applications
choose whether to install this adapter.

The module is Alpha: its meter names, tag values and the `metrics.job` keys may change in any release, and each break
is recorded here.

## When To Use It

Add `vertique-micrometer-job` when the application runs cron or delayed jobs and wants to see throughput, reply time,
retries, recorded outcomes and, optionally, overdue work. Install `MicrometerJobModule` alongside `MicrometerModule`
and the application's job modules in the Dagger `@Component`.

The adapter may be installed without `MicrometerModule`, but the application must provide the `MeterRegistry` binding
it injects. When no `MetricsConfig` binding is present, job metrics default to enabled. When `metrics.enabled=false`,
the adapter is inert: it does not read `metrics.job`, registers no meter, starts no timer and never calls the probe.

The event meters need no database. Only queue sampling needs a `JobQueueProbe` binding; for PostgreSQL, install
`dev.vertique.job.postgresql.JobQueueProbePostgresqlModule` from `vertique-job-postgresql`.

## Core Concepts

### Event meters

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

### Queue gauges

With `metrics.job.queueSamplingEnabled=true`, one read starts with the application and another on every interval,
unless the previous read is still running. A scrape reads the last sample and does no I/O.

| Meter | Type | Tags | Reads |
|---|---|---|---|
| `vertique.job.queue.depth` | gauge | `queue` | `DELAYED` executions that are `ENQUEUED` and due, across all scopes |
| `vertique.job.queue.oldest.age` | gauge (seconds) | `queue` | how long the oldest of them had been due at the time of the sample; `0` when none was |
| `vertique.job.queue.sample.age` | gauge (seconds) | none | time since the last successful read started |
| `vertique.job.queue.sample.failures` | counter | none | failed reads, including a timeout or an incomplete result |

There is one depth and one oldest-age series for each configured queue and one for `other`. They and the sample age
are registered on the first successful read, so "never read" and "empty" look different. A failed read leaves the
previous values in place while the sample age grows. Depth and oldest age do not advance between reads. A read that
never completes blocks later reads and shows as a growing sample age. After shutdown, the result of an outstanding
read is discarded.

Every instance that enables sampling reads the same store. Prefer enabling it on one instance. When several do, drop
stale or absent series and take the maximum per queue; never sum them. Alert on missing data and on a sample age above
twice the interval separately from the backlog itself.

The cost of a read grows with the work it counts. Check the query plan and load for your table before enabling it.

## Configuration

| Key | Type | Default | Description |
|---|---|---|---|
| `metrics.job.queues` | list of strings | `[]` | Queues reported under their own name. At most 16 distinct names matching `[A-Za-z0-9][A-Za-z0-9._-]{0,62}`, case-sensitive; `other` is reserved; names starting with `eyJ`, `AKIA`, `ghp_`, `xoxb-` or `xoxp-` are rejected |
| `metrics.job.queueSamplingEnabled` | boolean | `false` | Read the due delayed work on a timer. Startup fails when `true` and no `JobQueueProbe` is bound |
| `metrics.job.queueSampleIntervalMs` | integer | `5000` | Time between two reads, in milliseconds; `1000` to `3600000` |

```json
{"metrics":{"enabled":true,"job":{"queues":["cron","mail"],"queueSamplingEnabled":true,"queueSampleIntervalMs":15000}}}
```

An invalid value or a value of the wrong type fails startup with a message that names the key and not the value.
`true`/`false` and integers are also accepted in string form, as placeholder substitution produces them. Unknown keys
under `metrics.job` are ignored. Enablement follows `metrics.enabled` from `vertique-micrometer-core`.

## Constraints And Common Mistakes

- **The meters are a fleet-wide view.** Queue gauges count work of every scope. Protect the metrics backend
  accordingly and do not serve these figures to a tenant.
- **Queue names become label values.** List only stable, non-sensitive infrastructure names. Leave the list empty when
  queue names identify tenants.
- **Common tags and cardinality limits are the host's.** `metrics.tags` and `metrics.cardinality` apply to these meters
  as to every other `vertique.*` meter and can deny series.

## Key Classes

### MicrometerJobModule

Abstract Dagger module. Install it explicitly. It contributes the interceptor and the transition listener, provides
`JobMetricsConfig`, and contributes the sampler as one `ApplicationStartupStep` (phase `AFTER_START`) and one
`ApplicationShutdownStep`. It declares `MetricsConfig` and `JobQueueProbe` as optional bindings.

### JobMetricsConfig

The validated `metrics.job` settings.

## Module Dagger Bindings

| Type | Qualifier | Description |
|---|---|---|
| `MetricsConfig` | optional | Declared for adapter enablement checks |
| `JobQueueProbe` | optional | Declared for queue sampling; resolved only when sampling is enabled |
| `JobInterceptor` | `@IntoSet` | Dispatch, wait, retry and reply meters |
| `JobExecutionStateTransitionListener` | `@IntoSet` | Transition and dead-letter counters |
| `JobMetricsConfig` | `@Singleton` | The `metrics.job` settings |
| `ApplicationStartupStep` | `@IntoSet` | Starts queue sampling when enabled |
| `ApplicationShutdownStep` | `@IntoSet` | Stops queue sampling |

The application must also provide `Vertx`, `MeterRegistry` and a `ConfigParser`. The interceptor and listener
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
| `vertique-job-core` | Provides `JobInterceptor`, `JobExecutionStateTransitionListener` and `JobQueueProbe` |
| `vertique-core` | Lifecycle steps, config parsing and `ConfigurationException` |
| `micrometer-core` | Supplies counters, timers, gauges, tags and registry APIs |
