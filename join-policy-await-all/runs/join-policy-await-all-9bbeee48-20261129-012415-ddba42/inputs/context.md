# Review context, round 4 (lightweight): commits after the last review

Range: e4dc3e01 .. 9bbeee48 on branch feat/join-policy-await-all (PR #88). Commits:

- 01843060 `docs: rewrap the JoinPolicy class Javadoc` (whitespace only).
- 0bdf74f8 `docs: record the kept ABORTED_BY_FAIL_FAST name as a rejected rename`
  (design/cancellation-propagation.md section 1.1).
- 8259fcb0 `docs: archive join-policy PIT evidence` (verification/pit-audit/2026-11-28-join-policy*).
- ffea2220 `chore: record delivery join-policy-await-all` (ledger/).
- 9bbeee48 `test: confirm execution exit for a settled group without a combine` (one new test in
  TaskGroupExecutionExitTest, killing a TIMED_OUT PIT mutant in TaskGroup#prepare).

Check: accuracy of the PIT record against its XML (counts, the claim that every non-killed entry
is on an unchanged line), the rejected-rename text, the new test's determinism and that it detects
a wrong execution-exit slot count for a group without a combine, and the ledger record's fields.
Also confirm that none of these commits changes library behavior, so an assurance run frozen at
9bbeee48 covers the semantic diff. Do not read `verification/contract-tests/`.
