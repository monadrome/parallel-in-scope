# Review context: feat/race-k, round 2

Range: e5806077..002068b3 (2 fix commits on top of the round-1 head). Implementer:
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

## Attack surfaces for this round
1. Each fix's correctness and new interleavings: QuorumRace.decide ordering (set(null) before
   cancelLosers: does anything read token/candidate state between them? finishRace? children?),
   QuorumRace.cancel override vs AbstractFuture.cancel/setFuture propagation, closed tally vs a
   concurrent deciding CAS, the window token check vs claims already in flight and vs AWAIT_ALL
   (COMPLETED) and map fail-fast behavior.
2. The window change's effect on ordinary map/mapAndCombine/groups: any outcome change beyond
   the rejection-during-cascade edge; sliding-window-refill.md MUST list consistency.
3. Test quality of the three new regressions and race claims race-complete-before-interrupt,
   race-cancel-closes-tally, window-stops-after-token-commit.
4. Java 8, nullness, Javadoc vs behavior.
