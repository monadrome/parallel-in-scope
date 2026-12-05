# Refactoring review: immutable-public-accessors

- Base / behavior head: 4caf266e / e7451663
- Plan: per-lens, 6 detectors, lenses M C D S V T; uncovered: none
- Rules read from: base
- Implementer model: claude-opus-5.5 (Claude)
- Evaluation: `gray-evaluation` complexity evidence is advisory and does not change pass/fail gates.

## Detectors

| Agent | Lenses | Reviewer | Model (served) | Family differs | Status | Findings |
|---|---|---|---|---|---|---|
| M | M | kiro | gpt-5.6-sol | yes | rerun-completed | 2 |
| C | C | codex | kimi-code-cn/k3.1-pro | yes | rerun-completed | 0 |
| D | D | kiro | gpt-5.6-sol | yes | rerun-completed | 1 |
| S | S | codex | kimi-code-cn/k3.1-pro | yes | rerun-completed | 0 |
| V | V | kiro | gpt-5.6-sol | yes | rerun-completed | 0 |
| T | T | codex | kimi-code-cn/k3.1-pro | yes | rerun-completed | 0 |

The first plan seated `codex:zcode/GLM-5.4`; M and D failed twice on the ZCode 5-hour usage
limit. The run was re-planned with `--force` on Kimi and `gpt-5.6-sol` (the llm-aware fill when
Kimi and GLM cannot both be used), and all six detectors ran again. The first round's S finding
(shared `terminationKindCounts` helper) did not recur in the second round; it is the same area as
R2 below.

## Dispositions

| Merged id | Rule | Symbol | Tier (detector -> final) | Disposition | Reason |
|---|---|---|---|---|---|
| R1 | M05 | `BatchRaceResult#BatchRaceResult` | T1 -> T1 | applied (33148cc2) | Retains the `TaskBatchResult` and delegates `results`, `completions`, `unexitedExecutions`, `executionExitConfirmed`, and the batch name; the same instances are returned, so behavior is identical. Guarded by `BatchRaceFreezeOrderTest`, `BatchRaceKTest`, `TaskBatchResultTest`. |
| R2 | M05 | `TaskGroupResult#terminationKindCounts` | T1 -> T2 | deferred (open item) | Delegating to `TaskGroupReport#terminationKindCounts` is equivalent only if the convergence-time report snapshot and the post-exit frozen results always carry the same termination kinds; `TaskGroup.finish()` builds them at different times and the guarding tests do not establish the equivalence. Pre-existing duplication, outside the requested change. |
| R3 | D10 | `BatchRaceResult#BatchRaceResult` | T1 -> T1 | applied (33148cc2) | The only caller passes `QuorumRace#winnerIndices()`, a fresh `ImmutableList`; the parameter now takes `ImmutableList<Integer>` and stores it without the redundant `copyOf`, matching the stored-parameter convention. |

## Verification

- spotless: pass.
- targeted tests (`BatchRaceFreezeOrderTest`, `BatchRaceKTest`, `TaskBatchResultTest`): pass, 54 tests.
- full `mvn test`: pass on rerun (3469 + 5 Lincheck). The first full run failed once in
  `BatchRaceKTest.aMissIsToleratedWhileKSuccessesRemainReachable`: the failing candidate was
  cancelled with `QUORUM_REACHED` before it threw, because the two successes won first under
  full-suite load. The refactor returns the same instances and does not change scheduling; 25
  isolated runs under CPU load passed on both base and head. Recorded as a pre-existing timing
  assumption in that test.
- `check-race-claims.py`: skipped; no T1 item touches a concurrency route.
- `refactoring-review.py verify`: pass (growth 0.2 of limit 0.3, no oracle edits, no non-refactor commits).
- PIT: focused run on `BatchRaceResult*` with `BatchRace*` and `TaskBatchResultTest*`, core
  mutators including `VOID_METHOD_CALLS`, no history: 7 generated, 7 killed. The other changed
  classes change only declared types and add or remove no mutation sites.

## Proposed checks

None; no finding was marked mechanizable.

## Handoff to code review

- Review range: 4caf266e..HEAD; refactor commits: 33148cc2
- Attack surface: behavior preservation of 33148cc2 (R1, R3)
- Settled findings code review should not re-raise: R1, R2, R3
