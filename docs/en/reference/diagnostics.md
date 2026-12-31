# Diagnostics

Dependency reports and task observations leave scheduling, cancellation, deadlines
and results unchanged.

## Register a pool <a id="executor-registration"></a>

[Register the physical pool](../user-guide.md#runtime-setup)
so `ParRuntime` can check its rejection handler.

An executor must run each accepted task exactly once. A silent discard leaves
the result waiting for a task that will never run.

| `ThreadPoolExecutor` handler | Effect |
|---|---|
| `DiscardPolicy` or `DiscardOldestPolicy` | `build()` rejects a pool with either visible policy. |
| `AbortPolicy` | The pool throws on rejection. Check the task result for `SUBMISSION_REJECTED`. |
| `CallerRunsPolicy` | At saturation the submitting thread runs ordinary tasks inline. After shutdown the handler silently drops work. Keep the pool open until work finishes. |

If a recognized pool tries to run a terminal combine on the submitting
thread during handoff, the guard prevents the body from running. If the
guard settles the future first, the result is `FAILED` with
`SUBMISSION_REJECTED`. If cancellation settles it first, the result stays
`CANCELLED` with its original reason. An explicitly registered direct
executor can run a combine inline.

`newFixedThreadPool` and `newCachedThreadPool` expose a `ThreadPoolExecutor`.
`newSingleThreadExecutor`, Guava's `listeningDecorator` and `ForkJoinPool` do
not expose a `ThreadPoolExecutor` rejection handler. An opaque wrapper can therefore let a combine run inline. TTL wrappers allow inspection but cause double context capture and a warning.
For one visible worker, construct the pool directly.

```java
ExecutorService reportPool = new ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
```

Once the pool reaches `corePoolSize` it offers work to the queue before growing.
A buffering queue can strand a child behind the workers waiting for it, even with
a high `maximumPoolSize`. A zero-capacity `SynchronousQueue` cannot hold that
child. If handoff fails, the pool tries to grow or invokes its rejection handler.

## Inspect executor dependencies <a id="observe-nested-work"></a>

The dependency API below requires the development build `0.7.0-SNAPSHOT`.

To check one request, use a dedicated `ParRuntime`. For example, this test checks
whether a task on the application's `ioPool` selects the same executor again.

```java
ParId io = ParId.of("io");
try (ParRuntime runtime = ParRuntime.builder().register(io, ioPool).build()) {
    service.handleRequest(runtime);
    assertThat(runtime.executorDependencyReport().dependencies())
            .noneMatch(edge -> edge.from().contains(io) && edge.to().contains(io));
}
```

A nested `runAll()` or `raceK(k)` records dependencies at admission.
Each edge goes from the caller's assigned executor to a selected executor, including
combines and declared producers of adopted futures. Top-level calls and data flow
from a member to its combine add no edges. A cycle can span requests that never
overlapped. Use it to investigate possible starvation before concluding that tasks are blocked.

- `dependencies()` lists every distinct pair. Each endpoint contains all ids registered
  for that executor object. A wrapper and its delegate are different objects.
- `cyclicComponents()` groups mutually reachable executors and includes self-loops.
  Inspect `members()` and one representative `cycle()` in dependency order. Other
  edges, including self-loops in a larger component, remain in `dependencies()`.
- A snapshot spans calls on this runtime and remains readable after close. Retaining
  it keeps the labels without retaining executors. Read the report explicitly.
  The runtime emits no cycle warning.

For example, a task on A selects B for a batch and A for the combine. The report
shows A → B and A → A even if the batch fails and the combine never starts. A task
can also run inline or be rejected. Check [executor policies](#executor-registration)
and progress metrics before interpreting a cycle. The graph misses direct submissions,
locks, unregistered endpoints and external futures without a declared producer.

## Final observations <a id="completion-snapshots"></a>

| Frozen result | Available `TaskExitObservation` snapshots |
|---|---|
| Batch `completions()` | Input order. A null slot means exit or publication was unconfirmed. |
| Group `members()` | By name. Unconfirmed entries are absent. |
| Group `terminal()` | The combine, or null if absent or unconfirmed. |

Missing snapshots stay missing. `terminationKindCounts()` and `reportString()`
still include every terminal result. Snapshots provide identity, submission,
start and end times, durations and the actual successful value, possibly null.
Never-started tasks have zero start and end times and durations.

Classify by `termination()` or `successful()`. `failure()` is null on success.
A task failure can carry the original exception, even `InterruptedException` or
`CancellationException`. Cancellation usually carries a `LeanCancellationException`
naming the reason.

## How the library reports failures <a id="library-logging"></a>

Each runtime delivers at most one announcement at a time. This covers
registration warnings, dependency recording errors and cleanup warnings.
The runtime drops overlapping announcements so a blocked logger cannot
tie up deadline workers. Shutdown does not wait for the handler.

At construction, each runtime tries to start a daemon for these records.
A request hands over a message without copying its thread locals.
If the diagnostic worker cannot start, the runtime drops announcements.
Build in a non-daemon thread group. A daemon thread group cannot host
the required deadline service, so construction there fails before starting
either worker.
A record already accepted at shutdown may finish later.

TTL inheritance is disabled. Ordinary `InheritableThreadLocal` values
from runtime construction can still reach the worker. Build the runtime
at application startup, outside requests. A custom handler should restore
the thread locals it changes before returning because it shares the
worker with later announcements.

During task submission, cancellation, result publication, cleanup and
shutdown, the library identifies each logged failure by operation and
exception class. This lets the thread report the failure even while
application code holds the exception's lock. Capture any message or stack
trace you need in your own code. Keep handlers quick because they can run
on the thread cancelling or completing a task.

The `FailurePreservingFuture` logger reports exceptions during synchronous
listener dispatch on task futures, values and observation views, including
executor refusals. The `ParRuntime` logger reports checked failures during
deadline delivery and uncaught failures as runtime service threads exit.
Route these warnings through your logging provider. Application-owned
signals and executors control their own exception handling.

The library uses `org.slf4j:slf4j-api`. Choose a provider such as Logback, Log4j2's
SLF4J binding or `slf4j-simple` on the same API line (1.7 or 2.x). An absent provider
or a 1.7 binding under 2.x can leave only a startup warning on stderr.

Configure the logger prefix `io.github.monadrome.parallelinscope`. For JUL,
`org.slf4j:slf4j-jdk14` maps `ERROR`, `WARN` and `DEBUG` to `SEVERE`, `WARNING`
and `FINE`. See [late exceptions](cooperative-cancellation.md#logging-after-cancellation)
for cancellation levels. A backend failure may lose a record but leaves results and cleanup intact.
