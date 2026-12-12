# Idea Graveyard

These features were considered or removed. The [Chinese catalog](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.6.0/docs/zh/design/idea-graveyard.md)
has the full rationale. For changes between releases, see [Upgrading](../index.md#upgrades).

## Configurable failure policies

The old `failFast` switch added result states, split cancellation paths and hid
failures. Since 0.5.0, [`JoinPolicy`](../user-guide.md#join-policy) controls only
when a batch or group decides its outcome. `FAIL_FAST` cancels unfinished siblings.
`AWAIT_ALL` lets a failed or directly cancelled member end independently. Both
preserve failures for `orThrow()` and honor deadlines, `cancelOn` and parent cancellation.

- `IGNORE`, `COLLECT` and `PARTIAL` duplicate per-member results and weaken `orThrow()`.
- A custom predicate would expose internal cancellation state and run user code
  on the convergence thread. Combine `AWAIT_ALL` with `cancelOn` for custom triggers.
- [`raceK`](../user-guide.md#race-k) returns winners, so it needs its own result shape.
- An optional member flag would conflict with successful null values. For a domain
  fallback, check cancellation before returning. A fallback counts as success.
- A runtime default would silently change existing call sites.

## Fluent task orchestration

Use a terminal combine for one all-successful join. General dependency graphs,
recovery and transformations would duplicate Guava or `CompletableFuture`.
Compose the whole batch as one step at the application boundary.

## Built-in retry

Retries need a policy for backoff, idempotency, error classification, and attempt budgets. Those decisions depend on the remote system, so a generic retry engine would be misleading. Use a dedicated resilience library or implement retry in the task function.

## Intra-batch priority

Priority scheduling can starve work and conflicts with the predictable sliding-window model. If priority is required, submit separate batches or use an executor policy designed for that workload.

## Spring Boot starter

The core library is framework-neutral and targets Java 8. A starter would add Spring Boot 2.x/3.x compatibility and auto-configuration maintenance for a small amount of wiring. Explicit `ParRuntime.builder()` setup keeps the dependency boundary clear.

## Independent deadlines for batch elements

`Par.map` shares one batch deadline; it has no separate timeout per element. Group members and
combines already accept `TaskOptions.timeout(Duration)`, capped by the group's effective deadline.
A tighter member deadline cancels the group as TIMEOUT. Use a typed group for independently budgeted
work and client timeouts for individual blocking operations; do not add per-element timers to map.

## `CompletableFuture` as the public result type

Guava `ListenableFuture.addListener` requires an explicit executor.
`thenApplyAsync` without one can send blocking work to the common pool.
The kernel already uses Guava for cancellation and aggregation. Keep
[adapters](../user-guide.md#guava-and-completablefuture-interop) at the application
boundary to avoid maintaining two sets of future semantics.

## Streaming and reactive input

The API deliberately models a finite batch. Streaming, backpressure, and reactive cancellation require a different lifecycle model and are better served by Reactor or a similar framework.

## Heterogeneous task composition

Typed TaskGroup already coordinates heterogeneous Callables using names, declared types, and a
keyed `GroupValues` snapshot: `runtime.group(...).par(...).par(...).runAll()`. What remains rejected is
an untyped `invokeAll` overload family or a general dependency graph. Use the existing group for
independent typed tasks and its optional terminal combine for a single all-successful join.

## Adaptive concurrency

Automatically changing parallelism makes latency and resource behavior difficult to predict. The caller should own the concurrency limit and adjust it using application metrics and an explicit policy.

## A library-defined throwing mapper

`Par.map` takes JDK `Function`. Replacing it breaks binaries and callers passing
`Function` variables. A `ThrowingFunction` overload makes untyped lambdas ambiguous.
The kernel already runs tasks as `Callable`, so neither change improves cancellation,
deadlines or failure attribution. Wrap checked exceptions, return a domain result or
use a group member, which accepts `Callable` even in a single-member group.
The maintainer closed this direction on 2026-09-25. Only explicit direction reopens it.

## A per-submission caller-thread fallback (`runOnCallerThread`)

This option was removed before 0.3.0 and never shipped. It ran code on unexpected
threads, complicated isolation and duplicated the executor's `RejectedExecutionHandler`.
Use `MoreExecutors.newDirectExecutorService()` for inline execution or
`ThreadPoolExecutor.CallerRunsPolicy` for saturation. Both isolate the borrowed
thread's interrupt flag and submission scope. Other executors need their own
run-on-rejection wrapper. No executor handler reproduces the old throttling
at the same point in batch submission.

## An unbounded timeout factory (`unbounded()`)

`map` and `runAll` wait uninterruptibly and expose no running handle. Without a
deadline a single uncooperative task can strand its caller. Requiring a timeout
or inheritance catches a missing choice at compile time.

Set a generous bound such as `BatchOptions.timeout("nightly-rebuild", Duration.ofHours(6))`.
The scope removes its timer on settlement. Nested work can use `inheritTimeout(...)`.
Even `ChronoUnit.FOREVER.getDuration()` resolves to a finite deadline, but the
default cleanup wait can then be impractically long. Use `closeGrace(Duration.ZERO)`
to skip waiting for execution exit. Reopen only with a case where every finite
bound is harmful and a design that preserves liveness without one.

## Task progress reporting

Synchronous scopes return frozen observations. A separate observer of live counts,
percentages or heartbeats needs rules for subscriptions, replay, buffering, backpressure,
threading and retries. A 2026-11-12 survey of twelve systems also distinguished
snapshots, event streams and evidence of liveness.

Only the application knows whether skipped or retried items count. Publish counters
from task code, inspect final `TaskExitObservation` values and use [pool diagnostics](../reference/diagnostics.md)
to investigate stalls. The maintainer closed this direction on 2026-11-15.

## Automatic cancelled-task purge

A cancelled future can remain queued until a worker takes it. Since 0.3.0, the
pool owner schedules `ThreadPoolExecutor.purge()`. The old per-pool protocol for
coalescing requests, applying thresholds and ordering cleanup cost more on the
cancellation path than the stale references justified.

## Workload declarations and blocking detection (`TaskType`)

Version 0.5.0 removed 0.4's `COMPUTE`, `BLOCKING` and `UNKNOWN` labels and thread
CPU-time checks (ADR 0016). A mismatch warning caught known blocking work wired
to the wrong pool, missing hidden JDBC, logging and RPC calls. Enforcement could
reject a compute task that legitimately waits for nested work. GC, safepoints
and CPU quotas distort the ratio. Each screened execution sampled both thread
CPU time and wall time before and after the task, then updated two totals.

Use application types to distinguish pools at compile time and a detector such
as BlockHound in tests or staging. Revisit only with a cheap, reliable signal
that needs no environment-specific calibration.

## Thread-pool starvation sampling

Version 0.5.0 removed 0.4's `ParRuntime.openThreadPoolStarvationObservation(Duration)`.
It needed a control thread and several sampling intervals, reported `POTENTIAL_STARVATION`
only at close and could keep runtime services alive if left open. Early closure could
report `NO_ISSUE` before enough samples arrived.

For direct submissions, monitor pool size, active workers, queue depth and completed
tasks continuously with Micrometer `ExecutorServiceMetrics`, JMX or APM. Alert when
all workers stay busy with queued work and no completions. For scoped work,
`executorWaitReport()` records wait cycles.

## What will not be added

Distributed scheduling, persistence and cross-process deadlines belong to workflow
or RPC systems. For work stealing use `ForkJoinPool`. Kotlin already provides
structured concurrency through `coroutineScope`.
