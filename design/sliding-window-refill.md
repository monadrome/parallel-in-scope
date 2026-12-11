# Sliding-Window Refill Contract (Event-Driven)

Constrains `SlidingWindowSubmitter`: feeding a batch of prepared elements into the business
executor up to a window width. This document is the authoritative description of the current
mechanism; the "historical lessons" section of [interruption-contract.md](interruption-contract.md)
keeps the history of the old submission-thread defect — for mechanism details this document
wins.

## Mechanism

1. The calling thread claims the initial window (`min(element count, parallelism)`) first,
   hands off one by one, and returns the `TaskBatch`; the caller does not wait for refills.
2. Each submitted element's completion listener, when the element goes terminal, releases its
   own window slot and itself claims the next unsubmitted index (if a slot is still free and
   elements remain). Refill therefore happens on **the thread that brought the element to its
   terminal state**.
3. Within one batch, a non-reentrant claim gate (a CAS boolean) serializes refills: inline
   completion (a direct executor or a saturated `CallerRunsPolicy` running the next execution
   directly on the completing thread) lets the same thread keep claiming inside the gate
   holder's loop instead of recursing.
4. The batch's terminal state is published by a `SettableFuture` (the `submitCanceller`): all
   elements claimed is success, a handoff failure is a shared submission failure, and a
   cancellation callback abandons the remaining unclaimed elements.

## MUST

- MUST complete the initial window's handoffs on the calling thread, with element views and the
  token already bound before the handoffs (bind-before-submit unchanged).
- MUST issue each normal submission index at most once. Cancellation reserves the unclaimed
  tail through an atomic index exchange. Abandonment ranges can overlap, with each future
  and execution slot accepting its terminal transition once.
- MUST mark the driver settled, reserve the unclaimed tail, then abandon that tail on
  submission-signal cancellation. The cancellation path itself never submits elements. A refill
  observing settlement can abandon from its own claimed index before the tail is reserved.
  A refill past its final check can still hand off a prepared future. A prepared
  future cancelled before it claims execution skips its callable, including
  when cancellation races an executor handoff (see "Cancellation and window consistency").
- MUST stop handoffs when the refill observes that the batch token has committed an interrupting state (fail-fast,
  timeout, cancellation, propagated cancellation, or a won race): the token commits before it
  cancels anything, so a refill that the cancellation cascade itself runs abandons the
  remaining indices instead of handing one to the executor. A handoff of an index claimed
  before the commit still races its own execution claim (`proposal:P0040`).
- MUST maintain the window cap on admission slots. A claim consumes one slot. For handoffs
  that register a completion listener, delivery of that listener releases the slot. A refill
  abandoned before listener registration stops the driver. At most `parallelism` claims can
  have unreleased slots. Execution-exit slots are separate and can remain outstanding after
  future cancellation.
- MUST apply the same shared adjudication as the initial window when a refill handoff fails
  (successfully claimed subsequent elements read `FAILED` with `SUBMISSION_REJECTED` and
  retain the original cause).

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

Cancelling the submission signal attempts to settle unclaimed elements as submission failures.
A concurrent cancellation can settle those futures first, leaving them cancelled. Each future
and execution slot accepts its terminal transition once, including when abandonment ranges
overlap. Elements already handed off keep their own future outcomes. Cancelling a prepared element before it
claims execution prevents entry into its callable and releases its execution slot exactly once.

The last cancellation check and the executor handoff are separate operations. Cancellation can
therefore race a handoff after that check. A deterministic regression holds the second
`execute()` open, cancels the element, then lets the executor run the cancelled command. It
asserts zero callable entries and keeps another slot outstanding to detect duplicate release.
The ordinary handoff regression and repeated submit-and-cancel test also require that a task
which ran retains its result instead of being classified as unsubmitted.

## Residuals

- Each historical (terminal) child batch still accumulates one `ParentCancellationLink` node constant on
  the parent token's listener stack — see the residual record in [cancellation propagation](cancellation-propagation.md#parent-listener-release).
