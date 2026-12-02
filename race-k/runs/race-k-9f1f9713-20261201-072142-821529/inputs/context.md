# Review context: feat/race-k, round 8

Range: ab9d4e93..9f1f9713 (1 refactor commit). Implementer: claude-opus-5.5 (Claude). Do NOT read
verification/contract-tests/. Rounds 1-7 settled; round 7 found nothing.

1. 9f1f9713 replaces the CAS loop in QuorumRace.cancel with AtomicReference.updateAndGet. Confirm it
   is behavior-preserving (including the decided case and concurrent accept), Java 8, and that
   race claim race-cancel-closes-tally still targets the close.
2. Independently review the PIT dispositions below
   against the code: for each SURVIVED/NO_COVERAGE/TIMED_OUT entry say approve or reject, with a
   reason. The TIMED_OUT entry needs your approval to count as an accepted exception; check the
   source-level liveness argument and the focused-rerun logs under
   are git-ignored and not in your snapshot).
Report any disagreement as a finding.

## PIT dispositions (verbatim)
# PIT dispositions, feat/race-k at 9f1f9713

Command: `.agents/tasks/race-k/pit/run.sh` (three partitions, fresh directories, no history input),
JDK 25.0.4.1, mutators CONDITIONALS_BOUNDARY, NEGATE_CONDITIONALS, INCREMENTS, INVERT_NEGS,
NULL_RETURNS, FALSE_RETURNS, TRUE_RETURNS, PRIMITIVE_RETURNS, EMPTY_RETURNS, VOID_METHOD_CALLS.

| Partition | Classes | Raw counts |
|---|---|---|
| race | `QuorumRace*`, `BatchRaceResult*` | KILLED 38, SURVIVED 3, NO_COVERAGE 1, TIMED_OUT 1 |
| token | `CancellationToken`, `CancellationToken$*`, `TokenOutcomes*`, `CancellationReason*` | KILLED 78 |
| batch | `TaskBatch`, `TaskBatch$*`, `Par`, `Par$*` | KILLED 97, SURVIVED 2, NO_COVERAGE 1 |

| Entry | Raw | Disposition | Evidence |
|---|---|---|---|
| `QuorumRace.<init>`: removed `checkArgument` | SURVIVED | Unreachable | The only caller, `Par.raceWhileOpen`, runs after `Par.raceK` checked `1 <= k <= size` and after the snapshot size check; the internal check guards a package-private invariant |
| `QuorumRace.cancel`: return replaced with `true` / `false` | SURVIVED (2) | Equivalent | The only caller is Guava's `setFuture` cancellation propagation from the token's future, which ignores the returned boolean; the tally close and candidate cancellation still run |
| `QuorumRace.settledSuccessfully`: catch branch returns `true` | NO_COVERAGE | Unreachable | The catch fires only when a settle pin failed, which `Task.pinTermination` reaches only if `settleTermination` throws; `TaskBatch.terminationAtSettle` treats that as an `AssertionError` (broken kernel invariant) |
| `QuorumRace$Tally.after`: negated `winnerCount + remaining < quorum` | TIMED_OUT | Expected mutation-induced liveness failure (raw status kept) | Under the mutant a truly unwinnable race never decides, so `finishRace`, which waits for the decision after every element settled, never returns. Focused reruns with the mutant applied: `BatchRaceKTest#aMissIsToleratedWhileKSuccessesRemainReachable` and `#theMissThatMakesKUnreachableDecidesWithItsOwnCause` both fail with assertion errors in 14 s and 2 s (`focused-tally/manual-*.log`); unmutated tests pass (full suite 3420/3420) |
| `TaskBatch.finishCombined`: removed `awaitElementsAndSubmission` | SURVIVED | Residual nonblocking limitation, pre-existing | Same entry accepted by the maintainer in `verification/pit-audit/2026-11-28-join-policy.md`; `finishCombined` is unchanged by this branch |
| `TaskBatch.valuesOrThrow`: negated conditional | SURVIVED | Residual nonblocking limitation, pre-existing | Same record; method unchanged |
| `TaskBatch.reportString`: negated conditional | NO_COVERAGE | Residual nonblocking limitation, pre-existing | Same record; method unchanged |

Earlier survivors fixed on this branch: equivalent race-completion branch (404f8867),
`QuorumRace.cancel` CAS-loop negation (9f1f9713), `accept` boundary at position 0 (ab9d4e93),
admission tracking, wait-graph recording, zero-grace freeze, admission-failure severing, and
snapshot-shrink release (ea580435, e2006fb7).

## Focused rerun excerpts (mutant: `>= quorum` in Tally.after)
### manual-aMissIsToleratedWhileKSuccessesRemainReachable.log
```
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.147 s <<< FAILURE! -- in io.github.monadrome.parallelinscope.BatchRaceKTest
org.opentest4j.AssertionFailedError: 
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
[INFO] BUILD FAILURE
```
### manual-impossibilityInterruptsBlockedCandidates.log
```
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.080 s -- in io.github.monadrome.parallelinscope.BatchRaceKTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.128 s -- in io.github.monadrome.parallelinscope.BatchRaceKTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
### manual-theMissThatMakesKUnreachableDecidesWithItsOwnCause.log
```
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.109 s <<< FAILURE! -- in io.github.monadrome.parallelinscope.BatchRaceKTest
Expecting actual:
Expecting actual:
[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
[INFO] BUILD FAILURE
```
