# PIT audit: raceK miss-ordering tests (2026-12-06)

## Applicability and scope

The change is test-only: `BatchRaceKTest` forces the order of a tolerated miss and the successes
around it, in two tests (miss before both successes; success, miss, success). It changes the
mutation evidence for `QuorumRace`, the tally that decides `raceK`, so PIT reruns against that
class (`verification/pit.md`, row "Tests or helpers that ... change mutation evidence").

- Target classes: `QuorumRace` and its nested `QuorumRace$*` (the `Tally` and `Winner` records).
- Target tests: all root-package tests, `io.github.monadrome.parallelinscope.*`, so callers of
  `raceK` outside `BatchRaceKTest` can kill mutants.
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`, and
  `VOID_METHOD_CALLS`. No exclusions beyond PIT's default `avoidCallsTo`.
- Revision `cfdd3057da4a67d5f0b3cad2889d154f6f8fe951`, JDK 25.0.4.1, PIT 1.30.2, no history input.
  The checkout held only this archive directory, untracked. Exact command and timestamps:
  `run-meta/final.txt`; raw XML `reports/final.xml`; console log `logs/final.log.gz`;
  checksums `SHA256SUMS`.

## Raw results

| Run | XML | Mutants | Raw statuses |
| --- | --- | --- | --- |
| `cfdd3057` | `reports/final.xml` | 34 | 30 KILLED, 3 SURVIVED, 1 NO_COVERAGE, 0 TIMED_OUT |

The mutant a reviewer proposed for the reachability rule (`QuorumRace.Tally.after` with
`remaining < quorum` instead of `winnerCount + remaining < quorum`) is not a PIT operator; it was
applied by hand and fails `aMissAfterAnAcceptedSuccessIsToleratedWhileKRemainsReachable` while the
miss-first test passes.

## Dispositions

- **`QuorumRace.<init>`, `VOID_METHOD_CALLS`, removed call to `Preconditions.checkArgument`
  (SURVIVED): unreachable.** The only constructor call is `Par.raceK`, which rejects `k < 1` and
  `k > size` with `IllegalArgumentException` before it builds the race, so no supported path
  reaches the constructor with an out-of-range quorum.
- **`QuorumRace.cancel`, `TRUE_RETURNS` and `FALSE_RETURNS` (SURVIVED): equivalent.**
  `QuorumRace` is package-private; its cancellation comes from
  `CancellationToken.cancelBoundWork`, which ignores the return value, and from Guava's
  cancellation propagation, which also ignores it. The closing of the tally and the `super.cancel`
  call still run under both mutants; only the unread boolean changes.
- **`QuorumRace.settledSuccessfully`, `TRUE_RETURNS` in the `ExecutionException` branch
  (NO_COVERAGE): unreachable through supported paths.** The branch runs only when a candidate's
  pinned termination future fails. `Task.pinTermination` fails it only when `settleTermination`
  throws, and `Task.termination` treats such a failure as an `AssertionError` ("task termination
  classification cannot fail"), so only a broken invariant or a VM error reaches it. Pre-existing;
  this change does not touch it.

## Overall

`pass`. Every SURVIVED and NO_COVERAGE entry has a disposition, and no mutant timed out. Earlier
iteration runs selected only `BatchRaceKTest` and omitted `VOID_METHOD_CALLS`, so they are not
comparable to this run and are not archived.
