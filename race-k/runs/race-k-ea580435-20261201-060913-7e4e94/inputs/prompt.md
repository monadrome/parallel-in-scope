You are one independent reviewer in the llm-review-bench benchmark.

Review the change from a496ba158251fb3eef8aec9e205243bc4c098b76 to ea580435418c0e4ad5fc89a967145f8ff57950be. The current working directory is a
read-only git worktree snapshot at the head commit. The unified diff is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/race-k/.review-benchmark/runs/race-k-ea580435-20261201-060913-7e4e94/inputs/diff.patch;
the shared context is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/race-k/.review-benchmark/runs/race-k-ea580435-20261201-060913-7e4e94/inputs/context.md. Do not modify the snapshot. Do not read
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

# Review context: feat/race-k, round 5 (test-only commit)

Range: a496ba15..ea580435. Implementer: claude-opus-5.5 (Claude). Do NOT read
verification/contract-tests/. Rounds 1-4 findings are settled and fixed; round 4 found none.

This commit only adds tests (BatchRaceKTest, BatchRaceFreezeOrderTest) and a PreparedStates
overload, to kill PIT survivors in Par.raceWhileOpen (trackAdmission, executor-wait recording)
and TaskBatch.finishRace (awaitElementsAndSubmission).

Attack surfaces: does each new assertion actually detect its target mutation; timing
dependence or flakiness (thread state polling, latches, runtime.close() inside a test whose
@AfterEach also closes); fixture correctness; whether the tests assert contract behavior rather
than implementation detail.
