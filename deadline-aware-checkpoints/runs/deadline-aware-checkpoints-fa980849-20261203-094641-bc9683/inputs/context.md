# Review context: deadline-aware checkpoints and Checkpoints.onCancellation

Range: b53bd330..HEAD on branch feat/deadline-aware-checkpoints (parallel-in-scope, Java 8 library,
Guava + TransmittableThreadLocal). Implementer: Claude. Review read-only.

## What changed
- `Checkpoints` blocking adapters are deadline-aware. Untimed adapters and `checkSleep` wait at most
  the remaining scope deadline (token's own clock) and then commit TIMEOUT and throw the cancellation
  acknowledgement. Timed adapters wait min(timeout, remaining deadline) and return their ordinary
  timeout result (false / TimeoutException / still-alive thread); on an expired deadline they commit
  TIMEOUT first. A real-time wait ending before the token clock reaches the deadline re-arms.
- Waiting adapters hold a per-call interrupt "wait window" (`CancellationHooks.WaitWindow`): a
  non-deadline cancellation interrupts the adapter's thread only inside the call; the adapter's exit
  waits out an in-flight interrupt.
- New public `Checkpoints.onCancellation(AutoCloseable)` + `Checkpoints.Registration` (beta): closes
  the resource once on cancellation; runs inline if already cancelled/expired and returns normally;
  failures logged FINE; removed at execution exit; late failures after an abort log at FINE.
- `Par.mapAndCombine`: a TIMEOUT the combine's child token commits itself escalates to the batch token.
- The engine's own cancellation interrupt is unchanged.

## Contracts to diff line by line against the code
- design/interruption-contract.md §2.5 (new) and §3.1 task-code table
- design/synchronous-scope-exit.md late-failure levels (new abort shape)
- design/batch-terminal-combine.md (combine TIMEOUT escalation)
- design/cancellation-model.md (sources list, cooperation row), design/first-principles.md carve-out

## Attack surfaces
- Interleavings: entry check vs window open vs commit; listener iteration (CopyOnWriteArrayList
  snapshot after CAS) vs hook add (ConcurrentHashMap key set); window fire vs close; abort fire vs
  Registration.close vs execution-exit disarm; interrupt flag state after each adapter exit path.
- Timed adapter at the deadline: the engine's cancellation interrupt can race the timed wait's own
  return; both must give the timeout result, not a throw. Untimed adapters must always throw.
- Clock domains: token Ticker vs System.nanoTime; manual clocks in tests.
- Leaks: listener per execution on shared batch tokens; hooks after exit; window interrupt reaching
  later code or the next task on a pooled thread; inline (direct-executor) executions.
- Test quality: are races tested deterministically; do tests prove what their names say.
- Java 8 API only in core/src/main; generics/nullness (NullAway, JSpecify).
- Refactor commit 8918f4f2 must be behavior-preserving; settled refactoring-review findings R1-R8
  are in .agents/reviews/refactoring-feat-deadline-aware-checkpoints-2026-12-03/report.md.
