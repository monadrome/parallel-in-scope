# Runner interrupt delivery

> This document is the implementation basis of the runner exit and cancel-interrupt delivery
> handshake: the failure it removes, the protocol, and the volatile-ordering proof. The normative
> MUST/MUST NOT items live in the [interruption contract](interruption-contract.md#cancel-interrupt-delivery).

To compare what the runner and cancelling thread observe, open the
[interleaving stepper](runner-interrupt-explainer.html) from a local checkout
in a browser. GitHub displays the HTML source.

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

Apply the [delivery protocol](interruption-contract.md#cancel-interrupt-delivery) to both
the in-progress flag and the per-future delivery marker.

Volatile accesses have a total synchronization order. If cancellation reads a non-null
runner, its flag publication precedes that read and the runner's withdrawal. The exiting
thread therefore sees either pending delivery or its completed publication. If exit sees
no delivery because registration has not started, cancellation's subsequent runner read
sees null. Neither ordering permits an interrupt after thread handoff.

Cancellation before runner publication can read null: run checks cancellation before
entering the execution. Self-cancellation completes delivery on the runner before it reaches
the exit wait. A throwing interrupt still releases the delivery flag. The wait does not
clear the interrupt flag and ends before existing borrowed-thread restoration.

For late-failure logging, interrupt synchronizes with the runner's detection (JLS 17.4.4).
The in-progress flag was set before the interrupt, so a runner woken by this delivery sees it in
progress and reads `cancellationInterruptDelivered` only after it is final. A canceller that reads
a null runner writes nothing, and a refused delivery (`interrupt()` throws) leaves the marker false, so an
independent `InterruptedException` after it stays a warning. Writing the marker before
`interrupt()`, as the first implementation did, logged that independent exception at debug level
when delivery was refused (rejected 2026-12-05). An override that interrupts and then throws
leaves the marker false too, so its kernel-caused exception is logged as a warning: the marker
errs toward the louder level when delivery is not established. A future runs at most once, so the
flag cannot reach a later task on the same thread. The flag only selects the log level; see the
[late-failure rules](synchronous-scope-exit.md#interruption-and-bounded-cleanup).

Waiting before exit cleanup was rejected (2026-12-05) because a custom
`interrupt()` waiting for that cleanup would deadlock. Use a short
`LockSupport.parkNanos` spin, as FutureTask spins with `Thread.yield` on a pending interrupt,
using Java 8 APIs only. Do not hold a monitor across the overridable `Thread.interrupt`
method. A custom interrupt that
never returns also prevents safe thread handoff; a timeout cannot safely release it.
Execution exit publication remains independent of thread handoff.
