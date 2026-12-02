# Contract-first assurance report: `Par.raceK` (feat/race-k, 9f1f9713)

## 1. What the change commits to

`contract.md` freezes 21 contracts (C-001 to C-032) from `design/batch-race.md`, the sliding-window
and task-graph contracts, the public Javadoc, the user guide, and the commit `MUST:` lines:
argument validation, the win / unwinnable / external-stop decision, loser attribution
(`QUORUM_REACHED`, `ABORTED_BY_FAIL_FAST`), no handoff after the decision, nested-scope
cancellation, late deadlines, interrupt-ignoring losers, scope boundaries, the wait-graph edge,
and unchanged neighbouring operations.

## 2. Contract gaps

See `contract-gaps.md`. One needs a documentation addition (G-6): `design/batch-race.md` should
say that a deciding rejection keeps the batch shape, a `SubmissionException` whose cause is the
executor's rejection. G-7 and G-8 need no change. The pre-verification gaps (validation order,
concurrent deciding misses, observable acceptance order, cancelled-race prefix, checkpoint
timing in nested scopes) remain explicit uncertainties, and no candidate asserts them.

## 3. New evidence and promotion

New coverage that passed and was reverse-verified: CONTRACT-TDD-004 (C-003 closed runtime),
-005 (C-004 `parallelism < k` with the window cap), -009 (C-013 checked failure wrapped in
`CompletionException`), -013 (C-014 a race stopped by its enclosing scope), -018 (C-026 a won race
leaves its enclosing scope alone), -020 (C-032 vocabulary). Each fails under a contrary mutation
and the production source was restored exactly (`reverse-verification/results.json`).

New but not reverse-demonstrated: CONTRACT-TDD-003 (C-002), because the orphan inherited timeout
is rejected at two sites (G-7).

Promotion: **BLOCKED** for all six eligible candidates. The main assurance agent also
implemented the change, so a fresh assurance or maintenance context must own promotion, and root
`AGENTS.md` keeps the implementer out of `verification/contract-tests/`. The adapted candidates
are archived at `promotions/adapted-ParRaceKContractCandidatesTest.java` for that context.

## 4. Duplicate, wrong, or ineligible candidates

Duplicate coverage: 001, 002, 006, 007, 008, 011, 012, 014, 015, 016, 017, 019. Each matches an
existing test's preconditions, operations, and observations (`candidate-status.csv`). 017 reduces
to C-015 frozen-ness at the public API (G-8). Wrong assumption: 010 (the rejection throwable
type, G-6).

## 5. Failure attribution

No candidate exposed an implementation defect. The one failing candidate is a wrong test
assumption against a documented behavior. The initial compilation failure was a build-integration
difference (the sandbox compiled at release 17, core tests at release 8).

## 6. Code fixes needed

None from this run. The adversarial review rounds before this run found and fixed seven race and
attribution defects; they are recorded in the fix commit messages and `design/batch-race.md`.

## 7. Documentation to add

G-6: one sentence in `design/batch-race.md` (The decision) that the deciding rejection keeps the
batch's `SubmissionException` shape. Landed on `feat/race-k` as `7bb1c6b2` after this run.

## 8. Verification status

| Check | Status |
|---|---|
| Behavior tests (candidates) | 19 pass, 1 wrong assumption |
| Full suite | pass (3420) |
| Reverse verification | pass for 6 new-coverage candidates; 2 not demonstrated (003, 017) |
| Race claims | pass (31/31) |
| PIT | pass with accepted exception: raw `TIMED_OUT` on `QuorumRace$Tally.after`, disposition `EXPECTED_MUTATION_LIVENESS`, approved by independent review round 8 |
| Independent review | pass |
| Refactoring review | pass |
| Docs | pass |
| Hidden contract regression job | pass (status only) |
| Consumer (runtime matrix) | pass: locally on JDK 8, 17, 21, 25; all five JDKs, including 11, in CI run 46798336740 at the rebased head `1d3fe964` (`logs/consumer-ci.txt`) |
| Promotion | blocked (implementer owns this run) |

## 9. Remaining uncertainty

The JDK 11 consumer evidence comes from the rebased head `1d3fe964`, not from `9f1f9713`. The
production-source difference between them is upstream's removal of
`TaskExitObservation.enqueued()` plus Javadoc wording; no raceK source changed
(`logs/consumer-ci.txt`). Promotion of the six eligible candidates stays blocked until a
non-implementer session owns it.

Final gate: PASS WITH ACCEPTED EXCEPTIONS
