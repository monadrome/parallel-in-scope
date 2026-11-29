You are one independent reviewer in the llm-review-bench benchmark.

Review the change from e4dc3e01c7970d4de2c0af6d80d22015f552da43 to 9bbeee488fddde0706e8a17e64407ad1e82c4619. The current working directory is a
read-only git worktree snapshot at the head commit. The unified diff is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/join-policy-await-all/.review-benchmark/runs/join-policy-await-all-9bbeee48-20261129-012415-ddba42/inputs/diff.patch;
the shared context is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/join-policy-await-all/.review-benchmark/runs/join-policy-await-all-9bbeee48-20261129-012415-ddba42/inputs/context.md. Do not modify the snapshot. Do not read
benchmark gold labels, adjudication records, or other reviewers' output.

Return exactly one JSON object and nothing else (no Markdown fences, no prose):

{
  "summary": "one short paragraph describing the review",
  "findings": [
    {
      "file": "repository-relative/path.ext",
      "lineStart": 123,
      "lineEnd": 130,
      "title": "short defect title",
      "trigger": "concrete input, interleaving, or condition that reaches the defect",
      "consequence": "observable failure or contract violation",
      "evidence": "code path with file:line references",
      "severity": "P0|P1|P2|P3",
      "confidence": 0.0,
      "suggestedFix": "actionable fix"
    }
  ]
}

Rules:
- Report only defects introduced or materially exposed by this change.
- Every finding must have a concrete trigger and a user-observable consequence.
- Cite repository-relative files and the line range in the head snapshot.
- confidence is a number from 0 to 1.
- At most 20 findings. Return {"summary":"...","findings":[]} when you find
  nothing; do not return an empty response or prose.
- Do not include shell commands, patches, or hidden reasoning outside the JSON object.

## Shared context (verbatim, immutable)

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
