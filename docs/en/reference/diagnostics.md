# Diagnostics

Dependency reports and task observations leave scheduling, cancellation, deadlines
and results unchanged.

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

A nested `map`, `mapAndCombine`, `raceK` or `runAll` records dependencies at admission.
Each edge goes from the caller's assigned executor to a selected executor, including
combines and declared producers of adopted futures. Top-level calls and data flow
from a member to its combine add no edges.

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
can also run inline or be rejected. Check [executor policies](executor-registration.md)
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

## Library logging

The library uses `org.slf4j:slf4j-api`. Choose a provider such as Logback, Log4j2's
SLF4J binding or `slf4j-simple` on the same API line (1.7 or 2.x). An absent provider
or a 1.7 binding under 2.x can leave only a startup warning on stderr.

Configure the logger prefix `io.github.monadrome.parallelinscope`. For JUL,
`org.slf4j:slf4j-jdk14` maps `ERROR`, `WARN` and `DEBUG` to `SEVERE`, `WARNING`
and `FINE`. See [late exceptions](cooperative-cancellation.md#logging-after-cancellation)
for cancellation levels. A backend failure may lose a record but leaves results and cleanup intact.
