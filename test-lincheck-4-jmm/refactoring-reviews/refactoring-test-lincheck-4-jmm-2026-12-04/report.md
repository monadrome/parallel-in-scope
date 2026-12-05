# Refactoring review: test/lincheck-4-jmm

- Base / behavior head: 7b9153db0ada1327ae2672f4c3ca8087172f6e9a / 90da9fd339a5c1d58b47aaab00f02681454f0aa2
- Plan: per-lens, 3 detectors, lenses M, C, T; uncovered: none
- Rules read from: base
- Implementer model: claude-opus-5.5 (Claude)
- Evaluation: `gray-evaluation` complexity evidence is advisory and does not change pass/fail gates.

## Detectors

| Agent | Lenses | Reviewer | Model (served) | Family differs | Status | Findings |
|---|---|---|---|---|---|---|
| M | M | codex | zcode/GLM-5.4 | yes (GLM) | completed | 2 |
| C | C | codex | kimi-code-cn/k3.1-pro | yes (Kimi) | completed | 0 |
| T | T | codex | zcode/GLM-5.4 | yes (GLM) | completed | 2 |

## Dispositions

| Merged id | Rule | Symbol | Tier (detector -> final) | Disposition | Reason |
|---|---|---|---|---|---|
| R1 | M05 | CheckpointsLincheckTest#join | T1 -> T2 | deferred (open item) | The invocation-count half is applied as R4. Moving `join`/`assertState` into `LincheckModels` would turn a settings factory into general test support; a separate support type is T2 by the detector's own note. Two private three-line helpers per class do not justify it now. Destination: open item, revisit when a third Lincheck class copies them. |
| R2 | M05 | PreparedStates#trackedSlot | T0 -> T0 | applied (cd46a9ca) | `trackedSlot` now registers `singleTaskScope(name)`; the expression is identical, so the single-task topology has one construction as `verification/race-claims/README.md` requires. |
| R3 | T04 | PreparedStates#singleTaskScope | T1 -> T1 | applied (cd46a9ca) | Same change as R2, reported from the T lens. |
| R4 | T04 | CheckpointsLincheckTest#abortRegisteredRacingCommitRunsExactlyOnce | T1 -> T1 | applied (cd46a9ca) | Every Lincheck test passes `LincheckModels.INVOCATIONS` (10,000), so the deliberate count in `verification/lincheck.md` has one owner. |

## Verification

- spotless: pass (`mvn spotless:apply`, then `spotless:check` clean).
- targeted tests: pass (Lincheck execution, 5 tests).
- full `mvn test`: pass (3469 default + 5 Lincheck tests).
- `check-race-claims.py`: pass. No refactor item moved a claimed statement; the five claims added by the behavior commit ran PROVEN at the behavior head.
- `refactoring-review.py verify`: pass. Growth 0.135 (limit 0.3); no non-refactor commits. One `oracleEdits` line in `PreparedStates.java` is the fixture expression moved into `singleTaskScope`, not an assertion: reviewed: mechanical delegation, identical expression.
- PIT: skipped. `*LincheckTest` classes are excluded from PIT, and the `trackedSlot` delegation builds the same scope, so no mutation evidence changed.

## Proposed checks

None. Duplicate fixture construction in `PreparedStates` is not reliably detectable by text matching.

## Handoff to code review

- Review range: 7b9153db..cd46a9ca; refactor commits: cd46a9ca
- Attack surface: behavior preservation of cd46a9ca (R2/R3 delegation, R4 constant)
- Settled findings code review should not re-raise: R1, R2, R3, R4
