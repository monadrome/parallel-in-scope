# Assurance report: immutable collection return types

Run 2026-12-05-immutable-accessors, head 083a9f22. The run was required because the independent
reviewer rejected the `assurance: SKIPPED` classification: narrowing `Component.members()` and
`cycle()` to `ImmutableList<ImmutableSet<ParId>>` changes generic source compatibility for callers.

## 1. Contracts the change commits to

C-001 to C-009 in `contract.md`: each narrowed accessor returns the declared Guava immutable type
with unchanged contents, order, and equality, and rejects mutation; accessors whose elements may be
null keep `List`.

## 2. Contracts lacking detail

- C-005 (`TaskGroup.members()`) and C-008 (`TaskBatch.results()`) target package-private types. The
  isolated generator found no public way to reach them, so they are not public API. The changelog
  entry at head lists both as public accessors; that is a documentation defect (item 7).
- G-1 to G-4 in `contract-gaps.md`: `TaskBatch.valuesOrThrow()` nullability, instance identity on
  repeated calls, `unexitedExecutions()` iteration order, and race failure message text.

## 3. Candidates with new evidence and their promoted contracts

| Candidate | Contract | Promoted as |
|---|---|---|
| CONTRACT-TDD-001 | C-001 | C-0014 |
| CONTRACT-TDD-003 | C-003 | C-0015 |
| CONTRACT-TDD-005 | C-004 | C-0016 |
| CONTRACT-TDD-008 | C-007 | C-0017 |
| CONTRACT-TDD-009 | C-009 | C-0018 |

## 4. Duplicate, wrong, unstable, or ineligible candidates

CONTRACT-TDD-002, 004, 006, and 007 duplicate existing tests (`candidate-status.csv` names each one).
No candidate was wrong, unstable, or lacked an oracle.

## 5. Implementation defects versus test or documentation problems

No implementation defect was found. Every candidate compiled and passed on the first run. The one
documentation problem is the changelog listing of package-private accessors.

## 6. Code fixes needed

None.

## 7. Documentation and contract additions

- Remove `TaskGroup.members()`, `TaskBatch.results()`, and `TaskBatch.valuesOrThrow()` from the
  public lists of the changelog entry.
- Consider stating the nullability of `TaskBatch.valuesOrThrow()` (G-1).

## 8. Verification status

| Check | Status |
|---|---|
| Behavior tests (candidates) | pass, 9 of 9 |
| Reverse verification | pass, 5 of 5 failed as expected and were restored |
| Promotion and regression-tests | pass, 5 promoted; metadata, clean test, and execution checks exit 0 |
| full-suite | pass |
| pit | pass, 24 of 24 killed (raw statuses all KILLED; no accepted exception) |
| consumer | pass on JDK 8, 17, 21, 25; JDK 11 left to CI |
| independent-review | pass, 2 seats, 0 findings |
| docs | pass |

## 9. Remaining uncertainty

- The consumer matrix lacks JDK 11 locally.
- The promotion agent appended `regression-tests` to the adapter's required-gate list at
  finalization, which the verifier requires once candidates are promoted.

Final gate: PASS
