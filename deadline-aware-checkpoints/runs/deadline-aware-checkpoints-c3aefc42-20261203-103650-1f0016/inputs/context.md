# Round 3 review context: fixes for round 2 of deadline-aware checkpoints

Range: c2fa9ab1..c3aefc42 (one fix commit). Full change: b53bd330..c3aefc42. Implementer: Claude.
Read-only review. Settled in rounds 1-2 (re-raise only if a fix is wrong or incomplete):
- Timed adapters report a timeout only when the deadline is the recorded cancellation: token
  originState() == TIMEOUT and no ancestor committed a non-deadline cancellation
  (CancellationToken.ancestorCancellation()).
- An Exception from an execution whose onCancellation abort ran is attributed through the token;
  an Error stays a failure; an unrelated Exception after the abort is an accepted, documented
  residual (cancellation already committed before the abort).
- Hooks fire in registration order (ConcurrentLinkedQueue), each isolated.
- An adapter whose event completes while its window interrupt is in flight returns its result (by
  design, documented).
- An aborted member's failure cannot be a fail-fast trigger (abort only runs after a commit).

Attack surfaces this round: ancestorCancellation() correctness and cost (walk per wait end), races
between ancestor commit and child backstop commit, ConcurrentLinkedQueue removal during iteration,
determinism of the three rewritten tests, contract text vs code.
