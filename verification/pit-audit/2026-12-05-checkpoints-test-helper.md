# PIT audit: CheckpointsTest interrupt helper (2026-12-05)

## Applicability and scope

A test-only change to `CheckpointsTest` (`a3e55ba8` and the hardening commit after it). The edited
test `interruptAfterTheDeadlineExpiredCommitsTheTimeoutAndAcknowledgesIt` is the recorded killing
test for mutants in `Checkpoints#interrupted` and `Checkpoints#checkTake`, so mutation evidence may
have moved ("Tests or helpers that ... change mutation evidence", `verification/pit.md`).

- Target classes: `Checkpoints*`, `CancellationHooks*`, `CancellationToken`, `CancellationToken$*`, plus a
  second partition for `CheckpointCancellation*`. That class is not matched by `Checkpoints*`, and its
  `acknowledge` mutant was recorded as killed by the edited `interruptAfterTheTokenCommittedIsAnAcknowledgement`
  (`2026-11-04/reports/initial-p0034.xml`).
- Target tests: `io.github.monadrome.parallelinscope.*` (the core suite), minus the `pitest`
  profile's `excludedTestClasses` `*LincheckTest`: Lincheck attaches its own instrumentation agent
  and cannot run under PIT, so `CancellationTokenLincheckTest` checked no mutant. It passes in the
  unmutated suite.
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`,
  `VOID_METHOD_CALLS`. No other exclusions.
- Run at `d62807f5`, no history input, JDK 25.0.4.1, PIT 1.30.2. The branch was then rebased onto
  `dev/v0.6.0` as `543bf254`; `git diff d62807f5 543bf254 -- core pom.xml .mvn scripts/run-pit-core.sh`
  is empty, so the PIT inputs are byte-identical. Command: `2026-12-05-checkpoints-test-helper/run-meta/commands.sh`.
- Comparison baseline: the scope run of `2026-12-04-drop-dead-cancellation-states.md`, same scope
  and mutators, with the production classes unchanged since.

## Results

| Run | XML | Mutants | Raw statuses |
| --- | --- | ---: | --- |
| scope at `d62807f5` | `reports/scope.xml` | 237 | 213 KILLED, 7 SURVIVED, 17 TIMED_OUT |
| `CheckpointCancellation*` at `d62807f5` | `reports/checkpoint-cancellation.xml` | 1 | 1 KILLED |
| baseline (2026-12-04) | that record's `reports/scope.xml` | 237 | 215 KILLED, 7 SURVIVED, 15 TIMED_OUT |

The same 237 mutants appear in both runs. Mutant by mutant, the only status changes are two
`CancellationHooks$WaitWindow#fire` mutants, `KILLED` to `TIMED_OUT`. An earlier run at `a3e55ba8`
(iteration feedback, not final evidence) showed one of the same two flipping and a different
`WaitWindow#close` mutant going `TIMED_OUT` to `KILLED`.

## Dispositions

- No mutant lost its killer to the test change. The 50 ms deadline test no longer drives the
  empty-poll branch of `checkTake`, but `CheckpointsDeadlineTest#aRealTimeWaitThatEndsBeforeTheScopeClockReachesTheDeadlineWaitsAgain`
  covers it, and every `Checkpoints#interrupted` and `checkTake` mutant stays `KILLED`.
- `WaitWindow#fire`, `NEGATE_CONDITIONALS` on the CAS (line 206) and `VOID_METHOD_CALLS` on
  `state.set(INTERRUPTED)` (line 214): **expected mutation-induced liveness failure**, raw status
  `TIMED_OUT`. Either mutation makes `close()` spin forever, so the first test to hit it hangs until PIT's
  timeout instead of failing an assertion. In the baseline `ImmediateResultFoldTest` was the first to
  reach them; the 2026-12-04 record already notes that these two mutants are `KILLED` in the scope run and
  `TIMED_OUT` in a focused run. Which one is first is scheduling-dependent, and neither test is the edited one.
- The seven `SURVIVED` mutants are the same seven as in the baseline, with the same dispositions:
  `Checkpoints#awaitUntil` (three, equivalent), `CancellationToken#commitAncestorCancellation`
  `FALSE_RETURNS` (equivalent), `Checkpoints$Wait#begin` boundary (equivalent), `Checkpoints$Wait#ended`
  boundary (accepted residual limitation, maintainer, 2026-12-03), and `WaitWindow#close` removed `Thread::yield`
  (equivalent).
- Other `TIMED_OUT` mutants (15 of 17) are the baseline's expected liveness failures in the wait loops.

## Review

Kimi k3.1-pro and GPT-5.6-sol (families different from the Claude implementer) reviewed the hardening
commit and confirmed the assurance skip with this evidence in view.

## Status

`pass`.
