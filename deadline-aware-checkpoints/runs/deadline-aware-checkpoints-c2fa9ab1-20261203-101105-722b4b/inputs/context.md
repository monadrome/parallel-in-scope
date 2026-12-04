# Round 2 review context: fixes for round 1 of deadline-aware checkpoints

Range: fa980849..c2fa9ab1 (one fix commit). Full change: b53bd330..c2fa9ab1. Implementer: Claude.
Read-only review.

Settled in round 1 (do not re-raise unless the fix is wrong or incomplete):
- C01 confirmed: timed adapter absorbed an earlier non-deadline cancellation once the deadline also
  passed. Fix: Wait.ended()/absorbDeadlineInterrupt() report a timeout only when
  token.originState() == TIMEOUT.
- C02 confirmed: abort runs in the commit listener before the cascade; the resource exception could
  settle the execution future as FAILED(USER_CODE_FAILURE). Fix: TokenOutcomes.causedByCancellation
  (failure, future) treats a failure of an execution whose abort ran as cancellation-shaped (Task and
  TaskGroup attribution); the reason still comes from the token.
- C03 rejected by design: an adapter whose event completed while its window interrupt is in flight
  returns its result (element/permit already taken); now in interruption-contract.md §2.5.
- C04 confirmed: one hook's failed interrupt skipped other hooks. Fix: per-hook isolation.

Attack surfaces for this round:
- Is originState() the right test for "the deadline is the recorded cancellation" for nested scopes,
  group members (member TIMEOUT escalated to the group), and the mapAndCombine combine token?
- Does the abort marker attribution create a false CANCELLED: e.g. an abort that ran, then a real
  business failure unrelated to the abort; an abort that ran for a token whose cancellation lost to
  a recorded member failure; success paths. Is the marker visible to the settling thread (happens-
  before from ScopedCallable's finally to the future's settlement and settle listeners)?
- Batch settle-pin attribution (design/batch-settle-attribution.md) and group classification paths.
- Tests: do the three new regression tests fail for the right reason without their fix.
- Contract text added in interruption-contract.md §2.5 and synchronous-scope-exit.md vs code.
