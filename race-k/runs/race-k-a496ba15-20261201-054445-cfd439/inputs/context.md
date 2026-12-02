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
