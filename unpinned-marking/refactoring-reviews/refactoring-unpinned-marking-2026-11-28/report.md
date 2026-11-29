# Refactoring review: unpinned-marking

- Base / behavior head: 4abcfe57 / 84dfe8da
- Plan: per-lens, 4 detectors, lenses M, D, S, T; uncovered: none
- Rules read from: base
- Implementer model: claude-opus-5.5 (Claude)
- Evaluation: `gray-evaluation` complexity evidence is advisory and does not change pass/fail gates.

## Detectors

| Agent | Lenses | Reviewer | Model (served) | Family differs | Status | Findings |
|---|---|---|---|---|---|---|
| M | M | codex | zcode/GLM-5.4 (GLM-5.4) | yes (GLM) | completed | 1 |
| D | D | kiro | gpt-5.6-terra (Kiro) | yes (GPT) | completed | 0 |
| S | S | codex | zcode/GLM-5.4 (GLM-5.4) | yes (GLM) | completed | 1 |
| T | T | kiro | gpt-5.6-terra (Kiro) | yes (GPT) | completed | 0 |

Run with `detect --require-pinned` and `merge --require-pinned`; every seat `pinned`.

## Dispositions

| Merged id | Rule | Symbol | Tier (detector -> final) | Disposition | Reason |
|---|---|---|---|---|---|
| R1 | M05 | `read_seat` | T1 -> rejected | rejected | The pin rule is `model is None` on the `Seat` value itself; a `pinned` property would add a second name for the same check, and the label mapping already lives in one place (`read_seat`). |
| R2 | S02 | `merge_findings` | T0 -> T0 | reverted | Extracting `load_attempt` was behavior-preserving (tests unchanged and green) but took refactor growth to 0.314 against `limits.refactorGrowthRatio` 0.3; withdrawn per the stop rule. |

## Verification

- Script tests: pass. `verify` after R2: `growthExceeded` true, so R2 was withdrawn; no refactor commits remain.
- PIT: skipped; scripts only, outside the core-library scope.

## Proposed checks

None.

## Handoff to code review

- Review range: 4abcfe57..84dfe8da; refactor commits: none
- Settled findings code review should not re-raise: R1, R2
