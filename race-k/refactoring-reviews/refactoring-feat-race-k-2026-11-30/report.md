# Refactoring review: feat/race-k

- Base / behavior head: b389cec1 / 39239089 (before the rebase onto 7c658d0a; after it, behavior head 3974d822)
- Plan: sharded, 6 detectors, lenses M, C, D, S, V, T; uncovered: 7 shards over the agent limit
  (C-2 `QuorumRace`/`TaskBatch`; D-2, S-2, V-2 `Par`/`QuorumRace`; T-2 `BatchRaceFreezeOrderTest`,
  `PreparedStates`, `PublicApiSurfaceTest`; C-3 `CancellationToken`/`Par`; C-4
  `BatchRaceFreezeOrderTest`/`PreparedStates`). The whole-diff M detector covered every file for
  module smells only; the concurrency surface of those shards is passed to adversarial review below.
  Splitting would not shrink this change: it is one feature.
- Rules read from: base
- Implementer model: claude-opus-5.5 (Claude)
- Evaluation: `gray-evaluation` complexity evidence is advisory and does not change pass/fail gates.

## Detectors

| Agent | Lenses | Reviewer | Model (served) | Family differs | Status | Findings |
|---|---|---|---|---|---|---|
| M | M | codex | kimi-code-cn/k3.1-pro (k3.1-pro) | yes | completed | 3 |
| C-1 | C | kiro | gpt-5.6-sol (Kiro subscription, not gateway-routed) | yes | completed | 1 |
| D-1 | D | codex | kimi-code-cn/k3.1-pro (k3.1-pro) | yes | completed | 2 |
| S-1 | S | kiro | gpt-5.6-sol | yes | completed | 1 |
| V-1 | V | codex | kimi-code-cn/k3.1-pro (k3.1-pro) | yes | completed | 2 |
| T-1 | T | kiro | gpt-5.6-sol | yes | completed | 2 |

## Dispositions

| Merged id | Rule | Symbol | Tier (detector -> final) | Disposition | Reason |
|---|---|---|---|---|---|
| R1 | M05 | `BatchRaceResult` | T2 -> T2 | deferred | Delegating to a retained `TaskBatchResult` changes the public type's shape; open item for code review: decide whether `BatchRaceResult` exposes `elements()` instead of copying five accessors |
| R2 | M05 | `BatchRaceKTest#awaitIgnoringInterrupts` | T1 -> T1 | rejected | Conflicts with R4 on the same symbol; R9 prefers inlining the library helper over a new shared fixture across three out-of-diff tests |
| R3 | M05 | `BatchRaceKTest#RejectingExecutor` | T1 -> T1 | applied | `3b251d86`; reuses `TaskGroupTest.RejectingExecutor`; no test asserts the message |
| R4 | C04 | `BatchRaceKTest#awaitIgnoringInterrupts` | T1 -> T1 | applied | `3b251d86`; `Uninterruptibles.awaitUninterruptibly` with the same 30 s bound and `AssertionError` |
| R5 | D01 | `BatchRaceResult#BatchRaceResult` | T1 -> T1 | deferred | Over `limits.maxAcceptedFindings`; open item (remove `verifyNotNull` on the internal constructor) |
| R6 | D02 | `CancellationToken#bindRace` | T1 -> T1 | deferred | Over `limits.maxAcceptedFindings`; open item (remove `checkNotNull(race)`) |
| R7 | S03 | `TaskBatch#finishRace` | T1 -> T1 | applied | `3b251d86`; `awaitBarriersAndFreeze` shared by `finish` and `finishRace`; race wait still precedes the close-grace clock |
| R8 | V01 | `CancellationToken#bindOutcome` | T0 -> T0 | applied | `3b251d86`; `checkNotNull(timer)`, same NPE type and null message |
| R9 | V05 | `CancellationReason#quorumReached` | T0 -> T0 | applied | `3b251d86`; declaration Javadoc |
| R10 | T03 | `BatchRaceKTest#aDeadlineBeforeTheKthSuccessCancelsTheRace` | T1 -> T1 | deferred | Over `limits.maxAcceptedFindings`; open item: drive the 100 ms deadline with `ManualClock` through the package-private `ParRuntime.Builder.ticker`/`timeoutScheduler` seams |
| R11 | T02 | `BatchRaceKTest#concurrentSuccessesYieldExactlyKDistinctWinners` | T2 -> T2 | applied outside the refactor range | `e5806077` (`test:`): an oracle-strength change, not a refactoring; values now differ from indices |

## Verification

- spotless: pass
- targeted tests (guarding tests of R3, R4, R7, R8, R9; 148 tests): pass
- full `mvn test`: see delivery report (rerun after `e5806077`)
- `check-race-claims.py` (R7 touches the race freeze path): see delivery report (full matrix rerun)
- `refactoring-review.py verify`: pass; growth 0.067 of limit 0.3; `nonRefactorCommits` none;
  `oracleEdits` 3, reviewed: helper-only. They are the rewritten `awaitIgnoringInterrupts` body
  and the removed private `RejectingExecutor`; no assertion changed.
- PIT: applicable (production code changed); run as a separate delivery gate per `verification/pit.md`

## Proposed checks

None: no finding was marked mechanizable. R8 (`Objects.requireNonNull` in core) is a fixed
pattern that could become a Java-convention gate rule; the convention migrates only touched code,
so a gate would need a baseline.

## Handoff to code review

- Review range: 7c658d0a..HEAD after the rebase; refactor commits: 3b251d86
- Attack surface: behavior preservation of `3b251d86` (R3, R4, R7 are T1); the uncovered C shards
  (`QuorumRace`, `TaskBatch.finishRace`, `CancellationToken.bindRace`, `BatchRaceFreezeOrderTest`)
- Settled findings code review should not re-raise: R1-R11
