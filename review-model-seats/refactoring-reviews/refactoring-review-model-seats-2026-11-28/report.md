# Refactoring review: review-model-seats

- Base / behavior head: 729cb874 / 0e854c66
- Plan: per-lens, 4 detectors, lenses M, D, S, T; uncovered: none
- Rules read from: base
- Implementer model: claude-opus-5.5 (Claude)
- Evaluation: `gray-evaluation` complexity evidence is advisory and does not change pass/fail gates.

## Detectors

| Agent | Lenses | Reviewer | Model (served) | Family differs | Status | Findings |
|---|---|---|---|---|---|---|
| M | M | codex | zcode/GLM-5.4 (GLM-5.4) | yes (GLM) | completed | 1 |
| D | D | kiro | gpt-5.6-terra (Kiro subscription, not routed through Magpie) | yes (GPT) | completed | 2 |
| S | S | codex | zcode/GLM-5.4 (GLM-5.4) | yes (GLM) | completed | 1 |
| T | T | kiro | gpt-5.6-terra (Kiro subscription) | yes (GPT) | completed | 0 |

Served models for the codex seats come from `magpie usage --csv` (17 requests, all `GLM-5.4`,
status 200). `detect` reported `unpinned: []` and `snapshotModified: false`. This run is also the
first use of the new seat syntax and the read-only kiro runner. It ran on 0e854c66, before
`seat.json` existed, so a merge with the final script would report these detectors `unseated`;
the merge recorded here predates that rule.

## Dispositions

| Merged id | Rule | Symbol | Tier (detector -> final) | Disposition | Reason |
|---|---|---|---|---|---|
| R1 | M02 | `parse_seat` | T1 -> T1 | applied (ded809b3) | The (reviewer, model) pair was passed by tuple order across five sites; `Seat(NamedTuple)` makes it one value. Same change as R4. |
| R4 | S09 | `command_detect` | T1 -> T1 | applied (ded809b3) | Conflict with R1 settled as one change: both propose the same `Seat` NamedTuple. |
| R2 | D04 | `parse_seat` | T2 -> T2 | applied as a behavior fix (0f494133), not a refactor | `codex:` silently ran unpinned; failing fast is a behavior change taken before review, with a test that fails on the previous code. |
| R3 | D06 | `command_detect` | T1 -> rejected | rejected | `agent.get("model")` is reachable: a `plan.json` written by the previous script carries `reviewer` without `model`. Making the key required would turn that run into a `KeyError`. |

## Verification

- Script tests (`python3 -m unittest discover -s scripts -t scripts`): pass, 503 tests, after the refactor commit.
- `refactoring-review.py verify`: growth 0.299 against limit 0.3, not exceeded. `oracleEdits` lists
  two lines in `test_seat_parsing`; both belong to the fix commit 0f494133 (a new `codex:` case),
  not to the refactor commit, whose test assertions are unchanged. `nonRefactorCommits` lists that
  same fix commit; it stays in range because it came out of this triage and is reviewed as a
  behavior change below.
- spotless, full `mvn test`, `check-race-claims.py`: Java sources are unchanged by this branch;
  covered by the committed-tree preflight (Maven `clean install` on JDK 25 passed).
- PIT: skipped. `verification/pit.md` scopes mutation to the core library; this change touches only
  repository scripts and Markdown.

## Proposed checks

None: no finding was mechanizable.

## Handoff to code review

- Review range: 729cb874..HEAD; refactor commits: ded809b3
- Attack surface: behavior preservation of ded809b3; the behavior change in 0f494133
- Code review fix commits after this report (db227a67, 27093648, 5e2a8930, e21c908c, 6c5d8220,
  3b0d583a) are behavior fixes and get no refactoring-review run (R7: one round per change).
- Settled findings code review should not re-raise: R1, R2, R3, R4
