# Runner interrupt delivery

> This document is the implementation basis of the runner exit and cancel-interrupt delivery
> handshake: the failure it removes, the protocol, and the volatile-ordering proof. The normative
> MUST/MUST NOT items live in the [interruption contract](interruption-contract.md) §2.4.

## Failure and user behavior

This record reproduces the failure through the internal single-task submission path
(`Par.submit`, package-private since the synchronous-exit redesign): tasks A and B go to the same
single-worker executor, with a deadline for A. A may finish its execution
while the cancelling thread is paused before delivering A's interrupt. Previously the
worker could start B before that delivery, and B could receive A's cancellation interrupt.
The fix removes this failure without an API change or migration requirement; public users reach
the same executor-handoff shape through `Par.map` elements or group members.

## Protocol and proof

The existing phase machine reports execution hints; it is not an interrupt delivery lock.
Keep delivery separate, using a volatile flag. AbstractFuture invokes `interruptTask()`
only for the single winning `cancel(true)`, so there is only one delivery writer.

The cancelling thread publishes delivery in progress before reading runner and clears
the flag in finally after calling interrupt. The executing thread clears runner before
waiting out delivery, then restores its entry interrupt state and returns to its owner.
The normative MUST/MUST NOT requirements live in the interruption contract's "cancel-interrupt
delivery stays within bounds" section.

Volatile accesses have a total synchronization order. If cancellation reads a non-null
runner, its flag publication precedes that read and the runner's withdrawal. The exiting
thread therefore sees either pending delivery or its completed publication. If exit sees
no delivery because registration has not started, cancellation's subsequent runner read
sees null. Neither ordering permits an interrupt after thread handoff.

Cancellation before runner publication can read null: run checks cancellation before
entering the execution. Self-cancellation completes delivery on the runner before it reaches
the exit wait. A throwing interrupt still releases the delivery flag. The wait does not
clear the interrupt flag and ends before existing borrowed-thread restoration.

The same handshake records the delivery for the late-failure log. Only after it reads a
non-null runner, and before it calls interrupt, the cancelling thread writes the future's own
volatile `cancellationInterruptDelivered` flag. Interrupt synchronizes-with the runner's detection
(JLS 17.4.4), so a runner that throws `InterruptedException` because of this delivery reads the
flag; a cancellation that reads a null runner writes nothing. A future runs at most once, so the
flag cannot reach a later task on the same thread. The flag only selects the log level; the rule is
in the synchronous-exit contract, section 4, and the MUST items in the interruption contract.

Wait with a short `LockSupport.parkNanos` spin, as FutureTask spins with `Thread.yield` on a
pending interrupt, using Java 8 APIs only. Do not
hold a monitor across the overridable Thread.interrupt method. A custom interrupt that
never returns also prevents safe thread handoff; a timeout cannot safely release it.
Execution exit publication remains independent of thread handoff.

## Regression locks

`ExecutionPhaseHintFutureTest` is the handshake's regression class. The two orderings it locks,
the exit wait and the `finally` release, are registered as
`runner-exit-waits-for-interrupt-delivery` and `interrupt-delivery-ends-in-finally` in the
[race-claim registry](../verification/race-claims/README.md).
