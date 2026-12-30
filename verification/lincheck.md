# Lincheck verification

Lincheck explores interleavings for concurrent code. It complements the repeated
stress tests (`CancellationTokenBindRaceTest`) and the mutation-based
[race-claim harness](race-claims/README.md): a stress test samples a race, a
mutation proves a test is sensitive to a specific reordering, and Lincheck
searches schedules and reports a reproducible trace when an invariant breaks.

## Scope

Use Lincheck for cancellation, publication, and handoff windows that a repeated
`Thread` start/join race can miss. Current coverage:

- `CancellationToken`: cancel vs. bind, and parent-cancel vs. child-bind with a
  bound task and submission canceller. The await-all bind model separates
  the two cancellation targets. The relaxed model covers `cancelOn` vs. a commit.
- `Checkpoints`: an `onCancellation` abort and a blocking adapter's wait window
  registered while the scope commits a cancellation.
- Each invocation builds fresh state; the assertion is an invariant that must
  hold in every schedule, not a snapshot of one expected trace.

## Settings

Configure every test with the fluent setters of `LincheckSettings`, through the
shared `LincheckModels` factory in the core test package, for example
`new LincheckSettings().strategy(new ModelChecking().memoryModel(...))`. Do not
use the Kotlin builder lambda or the convenience overloads that take a memory
model or no settings. Add a new combination to `LincheckModels` instead of
building settings inline in a test.

## Memory models

`LincheckModels.sequentialConsistency()` explores interleavings only: every
field behaves as if it were `volatile`. `LincheckModels.relaxedJava()` also
explores reads of stale values that the Java Memory Model allows, so it can show
that a `volatile` or an atomic is required. Use the relaxed model for a
handshake in which each side writes its own field and then reads the other
side's, such as `cancelOn` against the commit. Its race claim
(`cancel-on-link-publication-is-volatile`) removes the `volatile`: the test fails
under the relaxed model and still passes under sequential consistency.

The relaxed model runs on Lincheck 4.0's event-structure search, which never
times out a timed park and does not wake a park spuriously. Code that leaves a
park only through its timeout hangs under it. This rules out the runner exit in
`ExecutionPhaseHintFuture.run()`, which polls `interruptDeliveryInProgress`
with `parkNanos`: under the relaxed model the unchanged code is reported as a
deadlock. Under sequential consistency the same test passes, but it also passed
with the exit wait removed, so it was not added; the existing mutation-backed
`ExecutionPhaseHintFutureTest` remains the evidence for that window.
`enablePartialOrderReduction()` selects the same search and has the same
limitation.

The await-all bind model connects separate futures for the business outcome
and the work that includes submission. This isolates the publication handshake
from the aggregate's internal listeners. The
`await-all-binding-drains-before-finished` mutation restores the old guard.
It lets a binder observe cancellation after the cancelling thread has missed
the work reference, while only the business outcome receives cancellation.

The original bind tests stay on sequential consistency. They also pass under
the relaxed model in a fraction of the time, but switching would change the
search behind the 10,000-invocation rule below, so it needs its own
deliberate-break proof first.

Do not model the whole executor or group lifecycle in Lincheck. The operation
surface is too large and the timeout machinery adds real-time behavior that the
interleaving explorer does not control. Test the narrow window instead.

## Run

```bash
mvn test-compile surefire:test@lincheck-test
```

`mvn test` also runs these tests through the same execution. Do not pass
`-Dtest=<pattern>` expecting a single run: Surefire's `test` property overrides
the excludes in every execution, so a matching class runs once in `default-test`
and again in `lincheck-test`. For a single Lincheck run use the command above.

All models use 10,000 invocations (`LincheckModels.INVOCATIONS`). An early
probe with five invocations missed a lost update that 10,000 reproduced.
Before reducing a count, prove that the smaller search still finds the race
under a deliberate break.

The await-all test uses the same sequentially consistent model as the other
bind tests. A cancelling thread can read the work reference before the binder
writes it and pause before publishing `FINISHED`. This schedule needs no stale
read. Restoring the `FINISHED` guard fails the bound-work assertion at 10,000
invocations. The relaxed search also found the defect but exceeded the time
budget on the corrected code.

The build JDK is 25. Lincheck self-attaches a Java agent; the JVM prints a
dynamic-agent warning. Add `-XX:+EnableDynamicAgentLoading` to the test JVM when
the warning is undesirable; it does not affect the result.

## JVM isolation and ByteBuddy

`*LincheckTest` classes are excluded from the default Surefire execution and run
in a separate `lincheck-test` execution with `reuseForks=false`. Lincheck and
Mockito both attach ByteBuddy agents; in a reused JVM the previously attached
Mockito agent appears inside Lincheck's instrumented code, and Lincheck's
snapshot tracker then fails on JDK module access while walking Mockito's
dispatcher. A fresh fork that never loads Mockito avoids the interaction.

The POM also pins `byte-buddy`/`byte-buddy-agent` to the version Mockito 5.24
declares. Lincheck 4.0's transitive 1.14.12 does not recognize the JDK 25
class-file version and otherwise breaks Mockito's inline mock maker even in the
default execution.

This isolation is Surefire-only. An IDE that runs the whole package in one JVM
can still put the Lincheck test after a Mockito test and reproduce the agent
interference; run the Lincheck class alone when that happens. Run `mvn test` for
the verified configuration.

## Relationship to PIT and Java 8

- Lincheck is a `test`-scope dependency; Kotlin/ByteBuddy/ASM never enter the
  published artifact or its runtime classpath.
- PIT runs its own instrumentation and must not run Lincheck tests in the same
  mutation pass. The POM's `excludedTestClasses` keeps `*LincheckTest` out of
  PIT discovery even though the default `targetTests` wildcard and
  `scripts/run-pit-core.sh` select the whole package; the mutation pass still
  uses the deterministic tests (`CancellationTokenTest`,
  `CancellationTokenBindRaceTest`). Record Lincheck results as dynamic
  interleaving evidence, not mutation evidence.
- The tests compile at release 11 and run on JDK 25, the same as the rest of the
  test suite; the library bytecode remains release 8.
