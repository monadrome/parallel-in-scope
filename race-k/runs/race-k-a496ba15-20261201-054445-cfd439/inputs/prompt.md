You are one independent reviewer in the llm-review-bench benchmark.

Review the change from a7c2fe70d78ff0183be9d631aa55f79d8bccfa5b to a496ba158251fb3eef8aec9e205243bc4c098b76. The current working directory is a
read-only git worktree snapshot at the head commit. The unified diff is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/race-k/.review-benchmark/runs/race-k-a496ba15-20261201-054445-cfd439/inputs/diff.patch;
the shared context is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/race-k/.review-benchmark/runs/race-k-a496ba15-20261201-054445-cfd439/inputs/context.md. Do not modify the snapshot. Do not read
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

# Review context: feat/race-k, round 4

Range: a7c2fe70..a496ba15 (1 fix commit). Implementer:
claude-opus-5.5 (Claude). Live contracts: design/batch-race.md, design/sliding-window-refill.md.
Do NOT read verification/contract-tests/.

## Settled round-1 findings (baseline; verify the fixes, do not re-raise)
- C01: refill handed off after the decision -> SlidingWindowSubmitter.RefillDriver.handoff now
  checks the batch token (also affects map fail-fast).
- C02: losers interrupted before child tokens learned of the win -> QuorumRace.decide commits,
  completes (token future -> child tokens), then cancels losers.
- C03: cancellation left the tally open -> QuorumRace.cancel closes the tally first.
- C04: O(k^2) winner copies -> linked chain.
- C05: ScopeTermination SUCCESS Javadoc.
- 404f8867: the race completes with null however it was decided (PIT equivalent mutants).
- Refactoring-review R1-R11 dispositions are settled.

- Round 2 C01: a decision after a held cancel() skipped the cascade -> the race commit always
  returns the loser cancellation.
- Round 2 C02: a losing deadline cancelled before the race notified children -> for races a
  losing deadline cascades only once the race is done (bindOutcome's losingTimerCascades);
  ordinary batches unchanged.

- Round 3 C01: race::isDone precedes child-token propagation -> a race's losing deadline never
  cascades (bindRace passes () -> false); the winning transition always cancels.

## Attack surfaces for this round
1. The round-2 fixes and any interleaving they open (e.g. race::isDone read by a stale timer; a
   race that never completes; double cancellation), then the earlier fixes: QuorumRace.decide ordering (set(null) before
   cancelLosers: does anything read token/candidate state between them? finishRace? children?),
   QuorumRace.cancel override vs AbstractFuture.cancel/setFuture propagation, closed tally vs a
   concurrent deciding CAS, the window token check vs claims already in flight and vs AWAIT_ALL
   (COMPLETED) and map fail-fast behavior.
2. The window change's effect on ordinary map/mapAndCombine/groups: any outcome change beyond
   the rejection-during-cascade edge; sliding-window-refill.md MUST list consistency.
3. Test quality of the three new regressions and race claims race-complete-before-interrupt,
   race-cancel-closes-tally, window-stops-after-token-commit.
4. Java 8, nullness, Javadoc vs behavior.
