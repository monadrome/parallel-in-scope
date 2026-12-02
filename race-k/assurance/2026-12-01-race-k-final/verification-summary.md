# Verification summary: feat/race-k at 9f1f9713

Adapter `vformation` 1.5.2. Base `7c658d0a0a0af0008dcd1e24f542a068aca06ed8`, head and final head
`9f1f971305c04deddcfe77e6e4e3905f01b07574`, clean worktree. Routes: public API/contract and
concurrency; required gates are the union of both route lists.

## Provenance of the contract and candidates

The contract was extracted and the 20 candidates were generated at `476010f6` (run
`2026-12-01-race-k`). Between `476010f6` and `9f1f9713` the contract sources
(`design/batch-race.md`, `design/sliding-window-refill.md`, `design/task-graph.md`) and the
sanitized public API view are byte-identical (checked with `cmp` and `diff -r`), so the frozen
contract and the sealed candidates are carried unchanged into this run (`inputs/carried/`,
`candidates/SEALED.sha256` verifies). Every verification phase was rerun at `9f1f9713`.

The generator ran on `gpt-5.6-sol` (GPT family; the implementer is Claude) in a fresh Kiro CLI
context, inside `/tmp/race-k-isolated-gen`, which held only `contract.md`, the AST-sanitized API
(public types, signatures, Javadoc; bodies replaced by `throw`), and a build file. It was not a git
repository and contained no production source, existing tests, hidden suite, or history.

## Real-implementation verification

| Step | Status | Evidence |
|---|---|---|
| Candidate compilation | initial `compilation failure` (Java 9+ `Stream.toList`); fixed by `adaptation-1.diff`, build integration only | `logs/candidates.log` |
| Candidates on the real implementation | 19 pass, 1 fails (`CONTRACT-TDD-010`, wrong assumption) | `logs/candidates.log` |
| Full suite with candidates | 3439 existing+candidate tests pass; the only failure is `CONTRACT-TDD-010` | `logs/full-suite-with-candidates.log` |
| Full suite without candidates | pass (`mvn test`, BUILD SUCCESS) | `logs/full-suite.log` |
| Format and docs | pass (`mvn spotless:check`, `scripts/check-doc-refs.py`) | `logs/spotless.log`, `logs/doc-refs.log` |
| Hidden contract regression job | pass (status only; suite unread) | `logs/hidden-contract-*.log` |

## Gates

| Gate | Status | Reason / evidence |
|---|---|---|
| full-suite | pass | 3420 tests at `9f1f9713` (`logs/full-suite.log`, `inputs/evidence/race-k-full-suite.txt`) |
| race-claims | pass | 31 of 31 registered claims proven at `9f1f9713` (`inputs/evidence/race-claims-summary.txt`) |
| pit | pass with accepted exception | race, token, and batch partitions at `9f1f9713`, no history input; every SURVIVED/NO_COVERAGE entry dispositioned; one `TIMED_OUT` accepted as expected mutation-induced liveness (`inputs/evidence/pit-*`) |
| independent-review | pass | 8 adversarial rounds, Kimi (`kimi-code-cn/k3.1-pro`) and GPT (`gpt-5.6-sol`) seats; all findings fixed; rounds 7 and 8 found none; round 8 approved the PIT dispositions (`inputs/evidence/review-r8-*.json`) |
| refactoring-review | pass | 6 pinned detectors; 5 findings applied, the rest dispositioned (`inputs/evidence/refactoring-review-report.md`) |
| docs | pass | doc gates and spotless pass |
| consumer | pass | runtime-consumer matrix passed locally on JDK 8, 17, 21, 25 (`inputs/evidence/consumer-matrix-local.txt`) and on JDK 8, 11, 17, 21, 25 in CI run 46798336740 at the rebased head `1d3fe964` (`logs/consumer-ci.txt`) |

PIT raw counts and dispositions are kept separately in `inputs/evidence/pit-dispositions.md`;
the `TIMED_OUT` raw status is not rewritten.
