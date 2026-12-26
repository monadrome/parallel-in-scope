# Design Document Routes

Start with the question below or the topic in **Live contracts**. Each owner
states the current rule and the trade-offs that still matter. Proposals and
analysis supply ideas only. For a parked idea, check the
[reconsideration trigger](decision-log.md#deferred-questions).

Before edits, read [documentation maintenance](../contributing/documentation.md)
and check `git status --short design/` for drafts. For new capabilities and
contracts, follow [first principles](first-principles.md) and the
[proposal lifecycle](proposal-lifecycle.md). Flag decisions for the maintainer
under the [delivery rules](../contributing/delivery.md).

## How to find a shared rule

### Invariant owners <a id="invariant-owners"></a>

Start with the decision that can change. Each row points to its full rule. When several
decisions interact, follow the relevant rows together. Use the live contracts below for
local effects, exceptions and related decisions.

| Decision | Owner |
|---|---|
| Can settlement, execution exit or observation publication happen first? | [Completion layers](task-termination-and-scope.md#completion-layers) |
| Who owns a ScopeLocal binding, when is access revoked and what survives capture? | [Application inputs](task-group-lifecycle.md#scope-inputs) |
| When does a batch declaration advance, start work or become unusable? | [Batch declaration](task-group-api-and-options.md#batch-declaration) |
| Can this prepared task still enter user code or release its slot? | [Execution claim](task-termination-and-scope.md#execution-claim) |
| Which failures must be recorded before settling a handoff? | [Prepared submission](task-group-submission.md#prepared-submission) |
| What counts as exit for externally owned execution? | [Adopted sources](task-group-adopted-futures.md#adopted-exit) |
| Which cancellation inputs must be wired before handoff? | [Binding](cancellation-propagation.md#bind-protocol) |
| Who commits cancellation and starts propagation? | [Token commit](cancellation-propagation.md#token-commit) |
| Does a non-success stop siblings? | [Join policy](cancellation-propagation.md#join-policy) |
| Which clock and arithmetic govern deadlines? | [Deadline clock domain](cancellation-propagation.md#deadline-clock-domain) |
| Which member timers bind or escalate? | [Group deadlines](task-group-cancellation.md#group-deadline) |
| Who preserves the waiting caller’s interrupt flag? | [Caller interruption](interruption-contract.md#caller-interruption) |
| When can cancellation interrupt a runner? | [Interrupt delivery](interruption-contract.md#cancel-interrupt-delivery) |
| Does a signal count as failure or cancellation, and with which reason? | [Token mapping](task-group-cancellation.md#outcome-attribution-mapping) |
| When does a batch element pin its outcome? | [Settle attribution](batch-settle-attribution.md#settle-attribution) |
| Which attribution reaches public observations? | [One task outcome](task-termination-and-scope.md#single-attribution) |
| Which task or token decides the primary scope result? | [Scope termination](task-termination-and-scope.md#scope-termination) |
| When do winners or misses decide a race? | [Race decision](batch-race.md#race-decision) |
| Who publishes the internal group result and when? | [Group convergence](task-group-lifecycle.md#group-convergence) |
| What freezes when a synchronous call runs out of cleanup time? | [Public return](synchronous-scope-exit.md#decision-and-boundaries) |
| What does closing an internal group cancel and await? | [Group close](task-group-cancellation.md#close-and-execution-exit) |
| What must be visible after an explicit execution-exit wait? | [Exit wait](task-termination-and-scope.md#exit-wait) |
| When has a closed runtime drained? | [Runtime quiescence](task-group-lifecycle.md#runtime-quiescence) |

## Live contracts

### Groups and results

| Document | Summary |
|---|---|
| [Typed group declarations](group-one-shot-api-refactor-codex.md) | One-shot drafts, member names and TaskKey reads |
| [Options and results](task-group-api-and-options.md) | Batch declarations, group and batch boundaries, validation, queue admission and logging |
| [Group lifecycle](task-group-lifecycle.md) | Parent selection, ScopeLocal ownership, ScopeContext capture, convergence and runtime shutdown |
| [Adopted futures](task-group-adopted-futures.md) | External ownership, cancellation and values |
| [Group combine](task-group-terminal-combine.md) | All-success gate, execution thread and inline guard |
| [Synchronous return](synchronous-scope-exit.md) | Cleanup, frozen results, aggregate reads and late failures |

### Batches and races

| Document | Summary |
|---|---|
| [Batch window](sliding-window-refill.md) | Refill, backpressure and abandonment |
| [Element outcomes](batch-settle-attribution.md) | Which result freezes at settlement |
| [Race winners](batch-race.md) | First k successes, interruption of remaining tasks and race results |
| [Batch combine](batch-terminal-combine.md) | Lifecycle and attribution of the all-success combine |

### Execution and context

| Document | Summary |
|---|---|
| [Submission](task-group-submission.md) | Validation, preparation, rejection and the shared execution kernel |
| [Task and scope outcomes](task-termination-and-scope.md) | Execution claims, settlement, observation and exit waits |
| [Execution phase](execution-future-simplification.md) | Phase queries and queue cleanup |
| [Wrapping and extensions](extension-and-wrapping.md) | Executors, callables and context restoration |

### Cancellation and interruption

| Document | Summary |
|---|---|
| [Cancellation map](cancellation-model.md) | Start here for cancellation changes across layers |
| [Propagation](cancellation-propagation.md) | Token binding, deadlines, join policy and request signals |
| [Group cancellation](task-group-cancellation.md) | Member timeouts, fail-fast, skipped binding and attribution |
| [Interruption](interruption-contract.md) | Role-specific flag handling, blocking waits and inline execution |
| [Runner handoff](runner-interrupt-delivery.md) | Proof of interrupt delivery and runner exit |

### Executors and diagnostics

| Document | Summary |
|---|---|
| [Executor dependencies](task-graph.md) | Binding, identity, admission edges, cycles and reports |
| [Task identity](task-identity.md) | Unit and group-run IDs |
| [Task group observability and verification](task-group-observability%2Dand-verification.md) | Group observation, executor waits, race invariants, [statistics and Micrometer](task-group-observability%2Dand-verification.md#runtime-statistics) and [optional timings](task-group-observability%2Dand-verification.md#duration-measurements) |

### Design and maintenance

| Document | Summary |
|---|---|
| [First principles](first-principles.md) | Evaluate a new capability or mechanism |
| [Proposal lifecycle](proposal-lifecycle.md) | Intake, landing, retirement and analysis drafts |
| [Decision log](decision-log.md) | Deferred questions and proposal dispositions. Advisory only |
| [Issue automation](issue-automation.md) | Triage, labels and unattended delivery |

For package and queue ownership see [core](../core/AGENTS.md). For fixtures and
test runtimes see [test design](../verification/testing.md). The
[comment conventions](../contributing/conventions.md#comments) cover local proofs.
For user-facing decisions see the [design review](../docs/en/design/philosophy.md)
and [API trade-offs](../docs/en/design/idea-graveyard.md) in English or
[Chinese](../docs/zh/design/idea-graveyard.md).

## In-flight proposals
| Proposal | Summary |
|---|---|
| [proposal/P0037-future-path-staged-outcome-api.md](proposal/P0037-future-path-staged-outcome-api.md) | Unify Future/Result result handling with `FuturePath`'s staged API, hiding state queries and guaranteeing exhaustive handling of the four terminal stages (success, user failure, submission rejection, cancellation) through compile-time chained stages |
| [proposal/P0036-complexity-review-signals.md](proposal/P0036-complexity-review-signals.md) | Complexity attention-routing evidence in gray evaluation; no quality score and no CI gate |
