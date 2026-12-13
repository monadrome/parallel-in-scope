# Design Document Routes

Read the matching table rows only, not the whole directory. Live contracts govern current
implementation; in-flight proposals and analysis are inputs, not current contracts.
Read subject-linked ADRs for rationale and boundaries: current behavior contracts take
precedence over historical core ADRs, while non-core boundary/process ADRs remain authoritative
until superseded. Accepted ADRs' unreplaced parts remain valid; partially superseded records
must be read with successors; superseded records explain history, not current behavior.

Before editing design documentation, read
[documentation maintenance](../contributing/documentation.md),
which owns the full document-maintenance principles, lifecycle, and gate-coupled structures.
In particular, principle 9 owns analysis-draft handling and principle 10 places decision
rationale in an ADR, the owning contract's rejected alternatives, or the decision log.
For new capabilities/contracts, also read `first-principles.md` and `proposal-lifecycle.md`;
follow the root task route: decide, record the decision with rejected alternatives, and implement
on a PR whose `Needs maintainer` items carry it to the final confirmation.

Keep the `Live contracts` and `In-flight proposals` headings and table shapes aligned with
`scripts/check-design-routes.py`. Keep analysis and deferred questions out of the tables. When revisiting a
parked idea, read [deferred questions](decision-log.md#deferred-questions). Check `git status --short design/` for uncommitted analysis inputs.

### Invariant owners <a id="invariant-owners"></a>

Start with the decision that can change. Each row points to its full rule. When several
decisions interact, follow the relevant rows together. Use the live contracts below for
local effects, exceptions and related decisions.

| Decision | Owner |
|---|---|
| Can settlement, execution exit or observation publication happen first? | [Completion layers](task-termination-and-scope.md#completion-layers) |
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

### TaskGroup (independent parallel task groups)

| Document | Summary |
|---|---|
| [group-one-shot-api-refactor-codex.md](group-one-shot-api-refactor-codex.md) | Group declaration: the one-shot typed draft and `TaskKey<T>` reads; read when changing how groups are declared |
| [synchronous-scope-exit.md](synchronous-scope-exit.md) | Synchronous exit of `runAll`/`map`: results, aggregate reads, cleanup, log levels of late failures; read when changing scope return or late-failure logging |
| [task-group-api-and-options.md](task-group-api-and-options.md) | Group/Batch boundary, option and result types; read when adding an option or changing result shapes |
| [task-group-lifecycle.md](task-group-lifecycle.md) | Group state, three parents, TTL capture and runtime shutdown. Read for group convergence, parent resolution or service retention |
| [task-group-submission.md](task-group-submission.md) | Freeze and uniform submission, rejection, the shared kernel; read when changing admission or handoff |
| [task-group-cancellation.md](task-group-cancellation.md) | Group token topology, fail-fast, deadlines, members that skip bind, `originState()` attribution; read when changing group cancellation or timeouts |
| [task-group-observability-and-verification.md](task-group-observability-and-verification.md) | Group observation snapshots, executor-wait rules, invariants; read when changing group observation or races |
| [task-group-terminal-combine.md](task-group-terminal-combine.md) | The optional group terminal combine; read when changing combine gating, threads, or its inline guard |
| [batch-race.md](batch-race.md) | `Par.raceK`: the first `k` successful batch elements win and unfinished work is interrupted without making the race a cancelled scope; read when changing the race decision, its token state, or its result |
| [batch-terminal-combine.md](batch-terminal-combine.md) | `Par.mapAndCombine` combine invariants; read when changing the batch combine's lifecycle or attribution |
| [batch-settle-attribution.md](batch-settle-attribution.md) | Batch elements attributed when they settle; read when changing how batch outcomes freeze |
| [task-group-adopted-futures.md](task-group-adopted-futures.md) | Group members adopting external futures; read when changing `adopt` ownership, cancellation, or values |
| [task-termination-and-scope.md](task-termination-and-scope.md) | Batch and Group lifetime events, claims, explicit exit waits and result attribution. Read for ordering or guarantees across these events |

Related decisions (load only when the task touches the corresponding decision background or boundary):

- [ADR 0002](../adr/0002-separate-task-execution-and-future-lifecycle.md): separation of
  execution-side and result-side enhancement, completion-driven admission; placeholder
  admission, late bind, purge, and refill have been partially superseded by later decisions or
  contracts.
- [ADR 0005](../adr/0005-globalpar-executor-binding.md): executor topology, batch context, and
  cross-resource observation; current naming, options, and lifecycle follow this subject's live
  contracts (partially superseded).
- [ADR 0007](../adr/0007-bind-before-submit-and-borrowed-thread-isolation.md): bind before
  submit, prepared views, and borrowed-thread isolation.

### Observability and diagnostics

| Document | Summary |
|---|---|
| [task-graph.md](task-graph.md) | Runtime executor wait graph; read when changing wait recording, cycle detection, or its reports |
| [task-identity.md](task-identity.md) | Unit and group-run identities (`TaskId`); read when minting or comparing task identities |

Related decisions:

- [ADR 0016](../adr/0016-remove-tasktype-and-workload-fit-screening.md) removed workload declarations,
  comparison, and low-CPU screening. [Earlier designs](decision-log.md#workload-screening).
- [ADR 0017](../adr/0017-slf4j-core-logging.md) moved core logging from
  [JUL](decision-log.md#jul-logging) to `slf4j-api` without a bundled provider. Reports carry
  reliable diagnostics.

### Cancellation and queues

| Document | Summary |
|---|---|
| [cancellation-model.md](cancellation-model.md) | Navigation map of the cancellation layers (no rules); read first before changing any cancellation mechanism |
| [cancellation-propagation.md](cancellation-propagation.md) | Guava cancellation-propagation mechanics `bind` relies on; read when wiring futures to tokens |
| [sliding-window-refill.md](sliding-window-refill.md) | Event-driven sliding-window refill; read when changing batch windowing, refill threads, or abandonment |

Related decisions:

- [ADR 0013](../adr/0013-standalone-blocking-queues-artifact.md): the standalone artifact and
  package boundary for general-purpose blocking queues; `SubmissionAwareBlockingQueue` remains
  in core.
- [ADR 0015](../adr/0015-blocking-queues-standalone-repository.md): blocking-queues sources
  moved out of this repository; queue sources, tests, and the [draining queue contract](https://github.com/monadrome/blocking-queues/blob/main/design/draining-queue-contract.md)
  belong to the standalone repository, with core consuming releases via
  `blocking-queues.version`.
- Retired ADRs (0003 automatic purge, 0004 abrupt-close, 0006 same-artifact release): their
  conclusions and rejection reasons are in the Queues section of
  [decision-log.md](decision-log.md); current rules follow execution-future-simplification,
  the standalone repository's draining queue contract, and ADR 0013/0015 respectively.

### Extension and wrapping

| Document | Summary |
|---|---|
| [extension-and-wrapping.md](extension-and-wrapping.md) | The extension boundary and self-wrapping rules; read when wrapping executors, Callables, or context |
| [interruption-contract.md](interruption-contract.md) | Interrupt-flag rules P1–P4 and per-role duties; read when code touches interruption or blocking waits |
| [runner-interrupt-delivery.md](runner-interrupt-delivery.md) | The runner exit and cancel-interrupt handshake proof; read when changing runner exit or interrupt delivery |
| [execution-future-simplification.md](execution-future-simplification.md) | Non-blocking execution phase queries and removed auto-purge; read when changing `phase()` or queue cleanup |

### Repository process

| Document | Summary |
|---|---|
| [issue-automation.md](issue-automation.md) | The optional issue triage and unattended runner; read when changing the runner, its labels, or its gates |
| [proposal-lifecycle.md](proposal-lifecycle.md) | Proposal tracking, landing, and rejection; read when maintaining proposals or harvesting analysis drafts |

Related decisions and engineering entries:

- [ADR 0001](../adr/0001-layered-cartesian-concurrency-testing.md): layered Cartesian
  concurrency testing; its `TaskType`-related parts are superseded by ADR 0016.
- [ADR 0009](../adr/0009-comment-minimization-and-placement.md): comment retention and
  placement principles; the implementation-note and local-proof placement parts are superseded
  by ADR 0012.
- [ADR 0011](../adr/0011-demo-and-verification-stay-on-junit-5.md): the JUnit major versions
  and test-runtime boundaries of the root tests versus the demo/verification consumers.
- [ADR 0012](../adr/0012-contract-and-implementation-comment-layers.md): the layering of call
  contracts, implementation notes, and local correctness proofs.
- Engineering rules and verification load by task: [root AGENTS.md](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.6.0/AGENTS.md),
  [demo/AGENTS.md](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.6.0/demo/AGENTS.md), [PIT](../verification/pit.md),
  [Lincheck](../verification/lincheck.md), [SpotBugs](../verification/spotbugs.md).

### Design philosophy and decision records

| Document | Summary |
|---|---|
| [first-principles.md](first-principles.md) | The project's axioms and evaluation criteria; read first when evaluating any new feature or concept |
| [decision-log.md](decision-log.md) | Rejected, superseded, or harvested directions with reasons; read before reopening an old direction |
| [docs/zh/design/philosophy.md](../docs/zh/design/philosophy.md) ([en](../docs/en/design/philosophy.md)) | The subtraction philosophy (published page); read when judging whether a feature fits the project |
| [docs/zh/design/idea-graveyard.md](../docs/zh/design/idea-graveyard.md) ([en](../docs/en/design/idea-graveyard.md)) | Capabilities not provided, with alternatives (published page); read before introducing a feature |

## In-flight proposals
| Proposal | Summary |
|---|---|
| [proposal/P0041-registration-enqueue-refusal.md](proposal/P0041-registration-enqueue-refusal.md) | Declare `rejectEnqueue` once per registered executor instead of per unit; fail registration on a queue that cannot honor it; removal rejected because only refusal makes a `ThreadPoolExecutor` grow before queueing |
| [proposal/P0037-future-path-staged-outcome-api.md](proposal/P0037-future-path-staged-outcome-api.md) | Unify Future/Result result handling with `FuturePath`'s staged API, hiding state queries and guaranteeing exhaustive handling of the four terminal stages (success, user failure, submission rejection, cancellation) through compile-time chained stages |
| [proposal/P0036-complexity-review-signals.md](proposal/P0036-complexity-review-signals.md) | Complexity attention-routing evidence in gray evaluation; no quality score and no CI gate |
