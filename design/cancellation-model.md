# Cancellation Model Overview

This map connects the cancellation contracts. The linked contracts own all rules.
[Cancellation](interruption-contract.md#cancellation-is-the-semantics) records
why work should stop. Interruption helps the execution observe that decision.

## Cancellation sources

| Source | Decision owner |
|---|---|
| Deadline | [Bind and timer](cancellation-propagation.md#deadline-clock-domain), [checkpoint backstop](interruption-contract.md#checkpoint-waits), [member escalation](task-group-cancellation.md#group-deadline) |
| Fail-fast | [Join policy](cancellation-propagation.md#join-policy) |
| Race | [Quorum and deciding miss](batch-race.md#race-decision) |
| Ancestor | [Parent links](cancellation-propagation.md#parent-listener-release) |
| Request | [Request inputs](cancellation-propagation.md#explicit-request-cancellation-inputs) |

[Caller interruption](interruption-contract.md#caller-interruption) and
[runtime shutdown](task-group-lifecycle.md#runtime-quiescence) leave admitted work running.

## Follow a cancellation

1. **Prepare and bind.** [Binding before handoff](cancellation-propagation.md#bind-protocol)
   covers inline execution and expiry during submission.
2. **Commit and propagate.** [Token transitions](cancellation-propagation.md#token-commit)
   separate path confirmation from delivery. Propagation publishes decisions
   before notifying listeners and cancelling bound futures.
   The [Guava bridge](cancellation-propagation.md#setfuture-cancel-bridge) handles cancellation
   before bind.
3. **Deliver.** Follow the [execution claim](task-termination-and-scope.md#execution-claim),
   [runner handshake](interruption-contract.md#cancel-interrupt-delivery) and
   [borrowed-thread restoration](interruption-contract.md#borrowed-thread-isolation).
4. **Observe.** [Checkpoints and new aborts](interruption-contract.md#checkpoint-waits) can
   respond before broadcast delivery. [Checkpoint markers](interruption-contract.md#task-code-rules)
   affect late logging.
5. **Classify and exit.** Distinguish [task reasons](task-group-cancellation.md#outcome-attribution-mapping),
   [scope selection](task-termination-and-scope.md#scope-termination) and
   [execution exit](task-termination-and-scope.md#completion-layers).

## Binding by entry point

| Entry | Ownership | Read first |
|---|---|---|
| `MappedBatch.runAll` | Elements share the batch token. It binds their views and the submission loop once. | [Sliding window](sliding-window-refill.md) |
| `MappedBatch.raceK` | The batch token binds the quorum race, which observes each candidate's pinned result. | [Batch race](batch-race.md) |
| `CombinedBatch.runAll` | The batch binds elements and the pending combine together. The combine's child token has no separate bind. | [Batch combine](batch-terminal-combine.md) |
| `group().runAll()` | Members and the combine have child tokens. The group binds all work. Only tighter deadlines need separate binding. | [Group topology](task-group-cancellation.md#token-structure) and [attribution](task-group-cancellation.md#outcome-attribution-mapping) |
| `adopt` | The group binds the mirror before connecting its source. The mirror forwards cancellation. | [Adoption](task-group-adopted-futures.md) |

## Before extending cancellation

Check [first principles](first-principles.md), [open questions](decision-log.md#execution-lifetime-and-diagnostics),
[interrupt delivery](cancellation-propagation.md#every-framework-cancellation-interrupts)
and [token visibility](cancellation-propagation.md#token-kernel-type).
The standalone public token proposed for application-built cancellation trees
(`proposal:P0002`) could never reach library work. `Checkpoints` reads only the
kernel-installed token. Public callers observe `TaskTermination`.
