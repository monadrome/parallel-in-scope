# Design Document Routes

Read the matching table rows only, not the whole directory. Live contracts govern current
implementation; in-flight proposals and analysis are inputs, not current contracts.
Read subject-linked ADRs for rationale and boundaries: current behavior contracts take
precedence over historical core ADRs, while non-core boundary/process ADRs remain authoritative
until superseded. Accepted ADRs' unreplaced parts remain valid; partially superseded records
must be read with successors; superseded records explain history, not current behavior.

Before editing design documentation, read
[documentation maintenance](../.agents/skills/project-delivery/references/documentation.md),
which owns the full document-maintenance principles, lifecycle, and gate-coupled structures.
In particular, principle 9 owns analysis-draft handling and principle 10 places decision
rationale in an ADR, the owning contract's rejected alternatives, or the decision log.
For new capabilities/contracts, also read `first-principles.md` and `proposal-lifecycle.md`;
follow the root task route's maintainer-direction gate before implementation.

Keep the `Live contracts` and `In-flight proposals` headings and table shapes aligned with
`scripts/check-design-routes.py`. No analysis or archive rows; do not load archived proposals
by default. Check `git status --short design/` for uncommitted analysis inputs.

## Live contracts

### TaskGroup (independent parallel task groups)

| Document | Summary |
|---|---|
| [group-one-shot-api-refactor-codex.md](group-one-shot-api-refactor-codex.md) | Group declaration: the one-shot typed draft and `TaskKey<T>` reads; read when changing how groups are declared |
| [synchronous-scope-exit.md](synchronous-scope-exit.md) | Synchronous exit of `runAll`/`map`: results, aggregate reads, cleanup, log levels of late failures; read when changing scope return or late-failure logging |
| [task-group-api-and-options.md](task-group-api-and-options.md) | Group/Batch boundary, option and result types; read when adding an option or changing result shapes |
| [task-group-lifecycle.md](task-group-lifecycle.md) | Group object and context lifecycles, TTL boundaries, the three parents, state machine; read when changing group runtime state or member TTL capture |
| [task-group-submission.md](task-group-submission.md) | Freeze and uniform submission, rejection, the shared kernel; read when changing admission or handoff |
| [task-group-cancellation.md](task-group-cancellation.md) | Group token topology, fail-fast, deadlines, members that skip bind, `originState()` attribution; read when changing group cancellation or timeouts |
| [task-group-observability-and-verification.md](task-group-observability-and-verification.md) | Group observation snapshots, executor-wait rules, invariants; read when changing group observation or races |
| [task-group-terminal-combine.md](task-group-terminal-combine.md) | The optional group terminal combine; read when changing combine gating, threads, or its inline guard |
| [batch-terminal-combine.md](batch-terminal-combine.md) | `Par.mapAndCombine` combine invariants; read when changing the batch combine's lifecycle or attribution |
| [batch-settle-attribution.md](batch-settle-attribution.md) | Batch elements attributed when they settle; read when changing how batch outcomes freeze |
| [task-group-adopted-futures.md](task-group-adopted-futures.md) | Group members adopting external futures; read when changing `adopt` ownership, cancellation, or values |
| [task-termination-and-scope.md](task-termination-and-scope.md) | `[beta]` Task and scope termination model, the single primary termination of a Batch or Group; read when changing termination, claims, or primary-termination selection |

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
| [task-identity.md](task-identity.md) | `[beta]` Unit and group-run identities (`TaskId`); read when minting or comparing task identities |

Related decisions:

- [ADR 0016](../adr/0016-remove-tasktype-and-workload-fit-screening.md): no workload declaration
  (`TaskType`), submission-time declaration comparison, or low-CPU screening; it supersedes
  [ADR 0008](../adr/0008-tasktype-as-workload-fit-diagnostic.md) and
  [ADR 0010](../adr/0010-always-on-workload-fit-screening.md), which keep the history.
- [ADR 0014](../adr/0014-logging-backend-boundary.md): core logging stays on JUL, and the
  application bridges to other logging backends through configuration or a bridge; logging
  remains best effort, with reliable diagnosis carried by the report APIs.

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
| [llm-review-benchmark.md](llm-review-benchmark.md) | The `/multi-review` CLI and benchmark protocol; read when changing review runs, verdicts, or metrics |
| [proposal-lifecycle.md](proposal-lifecycle.md) | Proposal tracking, landing, and rejection; read when maintaining proposals or harvesting analysis drafts |

Related decisions and engineering entries:

- [ADR 0001](../adr/0001-layered-cartesian-concurrency-testing.md): layered Cartesian
  concurrency testing; its `TaskType`-related parts are superseded by ADR 0008 and ADR 0016.
- [ADR 0009](../adr/0009-comment-minimization-and-placement.md): comment retention and
  placement principles; the implementation-note and local-proof placement parts are superseded
  by ADR 0012.
- [ADR 0011](../adr/0011-demo-and-verification-stay-on-junit-5.md): the JUnit major versions
  and test-runtime boundaries of the root tests versus the demo/verification consumers.
- [ADR 0012](../adr/0012-contract-and-implementation-comment-layers.md): the layering of call
  contracts, implementation notes, and local correctness proofs.
- Engineering rules and verification load by task: [root AGENTS.md](../AGENTS.md),
  [demo/AGENTS.md](../demo/AGENTS.md), [PIT](../verification/pit.md),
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
| [proposal/P0042-group-values-result-reduction.md](proposal/P0042-group-values-result-reduction.md) | Optional removal of `TaskGroupResult.valuesResult()` in favor of `termination()` plus `valuesOrThrow()`; weighed against the data branch keeping the cause and adapting to Guava |
| [proposal/P0041-registration-enqueue-refusal.md](proposal/P0041-registration-enqueue-refusal.md) | Declare `rejectEnqueue` once per registered executor instead of per unit; fail registration on a queue that cannot honor it; removal rejected because only refusal makes a `ThreadPoolExecutor` grow before queueing |
| [proposal/P0040-batch-race-k.md](proposal/P0040-batch-race-k.md) | `Par.raceK`: the first `k` successful batch elements win; interrupt unfinished work on decision without treating a won race as a cancelled scope |
| [proposal/P0037-future-path-staged-outcome-api.md](proposal/P0037-future-path-staged-outcome-api.md) | Unify Future/Result result handling with `FuturePath`'s staged API, hiding state queries and guaranteeing exhaustive handling of the four terminal stages (success, user failure, submission rejection, cancellation) through compile-time chained stages |
| [proposal/P0036-complexity-review-signals.md](proposal/P0036-complexity-review-signals.md) | Complexity attention-routing evidence in gray evaluation; no quality score and no CI gate |
| [proposal/P0002-api-surface-reduction.md](proposal/P0002-api-surface-reduction.md) | Public API reduction candidates and later counter-evidence; re-verify the historical inventory by downstream capability and migration cost |
| [proposal/P0020-deadline-attribution-policy.md](proposal/P0020-deadline-attribution-policy.md) | The RUNNING-clock fallback policy choice remaining from P0015; does not override real events, first-wins, or the current settle attribution |
