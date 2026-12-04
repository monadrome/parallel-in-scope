### Findings

- **Blocking** — `core/src/test/java/io/github/monadrome/parallelinscope/CancellationHooksTest.java:423`, `aTimedAdapterThrowsForAnAncestorFailFastThatHasNotReachedItsTokenYet`  
  The listener waits five seconds for `adapterDone`, then `Verify` throws. `CancellationToken.notifyStateListeners` swallows that exception. If the worker is delayed past five seconds, `group.failFastCancel()` continues with normal parent propagation, cancelling both member and child. The worker can then resume and all assertions pass even with the intended mutant that removes child propagation from `commitAncestorCancellation`.  
  **Fix:** use a handshake that keeps normal propagation blocked until the worker completes the backstop path. Do not report timeout solely by throwing inside a state listener. If retaining a timeout, record its result and assert it after `failFastCancel()` so it cannot silently mask the mutant.

- **Non-blocking** — `CancellationHooksTest.java:577`, `anExecutionThatUsedAnAdapterLeavesNoListenerOnItsToken`  
  Changing `before + 1` to `> before` still requires the implementation to use a token state listener. The public contract only promises that cancellation runs the abort; another delivery mechanism could satisfy it without increasing this count.  
  **Fix:** register an abort, cancel while the execution is running, assert that the abort runs, then retain the post-exit listener-leak assertion.

- **Non-blocking** — `CancellationHooksTest.java:648`, `executionExitReleasesEveryRegistrationAndAdmitsNoMore`  
  The assertion that package-private `addAbort` throws after `CancellationHooks.close()` specifies an operation unavailable through the public API and is unrelated to the retained-hook mutant. A valid internal implementation could return an inert registration instead.  
  **Fix:** remove the add-after-close assertion. Keep the deterministic hook-count assertions and `kept.close()`.

- **Non-blocking** — `CheckpointsDeadlineTest.java:370`, `anUntimedJoinUnderADeadlineBlocksInsteadOfSpinning`  
  `WAITING || TIMED_WAITING` still excludes `BLOCKED`, which is also a blocking `Thread.State`, and therefore still constrains the waiting mechanism.  
  **Fix:** at minimum accept `BLOCKED`, or reject only `RUNNABLE` under this setup. If a specific blocking mechanism is required, document it as an internal performance contract.

### Earlier findings

- Ignored-interrupt join race and missing latch cleanup: **resolved**.
- Ignored-interrupt wall-clock assertion: **resolved**.
- GC/`WeakReference` retention test: **resolved** by the deterministic hook-count probe; the add-after-close assertion above is a separate issue.
- Queued-abort canceller leak: **resolved** by cleanup in `finally`.
- Exact `before + 1` listener assertion: **partially resolved**; exact cardinality is gone, but listener topology is still required.
- Exact child `PROPAGATED_CANCELLED` assertion: **resolved**; the blocking timing race above is separate.
- Exact `TIMED_WAITING` join assertion: **partially resolved**; `WAITING` is accepted, but `BLOCKED` is not.
