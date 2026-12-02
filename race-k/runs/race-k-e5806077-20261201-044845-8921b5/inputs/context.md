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
