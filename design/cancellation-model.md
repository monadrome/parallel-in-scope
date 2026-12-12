# Cancellation Model Overview

This map connects the cancellation contracts. The linked contracts own all rules.
[Cancellation](interruption-contract.md#cancellation-is-the-semantics) records
why work should stop. Interruption helps the execution observe that decision.

## Cancellation sources

| Source | Internal decision | Contract |
|---|---|---|
| Deadline | `TIMEOUT` from the timer or from a checkpoint or blocking adapter that observes expiry first | [Deadline-aware waits](interruption-contract.md#checkpoint-waits) |
| Fail-fast | The bound arbiter commits `FAIL_FAST` on failure | [Bind protocol](cancellation-propagation.md#bind-protocol) |
| Race | The kth success commits `QUORUM_REACHED`. A miss that puts k out of reach commits `FAIL_FAST`. | [Race decision](batch-race.md) |
| Ancestor | `ParentCancellationLink` propagates cancellation as `PROPAGATED_CANCELLED` | [Parent links](cancellation-propagation.md#parent-listener-release) |
| Request | Any completion of a `cancelOn` source requests `CANCELLED` | [Request inputs](cancellation-propagation.md#explicit-request-cancellation-inputs) |

[Caller interruption](interruption-contract.md#caller-interruption) leaves admitted
work running. `ParRuntime.close()` rejects new work while admitted work drains.
Without committed cancellation, a task throwing `TimeoutException`,
`CancellationException` or `InterruptedException` reports `FAILED(USER_CODE_FAILURE)`.

## Follow a cancellation

1. **Prepare and bind.** A child attaches to its parent at construction, inherits the
   [clock and scheduler](cancellation-propagation.md#deadline-clock-domain) and takes
   the earlier deadline. Register request sources after preparation and before binding.
   [Bind before handoff](../adr/0007-bind-before-submit-and-borrowed-thread-isolation.md)
   so cancellation covers inline execution and a deadline during submission.
2. **Commit.** One `transitionTo` CAS wins from `RUNNING`, releases the parent and
   request links and synchronously notifies state listeners. A tighter member timeout
   [escalates to the group](task-group-cancellation.md#group-deadline) here.
3. **Propagate.** [Guava cancellation](cancellation-propagation.md#setfuture-cancel-bridge)
   carries `cancel(true)` through the combined handle to incomplete inputs and
   submission. Ordinary batches can cascade even after losing the transition.
   [Races](batch-race.md) complete the tally before cancelling candidates and
   suppress a losing timer's cascade.
4. **Deliver.** `ExecutionPhaseHintFuture` skips work that lost its execution claim.
   [Runner handoff](runner-interrupt-delivery.md) keeps the
   [cancellation interrupt](interruption-contract.md#cancel-interrupt-delivery)
   from hitting the next task. [Borrowed threads](interruption-contract.md#borrowed-thread-isolation)
   restore the entry flag and can lose an interrupt received in the meantime.
5. **Observe.** State listeners wake adapter waits and fire registered aborts.
   A checkpoint can acknowledge cancellation. Its [origin marker](interruption-contract.md#task-code-rules)
   selects the late log level. An interrupt alone cannot guarantee I/O has stopped.
6. **Settle and exit.** [Settle attribution](batch-settle-attribution.md) reads the
   committed state through `TokenOutcomes`. `isCancelled()` alone cannot identify
   the source. [Synchronous exit](synchronous-scope-exit.md#interruption-and-bounded-cleanup)
   waits uninterruptibly for results, then allows bounded cleanup. A terminal
   future can precede physical exit. `executionExitConfirmed()` covers direct
   executions only.

## Binding by entry point

| Entry | Ownership | Read first |
|---|---|---|
| `Par.map` | Elements share the batch token. It binds their views and the submission loop once. | [Sliding window](sliding-window-refill.md) |
| `Par.raceK` | The batch token binds the quorum race, which observes each candidate's pinned result. | [Batch race](batch-race.md) |
| `Par.mapAndCombine` | The batch binds elements and the pending combine together. The combine's child token has no separate bind. | [Batch combine](batch-terminal-combine.md) |
| `group().runAll()` | Members and the combine have child tokens. The group binds all work. Only tighter deadlines need separate binding. | [Group topology](task-group-cancellation.md#token-structure) and [attribution](task-group-cancellation.md#outcome-attribution-mapping) |
| `adopt` | The group binds the mirror before connecting its source. The mirror forwards cancellation. | [Adoption](task-group-adopted-futures.md) |

## Before extending cancellation

Check [first principles](first-principles.md), the [decision log](decision-log.md),
[interrupt delivery](cancellation-propagation.md#every-framework-cancellation-interrupts)
and [token visibility](cancellation-propagation.md#token-kernel-type).
The standalone public token proposed for application-built cancellation trees
(`proposal:P0002`) could never reach library work. `Checkpoints` reads only the
kernel-installed token. Public callers observe `TaskTermination`.
