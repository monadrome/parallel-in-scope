# Batch Elements Attributed at Settle Time

The settle listener pins the [task classification](task-group-cancellation.md#outcome-attribution-mapping)
of each batch element, including race candidates, and of the optional terminal combine.
The public promise is in `TaskExitObservation.failure()` and the user guide's
"Final observations" section.

## 1. Contract <a id="settle-attribution" data-invariant></a>

- Reading a failed prepared task MUST preserve its original cause without calling the
  cause's rendering methods. This applies to group members and combines as well.
  Guava's cause-only exception constructor calls `toString()` during a read. A throwing
  implementation can prevent the completion listener from recording the outcome.
  A private Guava future settles atomically with an `ImmediateResult` for either a
  value or a failure. Cancellation competes for the same transition and still
  delivers interruption and cleanup through Guava. A separate failure field could
  expose an exception after cancellation won.
  Listeners read this result directly to avoid building a stack trace for each
  classification. Both forms of `get` still throw a fresh `ExecutionException`
  with the original cause. A raw value or failure can still reflect an abort.
  The token decides that attribution at each existing observation point.
- Reading a batch message or adopted failure cause MUST preserve an existing caller
  interrupt and restore the flag if the accessor throws `InterruptedException`.
  A user-defined message may consume it. Restore it on the same thread in a
  `finally` block. Retrying a diagnostic could repeat side effects, and no
  uninterruptible wait helper covers this synchronous call.
- A batch's frozen element outcome MUST come from the classification at that element's settle
  time; settled elements MUST NOT be reclassified at freeze time by the token's current state.
- The settle classification MUST be read by a listener registered on the element's delegate
  **before** the token bind, so it precedes the `FAIL_FAST` that the element's own failure
  commits through bind's aggregate listener.
- Freezing MUST wait for every element's settle classification to complete. That classification
  runs on the settling thread in the settled future's listener fan-out; the only thing ahead of
  it is the element observation's settle signal (also framework code). It neither consumes nor
  is constrained by the cleanup budget. A classification failure or an observation snapshot
  that cannot be built is a kernel defect: freezing MUST report it as an `AssertionError` and
  MUST NOT hang. To that end the observation's settle signal MUST build its snapshot inside a
  guarded call, ending that observation exceptionally on failure, and MUST NOT let the failure
  escape the fan-out — Guava's fan-out stops at the first escaped `Error`, and the pins queued
  after it would never run.
- A self-thrown `CancellationException` or `InterruptedException` classified as user failure
  keeps the original object in `ImmediateResult.throwable()` and `TaskExitObservation.failure()`. Under the
  [aggregate read rules](synchronous-scope-exit.md#public-results), `valuesOrThrow()` and
  `terminalValueOrThrow()` rethrow the former as-is and wrap the latter in `CompletionException`.
  The failure's own cascade MUST NOT rewrite it.

## 2. The defect's shape

All elements of a batch share one token. An element failure commits `FAIL_FAST` through
`ScopeJoin.bind`'s `allAsList` callback, and that callback sits in the same fan-out as
the element future's other listeners; Guava wakes `get()` waiters before running listeners, so
the calling thread may freeze before or after the commit. The old implementation classified by
token at freeze time:

This section names the old outcome vocabulary for historical accuracy: `USER_FAILURE` is now
`FAILED` with a `USER_CODE_FAILURE` cause, and a `FAIL_FAST` attribution is now `CANCELLED` with
an `ABORTED_BY_FAIL_FAST` reason.

- A single element throwing CE itself: `USER_FAILURE` / `FAIL_FAST` randomly (measured at about
  half each), with `valuesOrThrow()` switching between `ExecutionException` and
  `CancellationException` accordingly, and the then-current `report().firstException()` null
  (0.3's batch read entry, deleted in 0.4).
- Multiple elements all throwing CE themselves: by the time the calling thread has waited for
  every element, the cascade committed long ago — **deterministically** all `FAIL_FAST`.
- Direct executor: elements settle synchronously during submission, so the cascade necessarily
  precedes the freeze — deterministically misattributed.
- A `mapAndCombine` terminal combine throwing CE itself: same.

The group path registers `memberCompleted` before bind and has always classified at settle
time; it was unaffected.

## 3. Mechanism

Both `Task.of` overloads register the same settle listener. The three-argument
overload resolves the observation first. The four-argument overload creates
the view and registers the listener before returning, even when the delegate
has already settled. The listener publishes the classification into a
`SettableFuture<TaskTermination>`. Derived views bypass both factories and
have no pin.

Batch elements and the terminal combine get their views before bind
(`SlidingWindowSubmitter.viewsFor`, the terminal view of `Par.PreparedCombine`); Guava
`AbstractFuture` runs a settled future's listeners in registration order — the group's
`memberCompleted` relies on the same premise.

The observation's settle signal (`TaskObservation.signal`) builds its snapshot inside a guarded
call: a snapshot failure ends that observation exceptionally and logs one ERROR record, and
the fan-out continues to the pins and the bind listener.
The only listener ahead of a pin is that framework signal: user code cannot attach a listener to
the observation future, because `TaskFuture`/`TaskBatch` are package-private and the public
surface is frozen data only, so no caller listener can block or break the fan-out before a pin.

`TaskBatch` replaces "waiting for element futures" with "waiting for settle classifications",
constructing results at freeze time with `fromTask(view, pinned termination)`.
[Public observations](task-termination-and-scope.md#single-attribution)
use that same termination. Every task frozen in a batch must carry a pin (`Verify`; a missing pin is a
kernel defect): in production, batch views are produced only by the two places above, and an
empty batch freezes no elements. The package-private live reads `TaskFuture.termination()` /
`TaskBatch.report()` are unchanged.

## 4. Scope of the behavioral difference

Settle-time classification and freeze-time classification differ only on two input shapes:

1. The failed future's cause is a CE/IE and the token is uncommitted at settle time — the
   defect itself, now `FAILED` with a `USER_CODE_FAILURE` cause.
2. An element is directly cancelled while the token is still `RUNNING`: it now freezes as
   `CANCELLED` with a `CANCELLED_BY_CALLER` reason (consistent with a directly cancelled group
   member), where the old implementation read the `FAIL_FAST` that this very cancellation
   triggered; siblings it cascade-cancels read `ABORTED_BY_FAIL_FAST`. Every cancellation the
   library itself initiates commits
   the token first (deadline, fail-fast, ancestor propagation, `TaskBatch.close`), but this
   shape is reachable for users: the `Runnable` a registered executor receives is the element's
   engine future, and the user's executor can cancel it (a common shape is a `shutdownNow()`
   caller cancelling the returned tasks).

The two are identical on all other shapes: success, non-cancellation-shaped failures,
`SubmissionException` (the claim precedes the settle), and every framework cancellation where
the token commits before the cancel.

**Accepted residual**: when multiple elements throw CE at nearly the same time, if a previous
element's cascade commit lands between a later element's `setException` and its pin listener,
the later one reads `ABORTED_BY_FAIL_FAST`. This is the same residual window as group members'
(`memberCompleted` likewise runs after `setException`). The element triggering the cascade is
always a user failure: its pin runs before its own bind listener, and in this shape `FAIL_FAST`
can only be committed by bind's aggregate callback.

Expiry on another branch leaves room for a user failure until the batch
itself accepts cancellation. A [checkpoint](interruption-contract.md#checkpoint-waits)
can confirm the path. The [settle listener](task-group-cancellation.md#outcome-attribution-mapping)
only reads the local decision. Looking up an ancestor or consulting the clock
here could reclassify an exception passed sideways by application code.

## 5. Rejected alternatives

- **Excluding "self-triggered FAIL_FAST" at freeze time**: the shared token does not record who
  triggered it, requiring new per-element triggerer identity; with concurrent failures, who is
  "self" is still a race, plus extra state.
- **Freezing by the published observation snapshot's outcome**: a snapshot is computed at the
  later of the two signals (settle and execution exit), so an element cancelled while running
  reads the token at execution exit; with zero closeGrace it may not be published yet, falling
  back to freeze-time reading with the same residual race. Correctness would also depend on
  `ScopedCallable` publishing exit before settle — far less direct than registration order.
- **A volatile field in the observation + a fallback computation at freeze time**: Guava wakes
  waiters first, so the caller may read before the listener — requiring a complex second-read
  argument.
- **Unbounded waiting for observation publication**: the observation also waits for execution
  exit, so an execution ignoring interruption would hang freezing forever.
