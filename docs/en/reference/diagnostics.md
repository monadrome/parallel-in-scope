# Diagnostics

Wait reports and task observations leave scheduling, cancellation, deadlines
and results unchanged.

## Observe nested work

Use a dedicated `ParRuntime` to test one request. The application owns `ioPool`.

```java
try (ParRuntime runtime = ParRuntime.builder().register(ParId.of("io"), ioPool).build()) {
    service.handleRequest(runtime);
    assertThat(runtime.executorWaitReport().cyclicComponents()).isEmpty();
}
```

A nested `map`, `mapAndCombine`, `raceK` or `runAll` records a wait from the caller's
executor to each [starvation-prone pool](executor-registration.md) it awaits.
Top-level calls and data dependencies into a combine add no waits.

- `cyclicComponents()` lists each cyclic strongly connected component, including
  self-loops. Inspect `members()` and one `cycle()` in wait order. Aliases of the
  same executor form one node. `toString()` shows counts only. Witnesses stay internal.
- Waits accumulate across requests for the runtime's lifetime. A cycle signals
  deadlock risk. The waits may never overlap, or workers may still be available.
  Each new cyclic component triggers an asynchronous `WARN`. Check the report
  even if the log is missing.
- The graph uses the assigned pool, even when `CallerRunsPolicy` borrows a thread.
  It misses locks, other runtimes, unregistered or opaque pools, external futures
  without a declared producer and direct submissions. For the latter, alert on a
  full pool with active workers, a growing queue and no new completions.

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

## Library logging

The library uses `org.slf4j:slf4j-api`. Choose a provider such as Logback, Log4j2's
SLF4J binding or `slf4j-simple` on the same API line (1.7 or 2.x). An absent provider
or a 1.7 binding under 2.x can leave only a startup warning on stderr.

Configure the logger prefix `io.github.monadrome.parallelinscope`. For JUL,
`org.slf4j:slf4j-jdk14` maps `ERROR`, `WARN` and `DEBUG` to `SEVERE`, `WARNING`
and `FINE`. See [late exceptions](cooperative-cancellation.md#logging-after-cancellation)
for cancellation levels. A backend failure may lose a record but leaves results and cleanup intact.
