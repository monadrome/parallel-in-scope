# PIT audit: core logging moves to slf4j-api (2026-12-05)

## Applicability and scope

Production change: every core log call moves from `java.util.logging` to `org.slf4j.Logger`, the
late-failure level choice in `ExecutionPhaseHintFuture` becomes the boolean
`acknowledgesCancellation`, and `TaskObservation` shares one quiet error-log helper. The affected
contract is the logging contract: which records appear, at which level, with which throwable, and
that a failing backend never changes a result (`adr/0017-slf4j-core-logging.md`).

- Target classes: the ten changed production classes and their nested classes:
  `AdoptedSource*`, `CancellationHooks*`, `CancellationToken*`, `ExecutionPhaseHintFuture*`,
  `ExecutorWaitGraph*`, `Par*`, `ParRuntime*`, `SlidingWindowSubmitter*`, `TaskGroup*`,
  `TaskObservation*`. The `Par*` and `TaskGroup*` patterns also match `ParId`,
  `ParRuntimeSnapshot`, `TaskGroupDefinition`, `TaskGroupReport`, and `TaskGroupResult`.
  `Checkpoints` changed only in Javadoc.
- Target tests: the seventeen core test classes that reference `java.util.logging`. Fourteen capture
  the core library's records, now SLF4J records routed through the test-scope `slf4j-jdk14`
  provider; `AwaitAllJoinPolicyTest` captures Guava's own `AggregateFuture` JUL records; and
  `TaskGroupConvergenceTest` and `ScopeTerminationOrderTest` only mute expected Guava JUL output.
  `SynchronousExecutionTest` refers to JUL by fully qualified names rather than an import.
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`,
  `VOID_METHOD_CALLS`. PIT's default `avoidCallsTo` skips calls into `java.util.logging` and
  `org.slf4j`, so neither run mutates a log call itself; removal of a log call is covered instead
  by the reverse verification below.
- Runs: the same command at the head and base revisions in `run-meta/revision`, each in a worktree
  detached at that revision, no history input, JDK 25.0.4.1, PIT 1.30.2. Later commits on the branch change
  documentation only (`git diff <head revision> HEAD -- core pom.xml .mvn` is empty), so the head run is
  fresh for its inputs. Command: `2026-12-05-slf4j-logging/run-meta/commands.sh`.

## Results

| Run | XML | Mutants | Raw statuses |
| --- | --- | ---: | --- |
| head | `reports/head.xml` | 758 | 539 KILLED, 84 SURVIVED, 109 NO_COVERAGE, 26 TIMED_OUT |
| base | `reports/base.xml` | 757 | 534 KILLED, 86 SURVIVED, 109 NO_COVERAGE, 28 TIMED_OUT |

Comparison, mutant by mutant (class, method, descriptor, mutator, description):

- Mutants on lines the change touched: ten, all `KILLED`. They are six `acknowledgesCancellation`
  mutants (negated conditionals, `true` and `false` returns; all nine of the method's mutants are
  `KILLED`), killed by `LateFailureLoggingTest`; the new `if (acknowledgesCancellation(failure))`
  branch in `run`; and the three `logQuietly` call removals in `TaskObservation`: two in
  `#failPublication`, killed by `BatchSettleAttributionTest`, and one in `#publish`, killed by
  `ExecutionPhaseHintFutureInlineTest`.
- Mutants only at base: the six `lateFailureLevel` mutants (all `KILLED`, replaced by the
  `acknowledgesCancellation` mutants above), three message-supplier lambdas that PIT could
  replace with `""` (two `KILLED`, one `SURVIVED` in `SlidingWindowSubmitter#logHandoffError`),
  and the separate `logSnapshotFailureQuietly` call (`KILLED`). Placeholders remove the lambdas.
- Every head `TIMED_OUT` mutant is also `TIMED_OUT` at base; two base timeouts are not timeouts at
  head (`ExecutionPhaseHintFuture#run` removed `releaseExecution` call now `SURVIVED`,
  `SlidingWindowSubmitter$RefillDriver#drain` boundary now `KILLED`).

## Dispositions

- Changed lines: all ten mutants `KILLED`; no disposition needed.
- Status flips on unchanged lines, all inside methods whose bodies the change shifted but did
  not alter: `ExecutionPhaseHintFuture#releaseExecution` removed `ExecutionRecord::exited`
  (`SURVIVED` to `KILLED`), `#run` removed `releaseExecution` (`TIMED_OUT` to `SURVIVED`), `#run`
  removed `LockSupport::parkNanos` (`NO_COVERAGE` to `SURVIVED`), `#skipExecutionIfPending`
  negated conditional (one `SURVIVED` to `KILLED`) and removed `releaseCallable` (`SURVIVED` to
  `NO_COVERAGE`), and `SlidingWindowSubmitter$RefillDriver#drain` boundary (`TIMED_OUT` to
  `KILLED`). The selected tests and the mutated code are the same in both runs; which selected
  test reaches these exit-path sites first depends on scheduling. None of them is on a logging
  path, so none is evidence for or against this change. Their class-wide dispositions belong to
  a full-suite run of those classes.
- Remaining `SURVIVED`, `NO_COVERAGE`, and `TIMED_OUT` mutants: identical to base (same mutants,
  same statuses). They sit outside the logging contract and reflect the narrow test selection;
  this change neither adds nor removes evidence for them.

## Reverse verification

Replacing the test-scope `slf4j-jdk14` provider with `slf4j-nop` makes the capture tests fail
(`LateFailureLoggingTest`: 14 of 15 fail; `CancellationHooksTest`: one failure and one error),
which shows the tests observe the records the library emits through SLF4J and that removing them
is detected. The provider was restored and the suite passes.

## Status

Changed-line scope: `pass` (ten of ten `KILLED`). Class-wide: `inconclusive`. The 26 raw
`TIMED_OUT` mutants match base and carry no new disposition here, and the unchanged-line survivors
need a full-suite run to classify.
