# Diagnostics

The runtime ships one diagnostic, the executor wait report, plus per-task telemetry frozen into
results. Both only observe; they never change admission, queueing, rejection, cancellation,
deadlines, or outcomes.

## Observe nested work

Every `ParRuntime` records, always and without a scope, which of its registered executors synchronously wait for which. A task execution that calls `map`, `mapAndCombine`, `raceK`, or `runAll` waits for every unit it admits; when the awaited unit runs on a starvation-prone pool, that is a wait from the execution's pool to that pool. A combine only consumes its inputs, so it adds no wait of its own, and a top-level call has no waiting pool. When the recorded waits first form a cycle — a pool waiting on itself included — the runtime logs one `WARN` record from a runtime-owned thread, never from the submitting one.

Read the current state at any time, for example at the end of a test:

```java
ParRuntime runtime = ParRuntime.builder().register(ParId.of("io"), ioPool).build();
service.handleRequest();
assertThat(runtime.executorWaitReport().cyclicComponents()).isEmpty();
```

`cyclicComponents()` lists each cyclic strongly connected component: its `members()` and one concrete `cycle()` in wait order. A component's `toString()` is count-only — member, cycle, and witness counts — so logging a report never expands configured labels; the task units observed behind each wait stay internal to the library. Each executor appears as the set of every `ParId` it is registered under — two ids naming one pool are one executor, and a name alone never makes a cycle.

The report accumulates for the runtime's lifetime, so it is a structural risk signal, not a deadlock proof: a cycle may join waits from unrelated requests that never overlapped — which is exactly how two requests on two bounded pools starve each other — and a pool with headroom may never starve. An empty report says nothing about external futures not adopted with a producer `Par`, direct executor submissions, locks, opaque or unregistered executors, or other runtimes. A wait is attributed to the executor its unit was submitted to; when `CallerRunsPolicy` runs an execution inline, the blocked thread may belong to another pool. The warning is best effort — a failing logging handler may drop it — while the report is always available. For a verdict on one piece of code, run it against a dedicated `ParRuntime`.

Work submitted directly to a pool, such as `pool.execute(handler)`, records no wait, so this report
cannot see it. Watch such pools with your metrics stack's executor gauges (pool size, active
workers, queue depth, completed tasks): a full pool with a growing queue and no completions is
the symptom to alert on.

## Final observations {#completion-snapshots}

Batch `completions()` is an input-ordered list of available final TaskExitObservation snapshots; a null
entry means final publication was not confirmed. Group `members()` contains available snapshots
keyed by member name, and `terminal()` is the available combine observation or null.
All observations contain identity, submit/start/end times, duration, termination, failure, and
actual successful values. Never-started tasks have zero start/end times. Missing observations stay missing
in the frozen result; no pending business future is returned. Batch and group
`terminationKindCounts()`/`reportString()` still include every terminal task, regardless of missing observations.

`failure()` carries the detail, not the verdict. A successful task always reports null. Every
non-success termination can carry a throwable: the execution-thrown exception for a user-code
failure — including an `InterruptedException` or `CancellationException` the execution raised
itself — and, for cancellation-attributed endings such as `DEADLINE_EXCEEDED` and
`ABORTED_BY_FAIL_FAST`, normally a `LeanCancellationException` naming the reason. Read
`successful()` or `termination()` to classify the task.

## Library logging {#library-logging}

The library logs through the SLF4J API (`org.slf4j:slf4j-api`) and ships no logging backend:
your application's SLF4J provider, such as Logback, Log4j2's SLF4J binding, or `slf4j-simple`,
receives its records. Each class logs under its fully qualified name, so every logger name starts
with `io.github.monadrome.parallelinscope`; configure that prefix in your backend to route,
filter, or mute all library records. Records use `ERROR`, `WARN`, and `DEBUG`. `DEBUG` marks
expected outcomes, such as an exception that cancellation caused
([logging after cancellation](cooperative-cancellation.md#logging-after-cancellation)).
Some records, such as the executor wait warning, are written from a runtime-owned thread rather
than the thread that caused them.

With no SLF4J provider on the classpath, SLF4J prints a warning to standard error at startup
and drops every record, including the library's warnings. Add a provider to see them. The library calls only the
classic SLF4J API, which the 1.7 and 2.x lines share. Keep `slf4j-api` and your provider on the
same line: a 2.x `slf4j-api` with a 1.7-era binding, such as Logback 1.2, also drops every record.

Logging is best effort: a failing backend never changes a task result, cancellation, or cleanup,
but it can lose the record. Read facts you depend on from reports and observations, not from log
lines.

To keep library records in JUL instead, use `org.slf4j:slf4j-jdk14` as the provider; it maps
`ERROR` to `SEVERE`, `WARN` to `WARNING`, and `DEBUG` to `FINE`.
