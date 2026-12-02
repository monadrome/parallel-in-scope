You are one independent reviewer in the llm-review-bench benchmark.

Review the change from ea580435418c0e4ad5fc89a967145f8ff57950be to e2006fb700383351429f4afd0af9bcce914837ac. The current working directory is a
read-only git worktree snapshot at the head commit. The unified diff is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/race-k/.review-benchmark/runs/race-k-e2006fb7-20261201-062101-6663a5/inputs/diff.patch;
the shared context is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/race-k/.review-benchmark/runs/race-k-e2006fb7-20261201-062101-6663a5/inputs/context.md. Do not modify the snapshot. Do not read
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

# Review context: feat/race-k, round 6

Range: ea580435..e2006fb7. Implementer: claude-opus-5.5 (Claude). Do NOT read verification/contract-tests/.
Round-5 findings C01 (undocumented wait-graph edge) and C02 (fail-open freeze gate) are what
this commit addresses; earlier rounds are settled.

Attack surfaces: the documentation now lists raceK as an executor-wait admission point
(design/task-graph.md, ParRuntime Javadoc, docs/en|zh/reference/diagnostics.md): accurate and
consistent? Does the hardened gate fail closed? Do the new RequestCancellationTest and
BatchInputSnapshotTest cases assert contract behavior (k validated against the frozen snapshot,
admitted token released, cancelOn link severed) and are they deterministic?
