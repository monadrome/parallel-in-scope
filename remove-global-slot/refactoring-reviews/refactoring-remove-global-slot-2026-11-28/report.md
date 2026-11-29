# Refactoring review: remove-global-slot

- Base / behavior head: fb9dd43c / 48e58376
- Plan: 6 detectors, lenses M, C, D, S, V, T; uncovered: none
- Rules read from: base
- Evaluation: `gray-evaluation` complexity evidence is advisory and does not change pass/fail gates.

## Detectors

| Agent | Lenses | Reviewer | Status | Findings |
|---|---|---|---|---|
| M | M | codex: `ctrip-ada/claude-auto[1M]`, served `deepseek-v4-1-flash` | completed | 1 |
| C | C | codex (same route) | completed | 0 |
| D | D | codex (same route) | completed | 0 |
| S | S | codex (same route) | completed | 1 |
| V | V | codex (same route) | completed | 0 |
| T | T | codex (same route) | completed | 1 |

Reviewer independence: the codex adapter requested the Magpie route `ctrip-ada/claude-auto[1M]`.
`magpie usage` shows its `served_model` as `deepseek-v4-1-flash-261017`, a DeepSeek-family model,
different from the implementer (Claude Opus 5.5). The route is an alias that can swap models, which
the llm-aware rules advise against for reviews; the served model was confirmed after the run.

## Dispositions

| Merged id | Rule | Symbol | Tier (detector -> final) | Disposition | Reason |
|---|---|---|---|---|---|
| R1 | M05 | `check-verification-integrity#_GLOBAL_SLOT_REMOVAL_EXCEPTIONS` | T1 -> T2 | deferred | Rewrites every earlier removal's exception table in a CODEOWNERS-protected script; the new block follows the existing pattern. Destination: open item for a separate protected change. |
| R2 | S03 | `_GLOBAL_SLOT_REMOVAL_EXCEPTIONS` | T0 -> T2 | deferred | Same scope as R1 (the builders would also rewrite the task-state and starvation tables); merged into the R1 open item. |
| R3 | T05 | `ParRuntimeTest#validatesPoliciesNamesAndStaticGlobalInstallation` | T0 -> T0 | applied (fff165c3) | The name claimed coverage of the removed installation; the body asserts builder registration validation only. Renamed `rejectsBlankParIdsAndNullExecutors`, assertions unchanged. |

## Verification

- spotless: pass
- targeted tests: pass (full suite covers them)
- full `mvn test`: pass on the behavior commit; `mvn clean install` and the hidden contract job passed during preflight
- `check-race-claims.py`: pass (no T1 concurrency item applied)
- `refactoring-review.py verify`: pass (growth 0.016, no oracle edits, no non-refactor commits)
- PIT: the refactor commit is a test rename with no mutation sites; the behavior change's PIT run is recorded with the delivery

## Proposed checks

None.

## Handoff to code review

- Review range: fb9dd43c..fff165c3; refactor commits: fff165c3
- Attack surface: behavior preservation of fff165c3 (rename only; V2 exception recorded)
- Settled findings code review should not re-raise: R1, R2, R3
