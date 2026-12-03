# Cancellation Model Overview

> This document is the navigation map for the cancellation mechanism: how the layers connect,
> the order a single cancellation passes through them, and which contract owns each question.
> It holds no MUST/MUST NOT rules; the authoritative statement of every rule lives in the
> linked contract. On disagreement the contract wins, and this document is fixed.

## 1. Model

Cancellation is the semantics; interruption is the mechanism
([interruption contract](interruption-contract.md#cancellation-is-the-semantics)). Cancellation answers "should this
work continue, and why did it stop" — decided and recorded by the kernel's token; interruption
is only the means of letting a blocked execution observe that decision promptly. Attribution is
not written where the cancellation happens; it is read from the token state when the task
settles.

| Layer | Responsibility | Kernel mechanism | Authoritative contract |
|---|---|---|---|
| Decision | Who cancels first, and why | The first-wins state machine of `CancellationToken` (package-private) | [cancellation propagation](cancellation-propagation.md#interrupt-bit-propagation), [parent-listener release](cancellation-propagation.md#parent-listener-release) |
| Propagation | Deliver the decision to bound futures and child scopes | `bind()`'s combined futures, `ParentCancellationLink`, the Guava cascade | [cancellation propagation](cancellation-propagation.md#bind-protocol) through [the setFuture/cancel bridge](cancellation-propagation.md#setfuture-cancel-bridge) |
| Execution | Whether an execution may enter, interrupt delivery, thread handoff | `ExecutionPhaseHintFuture`, `ExecutionRecord` | [interruption contract](interruption-contract.md#borrowed-thread-isolation), [cancel-interrupt delivery](interruption-contract.md#cancel-interrupt-delivery), [runner interrupt delivery](runner-interrupt-delivery.md) |
| Cooperation | Executions observe cancellation and exit | `Checkpoints`' checkpoints, deadline-aware blocking adapters with their interrupt windows, and `onCancellation` aborts | [interruption contract](interruption-contract.md#checkpoint-waits), [task-code rules](interruption-contract.md#task-code-rules) |
| Attribution | Map token state to `TaskTermination` | `TokenOutcomes`, the settle pin | [group cancellation](task-group-cancellation.md#outcome-attribution-mapping), [settle attribution](batch-settle-attribution.md) |
| Exit | Wait for results to settle, then bounded wait for execution exit | `ExecutionExitTracker`, synchronous freeze | [synchronous exit](synchronous-scope-exit.md#interruption-and-bounded-cleanup) |

The token is a package-private kernel type; the public surface is only the `TaskTermination`
attribution vocabulary ([cancellation propagation](cancellation-propagation.md#token-kernel-type)). No public
API returns or accepts a token, so a public token would be an illusory API (a user-built token
cancels nothing the library runs), a second attribution vocabulary beside `TaskTermination`, and
an undeliverable promise (a public parent-child constructor whose attachment points are all
package-private). Cancellation needs go through deadlines, `cancelOn`, and `ParRuntime.close()`.
Rejected: keeping the token public as a standalone utility for application-built parent-child
cooperation trees. The use is real but unrelated to library work: `Checkpoints` reads only the
kernel-installed token, so such a tree never reaches an execution the library runs. Historical
source: `proposal:P0002`.

## 2. Cancellation sources

There are exactly five sources of execution cancellation
([synchronous exit](synchronous-scope-exit.md#interruption-and-bounded-cleanup), [batch race](batch-race.md)):

- **Explicit deadline**: the timer submits `TIMEOUT`; when `Checkpoints` reads its own clock
  and finds the deadline already expired, it commits the timeout itself, as a backstop for a
  late timer. A blocking adapter that reaches the deadline during its own wait commits it the same
  way ([interruption contract](interruption-contract.md#checkpoint-waits)).
- **Fail-fast**: the failure callback of the arbiter in `bind()` submits `FAIL_FAST`.
- **Race decision**: a `Par.raceK` race commits `QUORUM_REACHED` on its `k`th success, or
  `FAIL_FAST` when the deciding miss leaves `k` unreachable
  ([batch race](batch-race.md)).
- **Ancestor cancellation**: after the parent token goes terminal, a `ParentCancellationLink` submits the
  child's `PROPAGATED_CANCELLED`.
- **Request source**: a `cancelOn(ListenableFuture)` completing in any way submits `CANCELLED`
  ([cancellation propagation](cancellation-propagation.md#explicit-request-cancellation-inputs)).

Not cancellation sources: the calling thread being interrupted
([interruption contract](interruption-contract.md#caller-interruption)), and `ParRuntime.close()` (which
rejects new work while already-admitted work drains as usual). A `TimeoutException`,
`CancellationException`, or `InterruptedException` thrown by business code is not a source
either: with no framework cancellation committed, they are FAILED(USER_CODE_FAILURE).

## 3. The path of one cancellation

The order below is the seam between the contracts; no change may disturb it:

1. **Wired at admission**: a child token attaches its parent link at construction, and its
   deadline is the min of its own and its parent's; request sources are registered before
   bind; every entry point binds before submitting
   ([ADR 0007](../adr/0007-bind-before-submit-and-borrowed-thread-isolation.md)).
   Inline executions and deadlines expiring mid-submission are therefore covered.
2. **The source decides**: the source calls `transitionTo`; one `compareAndSet(RUNNING,
   terminal)` decides the winner, and losers do not change state. The winner releases the parent
   cancellation link's child reference and severs the request-source link in turn, and notifies
   state listeners synchronously; the group uses this moment to escalate a member's `TIMEOUT` onto
   the group token
   ([group cancellation](task-group-cancellation.md#group-deadline) step 4).
3. **The cascade**: `cancelBoundWork` calls `cancel(true)` on the still-incomplete combined
   handle, and Guava then cancels the inputs and the submission loop one by one. Every
   framework cancellation interrupts ([cancellation propagation](cancellation-propagation.md)
   §5.1). Callbacks that lost first-wins still cascade, because cancelling an already-terminal
   future is a no-op.
4. **The execution layer**: tasks that have not yet acquired execution eligibility are marked
   `SKIPPED` and never enter execution; running tasks receive an interruption, and the
   delivery handshake guarantees this interruption cannot land on the next task reusing the
   same thread ([interruption contract](interruption-contract.md#cancel-interrupt-delivery)). For adopted members,
   the mirror forwards the cancellation to the source
   ([adoption contract](task-group-adopted-futures.md) A1).
5. **Cooperative exit**: the execution reads the committed cancellation at a checkpoint or
   blocking adapter and throws a cancellation confirmation carrying the library-origin marker. A
   waiting adapter is woken by its own interrupt window, and a registered `onCancellation` abort
   closes the resource a call is blocked on; both fire from the commit's state listener
   ([interruption contract](interruption-contract.md#checkpoint-waits)).
   The marker only decides the log level of late failures; it plays no part in attribution
   ([interruption contract](interruption-contract.md#task-code-rules)).
6. **Settlement and attribution**: when the task future goes terminal, the cancellation reason is read
   from the token; once frozen it does not change with later cascades
   ([settle attribution](batch-settle-attribution.md)). Every task has exactly one public
   attribution ([group cancellation](task-group-cancellation.md#outcome-attribution-mapping)).
7. **Synchronous exit**: `map` / `runAll` wait uninterruptibly for all results to settle, then
   wait for execution exit within a cleanup budget; unexited executions are reported as data,
   never faked as exited ([synchronous exit](synchronous-scope-exit.md#interruption-and-bounded-cleanup)).

## 4. Token topology per entry point

| Entry point | Token tree | Bound by | Authoritative contract |
|---|---|---|---|
| `Par.map` | Outer token → batch token; elements share the batch token | The batch token binds all element views and the submission loop once | [sliding-window refill](sliding-window-refill.md), [settle attribution](batch-settle-attribution.md) |
| `Par.mapAndCombine` | Batch token → the combine's child token | The batch token binds the elements and the not-yet-submitted combine together; the combine's token is not bound separately | [batch terminal combine](batch-terminal-combine.md) |
| `group().runAll()` | Outer token → group token → one token per member and combine | The group token binds everything; only members with tighter deadlines than the group bind separately | [group cancellation](task-group-cancellation.md#token-structure), [deadline](task-group-cancellation.md#group-deadline) |
| `adopt` member | Same-group member; the source is represented by an in-library mirror | The mirror participates in the group bind; the source is connected only after bind | [adoption contract](task-group-adopted-futures.md) |

One token tree shares one clock domain; the clock and the deadline scheduler are inherited as a
pair ([cancellation propagation](cancellation-propagation.md#deadline-clock-domain)).

## 5. Easily confused facts

- **Future terminality, execution exit, and thread handoff are three different things.** A task
  cancelled while running completes its future immediately while user code may still be
  executing; `executionExitConfirmed()` covers only direct executions and does not recursively
  cover nested calls ([synchronous exit](synchronous-scope-exit.md#decision-and-boundaries)).
- **Cancellation committed ≠ interrupt delivered ≠ I/O stopped.** Interruption is only a
  cooperative signal.
- **`isCancelled()` cannot say who cancelled.** Attribution reads only the committed token
  state ([cancellation propagation](cancellation-propagation.md#own-rules), rule 3).
- **Borrowed threads have lossy isolation.** An inline execution restores the entry interrupt
  flag on exit, so interruptions arriving during the execution are lost
  ([interruption contract](interruption-contract.md#borrowed-thread-isolation)).

## 6. Find documents by question

| Question | Read first |
|---|---|
| Changing `bind`, combined futures, or cascade order | [cancellation propagation](cancellation-propagation.md), then its cheat sheet §6 and rules §7 |
| Changing a group's deadline, fail-fast, or member attribution | [group cancellation](task-group-cancellation.md) |
| Changing attribution of batch elements or the combine | [settle attribution](batch-settle-attribution.md), [batch terminal combine](batch-terminal-combine.md) |
| Changing interrupt handling, checkpoints, or runner exit | [interruption contract](interruption-contract.md), [runner interrupt delivery](runner-interrupt-delivery.md) |
| Changing synchronous waits or the cleanup budget | [synchronous exit](synchronous-scope-exit.md) |
| Changing cancellation forwarding for adopted members | [adoption contract](task-group-adopted-futures.md) |
| Adding a new cancellation-related capability | [first-principles](first-principles.md), [decision-log](decision-log.md), and the rejected directions in [cancellation propagation](cancellation-propagation.md#every-framework-cancellation-interrupts), [token kernel type](cancellation-propagation.md#token-kernel-type) |
