# Runner interrupt delivery

> This document is the implementation basis of the runner exit and cancel-interrupt delivery
> handshake: the failure it removes, the protocol, and the volatile-ordering proof. The normative
> MUST/MUST NOT items live in the [interruption contract](interruption-contract.md#cancel-interrupt-delivery).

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
non-null runner, and only after `interrupt()` returns normally, the cancelling thread writes the
future's own volatile `cancellationInterruptDelivered` flag, before it clears the in-progress
flag. The runner retains a late failure, runs its exit cleanup and the existing wait for the
in-progress flag, and only then reads the marker and logs. Waiting before the cleanup was rejected
(2026-12-05 review): a custom `interrupt()` that waits for the runner's cleanup would deadlock. Interrupt synchronizes-with the runner's detection (JLS 17.4.4), and the
in-progress flag was set before the interrupt, so a runner woken by this delivery sees it in
progress and reads the marker only after it is final; a cancellation that reads a null runner
writes nothing, and a refused delivery (`interrupt()` throws) leaves the marker false, so an
independent `InterruptedException` after it stays a warning. Writing the marker before
`interrupt()`, as the first implementation did, logged that independent exception at debug level
when delivery was refused (rejected 2026-12-05). An override that interrupts and then throws
leaves the marker false too, so its kernel-caused exception is logged as a warning: the marker
errs toward the louder level when delivery is not established. A future runs at most once, so the
flag cannot reach a later task on the same thread. The flag only selects the log level; the rule is
in the [synchronous-exit contract](synchronous-scope-exit.md#interruption-and-bounded-cleanup) and the MUST items in the interruption contract.

Wait with a short `LockSupport.parkNanos` spin, as FutureTask spins with `Thread.yield` on a
pending interrupt, using Java 8 APIs only. Do not
hold a monitor across the overridable Thread.interrupt method. A custom interrupt that
never returns also prevents safe thread handoff; a timeout cannot safely release it.
Execution exit publication remains independent of thread handoff.
