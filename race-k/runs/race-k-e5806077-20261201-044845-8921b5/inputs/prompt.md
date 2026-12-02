You are one independent reviewer in the llm-review-bench benchmark.

Review the change from 7c658d0a0a0af0008dcd1e24f542a068aca06ed8 to e5806077e47ff81a115207fa4392f7b1c6241c4e. The current working directory is a
read-only git worktree snapshot at the head commit. The unified diff is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/race-k/.review-benchmark/runs/race-k-e5806077-20261201-044845-8921b5/inputs/diff.patch;
the shared context is at /Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/race-k/.review-benchmark/runs/race-k-e5806077-20261201-044845-8921b5/inputs/context.md. Do not modify the snapshot. Do not read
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

# Review context: feat/race-k (Par.raceK)

Range: 7c658d0a..e5806077 (5 commits). Implementer: claude-opus-5.5 (Claude family).
Live contract: design/batch-race.md (landed from proposal P0040). Route: public API +
cancellation/interruption/attribution (high risk, adversarial review).

Do NOT read verification/contract-tests/ (hidden suite; root AGENTS.md).

## Contract MUST / MUST NOT (from the feat commit body; diff each against the code)
- raceK accepts at most k successful positions, in the order the race accepts settle-time
  terminations; successful nulls and repeated inputs count independently.
- A won race reads ScopeTermination SUCCESS; unfinished candidates are cancelled with
  interruption and read CancellationReason.Kind.QUORUM_REACHED; nested scopes inside them
  read CANCELLED_BY_PARENT_SCOPE.
- The miss that leaves fewer than k successes reachable decides the race with that miss's own
  FailureCause or cancellation reason, without waiting for blocked candidates; the rest read
  ABORTED_BY_FAIL_FAST.
- Deadline, cancelOn, and enclosing-scope cancellation that commit first end the race as
  CANCELLED with their usual attribution.
- Once decided, no further element is handed off; no later event changes frozen winners or
  termination.
- Invalid k, null/empty input, JoinPolicy.AWAIT_ALL: IllegalArgumentException before any work
  is submitted or cancelOn subscribed.
- MUST NOT report a won race as a cancelled scope, or promise interrupted candidates exited.
- MUST NOT change bind outcomes of map, mapAndCombine, runAll, or groups.

## Attack surfaces
1. Interleavings in QuorumRace.accept / CancellationToken.bindRace / TaskBatch.finishRace:
   decision CAS vs token transition vs cancelBoundWork vs futureToken propagation; the
   freeze wait on the race; re-entrant cascade callbacks; deadline/cancelOn/parent racing the
   k-th success; expired-deadline bind path (decisionCommit never installed).
2. Contract vs implementation (design/batch-race.md, the MUST list above, Par.raceK Javadoc,
   BatchRaceResult Javadoc, docs/en/user-guide.md #race-k).
3. Test quality: BatchRaceKTest, BatchRaceFreezeOrderTest, race claims race-commit-before-cancel
   and race-freeze-awaits-decision in verification/race-claims/claims.json. Weak oracles,
   timing dependence, untested branches.
4. Unchanged behavior of existing bind paths after the bindOutcome/joinOutcome extraction.
5. Java 8 API use in core, generics, nullness.
6. Refactor commit 3b251d86: behavior preservation (R3, R4, R7 are T1 items).

## Settled findings (refactoring-review; do not re-raise)
R1 BatchRaceResult copies TaskBatchResult accessors (deferred, open item); R2 rejected;
R3/R4/R7/R8/R9 applied in 3b251d86; R5 verifyNotNull in BatchRaceResult ctor, R6
checkNotNull(race) in bindRace, R10 deadline test uses wall clock (all deferred, over limit);
R11 applied in e5806077.
