# Sliding-Window Refill Contract (Event-Driven)

Constrains `SlidingWindowSubmitter`: feeding a batch of prepared elements into the business
executor up to a window width. This document is the authoritative description of the current
mechanism; the "historical lessons" section of [interruption-contract.md](interruption-contract.md)
keeps the history of the old submission-thread defect — for mechanism details this document
wins.

## Mechanism

1. The calling thread fills the initial window (up to `min(element count, parallelism)`) one
   element at a time and returns the `TaskBatch` without waiting for refills. Each handoff
   checks the batch token because cancellation can commit before it reaches the element views.
   While the token stays running, the driver skips a cancelled initial element and
   continues with the other initial elements.
2. Each submitted element's completion listener returns its slot and requests a refill.
   The completing thread hands off the next element if it acquires the claim gate. If the
   initial submitter or another listener still holds the gate, that thread can use the freed
   slot in its own loop. An executor can start and finish a task before `execute()` returns.
3. Within one batch, a non-reentrant claim gate (a CAS boolean) serializes refills: inline
   completion (a direct executor or a saturated `CallerRunsPolicy` running the next execution
   directly on the completing thread) lets the same thread keep claiming inside the gate
   holder's loop instead of recursing.
4. The submission signal (`submitCanceller`) succeeds when all elements have been
   claimed. A handoff failure is shared across the rejected suffix. A cancellation
   callback abandons the remaining unclaimed elements. A caller waiting for
   submission uses the same [failure-preserving read](batch-settle-attribution.md#settle-attribution)
   as a task. This keeps the executor's original failure even when its
   `toString()` throws during a diagnostic.
5. Both handoff paths [claim the rejected suffix before settling it](task-group-submission.md#prepared-submission).
   An executor can attach a direct listener to the command and then reject it. The listener
   can throw after the future publishes its failure. The driver checks that publication,
   finishes the other claimed positions and settles the submission signal before reporting
   the first listener failure. Logging inside the loop could stall later positions. Replacing
   the handoff cause would lose the executor's rejection.

## MUST

- MUST complete the initial window's handoffs on the calling thread, with element views and the
  token already bound before the handoffs (bind-before-submit unchanged).
- MUST let each index be claimed by exactly one path: normal refill, cancellation abandonment,
  and handoff-failure abandonment are mutually exclusive.
- MUST restrict the submission cancellation callback to the unclaimed suffix.
  If the callback wins settlement, it claims the remaining suffix before publishing
  submission failures. It never submits elements or takes an index back from a
  handoff. The batch's join policy can still cancel a handed-off element.
- MUST claim nothing once the batch token has committed an interrupting state (fail-fast,
  timeout, cancellation, propagated cancellation, or a won race): the token commits before it
  cancels anything, so a refill that the cancellation cascade itself runs abandons the
  remaining indices instead of handing one to the executor. A handoff of an index claimed
  before the commit still races its own execution claim (`proposal:P0040`).
- MUST keep the number of handed-off elements with unsettled futures at or below
  `parallelism`. A cancelled future can release capacity while its execution is still running.
- MUST apply the same shared adjudication as the initial window when a refill handoff fails
  (all subsequent elements `FAILED` with `SUBMISSION_REJECTED` and the original cause kept).

## MUST NOT

- MUST NOT keep a resident waiting submission thread per batch; refill must not depend on
  `take()` from a blocking queue.
- MUST NOT put refill on the sole deadline timer thread (handoff may block indirectly).
- MUST NOT replace the business pool with a fixed pool to "throttle"; `execute()` may run user
  executions synchronously through a direct executor or `CallerRunsPolicy`, and nested liveness
  relies on the existing mechanisms.
- MUST NOT let a logging failure change the refill terminal path (quiet logging as usual).

## Resource bound

The framework no longer creates threads for batches waiting to refill: the thread cost drops
from O(number of concurrent bounded-window batches) to O(1) (depending only on the business
executor's own threads). A regression through public entries locks this bound: no framework
thread may sit waiting for a batch's refills.

## Cancellation and window consistency

The submission signal can show cancellation before its direct listener runs
`abandonUnclaimed`. Refills check the driver's `settled` flag. A refill can
still pass that check while the signal is already cancelled.

The listener publishes the stop if it changes `settled` from false to true.
It then takes the remaining suffix with `nextIndex.getAndSet(size)` and reports
`SUBMISSION_REJECTED` for each submission failure it wins. Between those steps,
a refill can observe the stop and cancel remaining elements. A refill that
already passed its checks can still reach `execute()`.

`BatchWindowPropertyTest` checks submission cancellation directly on the
submitter. In a batch bound by `Par`, the [join policy](cancellation-propagation.md#join-policy)
also applies. For example, queue the first of two elements in a window of one
and let cancellation of the submission signal finish before running that
command. The callback rejects the second element. Under `AWAIT_ALL` the first
can run. Under the default `FAIL_FAST`, the rejection triggers cancellation of
the queued first element and its command skips the mapper. If cancellation
wins the result of a running mapper, the result stays cancelled even if the
mapper returns.

Cancelling an individual element is a separate operation. If the driver
encounters a terminal element on its refill turn, it cancels the remaining
suffix and attempts to complete the submission signal.

After handoff, the element's completion listener returns one window slot when
its future settles. The driver can refill that slot if submission remains open
and the batch token is running. Whether the callable can run depends on the
[execution claim](task-termination-and-scope.md#execution-claim). Cancellation
that wins `UNCLAIMED -> SKIPPED` prevents entry. If the worker has already
claimed the execution, it can still enter the callable after cancellation.
The record stays outstanding until that execution exits.

`SlidingWindowSubmitterTest` checks both orders in a window of one. A queued
command cancelled before its claim skips the callable. In the second test,
the batch uses [`AWAIT_ALL`](cancellation-propagation.md#join-policy). Calling
`cancel(false)` on the second result during context replay lets the third
command finish before the second enters user code. All three futures can then
be settled while the batch still awaits the second execution's exit. Under
the default `FAIL_FAST` policy, cancelling an element can cancel its siblings.

The last refill can block in `execute()` after the executor has run the task.
All element results can then be available with `submitCanceller` still pending.
The [deadline registration](cancellation-propagation.md#deadline-clock-domain)
must still cover that signal under both join policies. Cancelling the signal
releases the logical wait for submission. It cannot force a blocked executor
call to return on the waiting caller's own thread.
