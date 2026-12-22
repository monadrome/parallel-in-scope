# API trade-offs <a id="idea-graveyard"></a>

Use this guide to choose an alternative when a feature falls outside the library.
For changes between releases, see [Upgrading](../index.md#upgrades).

## Failure, retries and deadlines <a id="failure-and-timeouts"></a>

### Configurable failure policies

[`JoinPolicy`](../user-guide.md#join-policy) controls only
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

### Built-in retry

Retries inside a batch element share one window slot. The scope sees
only the final outcome of the task. Let the application decide whether a request is safe to
replay, which failures qualify and how much of the remaining budget to spend.
Use a resilience library or retry inside the task. Preserve cancellation across attempts.

### Independent deadlines for batch elements

`Par.map` shares one batch deadline; it has no separate timeout per element. Group members and
combines already accept `TaskOptions.timeout(Duration)`, capped by the group's effective deadline.
A tighter member deadline cancels the group as TIMEOUT. Use a typed group for independently budgeted
work and client timeouts for individual blocking operations; do not add per-element timers to map.

### An unbounded timeout factory (`unbounded()`)

`map` and `runAll` wait uninterruptibly and expose no running handle. Without a
deadline a single uncooperative task can strand its caller. Requiring a timeout
or inheritance catches a missing choice at compile time.

Set a generous bound such as `BatchOptions.timeout("nightly-rebuild", Duration.ofHours(6))`.
The scope removes its timer on settlement. Nested work can use `inheritTimeout(...)`.
Even `ChronoUnit.FOREVER.getDuration()` resolves to a finite deadline, but the
default cleanup wait can then be impractically long. Use `closeGrace(Duration.ZERO)`
to skip waiting for execution exit. Reopen only with a case where every finite
bound is harmful and a design that preserves liveness without one.

## Task composition and results <a id="composition"></a>

### Heterogeneous task composition

Use a [typed group](../user-guide.md#task-group) for independent calls with
different result types. Read each value with its `TaskKey<T>` or combine the
`GroupValues` snapshot after all members succeed. An untyped `invokeAll`
overload would lose the connection between the declaration and its result.

### Fluent task orchestration

Use a terminal combine for one all-successful join. General dependency graphs,
recovery and transformations would duplicate Guava or `CompletableFuture`.
Compose the whole batch as one step at the application boundary.

### A library-defined throwing mapper

`Par.map` takes JDK `Function`. Replacing it breaks binaries and callers passing
`Function` variables. A `ThrowingFunction` overload makes untyped lambdas ambiguous.
The kernel already runs tasks as `Callable`, so neither change improves cancellation,
deadlines or failure attribution. Wrap checked exceptions, return a domain result or
use a group member, which accepts `Callable` even in a single-member group.
Reopen only by explicit user decision.

### `CompletableFuture` as the public result type

Guava `ListenableFuture.addListener` requires an explicit executor.
`thenApplyAsync` without one can send blocking work to the common pool.
The kernel already uses Guava for cancellation and aggregation. Keep
[adapters](../recipes.md#futures) at the application
boundary to avoid maintaining two sets of future semantics.

### Streaming and reactive input

The API deliberately models a finite batch. Streaming, backpressure, and reactive cancellation require a different lifecycle model and are better served by Reactor or a similar framework.

## Concurrency and queues <a id="concurrency"></a>

### Adaptive concurrency

Automatically changing parallelism makes latency and resource behavior difficult to predict. The caller should own the concurrency limit and adjust it using application metrics and an explicit policy.

### Intra-batch priority

Priority scheduling can starve work and conflicts with the predictable sliding-window model. If priority is required, submit separate batches or use an executor policy designed for that workload.

### A per-submission caller-thread fallback (`runOnCallerThread`)

Choose inline execution on the executor. A per-call fallback can move work
onto an unexpected thread and conflict with the executor’s rejection policy.
A direct executor runs inline. `ThreadPoolExecutor.CallerRunsPolicy` runs
ordinary tasks inline at saturation and can silently drop them after shutdown.
[Terminal combines have an inline guard](../reference/diagnostics.md#executor-registration).
Both paths use the library’s [interrupt isolation](../user-guide.md#cleanup).
An interrupt intended for the caller can be lost while it runs a task.

### Automatic cancelled-task purge

A cancelled future can remain queued until a worker takes it. Since 0.3.0, the
pool owner schedules `ThreadPoolExecutor.purge()`. The old per-pool protocol for
coalescing requests, applying thresholds and ordering cleanup cost more on the
cancellation path than the stale references justified.

## Monitoring and diagnosis <a id="observability"></a>

### Task progress reporting

Synchronous scopes return frozen observations. A separate observer of live counts,
percentages or heartbeats needs rules for subscriptions, replay, buffering, backpressure,
threading and retries.

Only the application knows whether skipped or retried items count. Publish counters
from task code, inspect final `TaskExitObservation` values and use [pool diagnostics](../reference/diagnostics.md)
to investigate stalls. Reopen only by explicit user decision.

### Workload declarations and blocking detection (`TaskType`)

Version 0.5.0 removed 0.4's `COMPUTE`, `BLOCKING` and `UNKNOWN` labels and thread
CPU-time checks. A mismatch warning caught known blocking work wired
to the wrong pool, missing hidden JDBC, logging and RPC calls. Enforcement could
reject a compute task that legitimately waits for nested work. GC, safepoints
and CPU quotas distort the ratio. Each screened execution sampled both thread
CPU time and wall time before and after the task, then updated two totals.

Use application types to distinguish pools at compile time and a detector such
as BlockHound in tests or staging. Revisit only with a cheap, reliable signal
that needs no environment-specific calibration.

### Thread-pool starvation sampling

Version 0.5.0 removed 0.4's `ParRuntime.openThreadPoolStarvationObservation(Duration)`.
It needed a control thread and several sampling intervals, reported `POTENTIAL_STARVATION`
only at close and could keep runtime services alive if left open. Early closure could
report `NO_ISSUE` before enough samples arrived.

For direct submissions, monitor pool size, active workers, queue depth and completed
tasks continuously with Micrometer `ExecutorServiceMetrics`, JMX or APM. Alert when
all workers stay busy with queued work and no completions. For scoped work,
`executorDependencyReport()` lists dependencies and cycles.

## Framework integration <a id="integrations"></a>

### Spring Boot starter <a id="spring-wiring"></a>

The core library is framework-neutral and targets Java 8. A starter would add Spring Boot 2.x/3.x compatibility and auto-configuration maintenance for a small amount of wiring. Explicit `ParRuntime.builder()` setup keeps the dependency boundary clear.

### What will not be added

Distributed scheduling, persistence and cross-process deadlines belong to workflow
or RPC systems. For work stealing use `ForkJoinPool`. Kotlin already provides
structured concurrency through `coroutineScope`.
