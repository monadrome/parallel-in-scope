# Task Termination and Scope Reason Contract

> This document is the current contract for `TaskTermination`, Batch/Group scope termination,
> the execution claim, and live task state. It separates logical termination, execution exit,
> and post-exit observation into three layers; a termination describes the outcome only and
> carries no execution-line fact.

## 1. Logical termination <a id="logical-termination"></a>

Every task publishes exactly one immutable `TaskTermination<T>`, with only three branches:

```text
Success(value)
Failed(FailureCause)
Cancelled(CancellationReason)
```

Public construction goes through the restricted factories `success(value)`, `failed(cause)`, and
`cancelled(reason)` only; each branch carries only its own payload. A termination does not say
whether user code ran: a failure or cancellation means the task may or may not have run, and a
caller whose side effects matter tracks them itself (for example with idempotency keys or
reconciliation). Before compensating, confirm execution exit (§3).

`FailureCause` is a closed final type distinguishing at least `USER_CODE_FAILURE` and
`SUBMISSION_REJECTED`, and keeps the original `Throwable`. `CancellationReason` distinguishes
the [cancellation sources](#cancellation-sources) by kind and carries a diagnostic identity.

`ImmediateResult<T>` is the frozen container for synchronous results and holds the task's
`TaskTermination` directly: `termination()`, `failureCause()`, and `cancellationReason()`. New
code must rely on `TaskTermination`'s kind and cause.
`TaskTermination` has no in-progress branch: a pending task has no termination yet.

## 2. The execution claim and the live view <a id="execution-claim" data-invariant></a>

Pre-register one execution slot per task before any submission, including elements outside
the window and the terminal combine. A prepared view and its task share one record. The
[adopted source](task-group-adopted-futures.md#adopted-exit) defines what occupies that slot
when the library does not execute the task.

`ExecutionRecord`'s `UNCLAIMED -> CLAIMED` CAS is the only linearization point of the
execution claim:

- a cancellation that wins `UNCLAIMED -> SKIPPED` before the claim leaves the record `SKIPPED`,
  and the user callable must never execute; a cancellation landing after the future entered the
  `RUNNING` phase but before the claim CAS races that CAS, and only a cancellation that wins
  `UNCLAIMED -> SKIPPED` releases the callable early;
- a rejected submission skips the record, and the user callable must never execute;
- a cancellation after the claim CAS succeeds leaves the record `CLAIMED` until execution exits,
  even if the callable was never invoked;
- `ExecutionPhaseHintFuture.phase()` is only a non-blocking diagnostic hint: it cannot decide
  the claim and cannot prove thread exit.

Cancellation, rejection, window abandonment and a combine prevented from running must
resolve the same record. A skipped task may already have incurred preparation, queueing,
observation registration or cleanup. Normally the scoped wrapper publishes `EXITED` after
the user callable's `finally`, before normal result listeners. The outer future retries in
its own `finally` in case the inner path failed. The winner of each transition to `EXITED`
or `SKIPPED` MUST signal the record first and release its slot exactly once, even if a
synchronous listener throws. A retry sees the terminal state and cannot recover a missed
release. The last decrement of the shared
atomic count completes a `SettableFuture` directly, supporting both timed waits and
[per-submission runtime tracking](task-group-lifecycle.md#runtime-quiescence).

The claim is an internal mechanism: exit tracking and skipping depend on it, but no public value
reports it.

A task's live view is two independent package-private reads on its `TaskFuture`, one per line,
for library-internal diagnostics only; the public surface stays frozen data:

| Line | Read | Values | Single writer |
|---|---|---|---|
| Result | `termination()` | `null` while pending, then `SUCCESS` / `FAILED` / `CANCELLED` | future settlement, pinned as `TaskTermination` |
| Execution | `executionState()` | `UNCLAIMED -> CLAIMED -> EXITED`, `UNCLAIMED -> SKIPPED` | the execution record's CAS |

- `executionState()` reads only the execution record, never `isDone()`, `phase()`, or the
  delegate's type. It returns `null` for a view with no direct execution: a derived view, the
  group completion summary, or a task created outside a tracked submission.
- The execution state is `EXITED` or `SKIPPED` exactly when the record is no longer
  outstanding, the fact `executionExitConfirmed()` and `unexitedExecutions()` count.
- A non-null `termination()` with `CLAIMED` means the result has settled while execution
  is still outstanding. User code may still be unwinding. `EXITED` appears only after execution exit; `SKIPPED` only after an atomic
  determination that the user code never enters.
- Neither read rewrites the other or an already-published `TaskTermination`. The reads are
  separate, so a pair taken before the scope converges may straddle a transition; no read
  combines them into one value.

No value bridges the two lines: a frozen termination never samples the execution record.

Rejected alternatives (2026-11-25):

- A single combined live enum (the earlier `TaskState`: `PENDING`, `CLAIMED`,
  `RESULT_SETTLED`, `EXITED`). It merged `EXITED` with `SKIPPED`, had no stage for a task
  cancelled before its claim, reported `EXITED` for a rejected submission before any result
  existed, and was derived three different ways depending on the delegate; one derivation
  reported an adopted member `EXITED` while its source was still running. Its two inputs are
  separate atomic values, so no combined read is atomic either.
- A public live view. The public surface is frozen data only; a public live channel (for
  example in-flight tasks in a runtime snapshot) is a new mechanism and needs its own proposal.

The public claim disposition (`ExecutionDisposition`, `CLAIMED` / `NOT_CLAIMED`, sampled into
every `TaskTermination` and taken by the cancelled handler of `fold`) was removed before it
shipped (2026-11-26). Its only consumer would retry tasks that provably never ran, and no such
user is expected; no library logic read the value. It also promised more than the library can
know: an adopted member's source is already running when it joins, so a group-cancelled adopted
member reported `NOT_CLAIMED` while its work could still run. No replacement accessor was added;
adding one later is additive. Rejected alternatives (2026-11-26):

- Keep the shape and only fix the adopted value. The false guarantee goes, but every `fold`
  caller still handles a parameter named after an internal mechanism, and narrowing the public
  shape after 0.5.0 would be a breaking change.
- Rename it to a user-question boolean (for example `startPrevented()`) and move it out of
  `fold`. That still mixes an execution-line fact into the result value, and has no consumer.
- Move a `startPrevented()` fact to `TaskExitObservation`, published after exit. It is the
  cleanest placement, but it still has no consumer; removing the value outright keeps that addition possible.
- An `UNKNOWN` value for adopted members. To a user it means the same as "no proof"; an
  `== CLAIMED` check misses it, and the factories would have to relax the success and
  user-failure rules.
- Best-effort detection, reading the record when the adopted source happens to be a library
  task. It adds a guarantee in rare cases, depends on the argument's runtime type, and
  reintroduces a frozen value that can disagree with the live one.
- Recording the adoption order (cancelled before connect counts as not started). The external
  work may already run before connect, so the guarantee stays false, and the value would have
  to be pinned when the mirror settles.
- A fourth `SKIPPED` termination kind. It puts an execution-line fact into the result type;
  `fold` would need a fourth handler or a cancelled-handler flag again, and a rejected
  submission stays `FAILED`.
- Carrying it in `CancellationReason`. A reason answers why a task was cancelled, not whether
  it started, and a rejected submission has no cancellation reason.
- A separate result type for adopted members. It splits the single outcome vocabulary, so
  every result reader would have to distinguish two types.
- Lazy group input (the P0032 `parAsync(key, par, AsyncCallable)` shape, or an async batch with
  a window) to make "never started" provable for asynchronous work. Eager sources (shared or
  handed-over futures) remain, so `adopt(future)` stays; the proof it would add has no consumer.
  Users who need it today wrap a blocking wait in `par`. See the
  [async supplier trade-off](task-group-adopted-futures.md#adoption-alternatives).

## 3. The three completion layers <a id="completion-layers" data-invariant></a>

### Terminology table and lifecycle timeline

| Event | Evidence | Guarantee |
|---|---|---|
| Future settlement | `Future.isDone()` | The transport result is readable. Its listeners may still be running. |
| Logical termination | [Task classification](#single-attribution) | The task has one immutable outcome. A settled future can be visible before classification finishes. |
| Execution exit | [The execution record](#execution-claim) | Direct task code finished unwinding or cannot start. For adopted work the [source settlement rule](task-group-adopted-futures.md#adopted-exit) applies. |
| Observation publication | `TaskExitObservation` | Final timing and post-exit data are available. The observation future MUST NOT serve as a logical termination signal. |

**Settlement and exit have no fixed order.** A normal callable can exit before its future
settles. Cancellation can settle the future and fix the logical result while task code
ignores interruption. Neither outcome nor exit proves runner handoff. Exit excludes
listeners, TTL restoration, separately started threads, asynchronous I/O and nested scopes.
Confirm each direct user of shared resources, including child calls, before release or
compensation. Use “future completion” and “execution exit” for these distinct facts and
never use the ambiguous “work terminality”.

For a tracked task the ordinary observation path waits for both settlement and a terminal
record, in either order. Publication is outside the user callable's `finally`. A view without an execution slot
waits only for settlement. A
[claimed submission failure](task-group-submission.md#prepared-submission) instead publishes
a skipped snapshot before settling the future, so a cascade cannot overwrite the handoff
failure. The first publication wins. For library-executed tasks, cancellation before
execution and rejection retain their actual outcomes with zero start and end times.
A task failure is observation data.
A snapshot construction failure must complete the observation exceptionally, never leave
it pending or masquerade as a successful snapshot.

[Public freezing](synchronous-scope-exit.md#decision-and-boundaries) samples available data.
[Runtime quiescence](task-group-lifecycle.md#runtime-quiescence) answers a separate question
about shutdown across submissions.

### Explicit execution-exit wait <a id="exit-wait" data-invariant></a>

The package-private Batch and Group runs expose `awaitExecutionExit(Duration)`. It needs no
prior close, cancels nothing and neither extends deadlines nor revives tasks. Check null
(`NullPointerException`), negative duration (`IllegalArgumentException`), then self-wait
through the structural parent chain, including nested inline calls (`IllegalStateException`).
Check interruption before completion. Interruption before or during the wait throws
`InterruptedException` with the flag cleared. Zero allows a single check and oversized
durations saturate.

Success is permanent and establishes happens-before from task-code writes to the waiter.
It requires all direct slots released **and** the observation barrier complete. Group waits
for every member and terminal observation. Batch also waits for every element future and
the [complete observation list](synchronous-scope-exit.md#batch-observation-barrier).
A false result means only that the budget expired. Work may still be unstarted or just
publication may be pending. The frozen public exit flag makes no publication guarantee.

## 4. Scope termination <a id="scope-termination" data-invariant></a>

Batch and Group share a three-state scope shape:

```text
ScopeTermination
  SUCCESS
  FAILED(FailureCause failureCause, @Nullable String failedTask)
  CANCELLED(CancellationReason cancellationReason)
```

The value exposes each branch's payload directly. `failureCause()` and `failure()` are non-null
exactly on `FAILED`; `failedTask()` is present only on `FAILED` and may be null when the recording
path supplies no task identity; `cancellationReason()` is non-null exactly on `CANCELLED`;
`successful()` tests `SUCCESS`. `failure()` returns `failureCause().cause()` by identity, so the
original throwable is never copied. The restricted factories `succeeded()`,
`failed(FailureCause, failedTask)`, and `cancelled(CancellationReason)` are the only construction
paths: a branch cannot carry another branch's payload, so no runtime cross-kind validation is
needed, and the factories keep the non-null checks for their required payloads.

The former public `ScopeTerminationCause` wrapper and its duplicate `Kind` are deleted, and
`ScopeTermination.cause()` is removed. The wrapper stored one branch fact twice and introduced a
second `Kind` enum for the same decision, so every read crossed a type boundary for data the scope
value can hold itself; the duplicated vocabulary also let the two enums drift apart. `SUCCESS`
replaces the former `SUCCEEDED` spelling so the scope branch matches `TaskTermination.Kind.SUCCESS`
and `ImmediateResult.successful()`; keeping a separate spelling for the same concept forced readers
to translate without preserving any distinction. `TaskTermination`, `CancellationReason`, and the
internal token vocabulary keep their names and values.

Batch keeps elements by input index; Group keeps results by key, member, and terminal combine.
Sharing the three states still allows different aggregation rules. Batch keeps element
counts, and Group keeps the failed key, member snapshots, and combine attribution.

The [race decision](batch-race.md#race-decision) governs `raceK` separately from its
underlying element batch. For ordinary Batch and Group results, a scope keeps only one
primary termination. It is derived once, when the scope freezes, from the
frozen member terminations and the scope token's committed state; the order in which members
settled never enters the derivation. The rules, in priority order:

- **Batch** (`TaskBatch`): the first `FAILED` element in input order (with no `failedTask`
  identity, since every element shares the batch name); the caller's own cancellation of the
  batch (`CANCELLED_BY_CALLER` with the batch name); `SUCCESS` when no element was cancelled; the
  first element cancelled directly (its own `CANCELLED_BY_CALLER`), which triggered any cascade;
  the first cancelled element's reason, which every element reads from the one batch token.
  A batch assembled from settled elements without a token uses the same selection rule,
  omitting only the token check. A separate scan for the first cancellation could select
  a cascade victim ahead of the element that triggered it. The batch name identifies
  the scope and supplies no individual failed task identity.
- **Group** (`TaskGroup`): the first `FAILED` task, members in declaration order and then the
  terminal combine, with that task's name as `failedTask`; `SUCCESS` when every member and the
  combine succeeded; the first task cancelled directly, as `CANCELLED_BY_MEMBER` with its name;
  the caller's own cancellation of the group (`CANCELLED_BY_CALLER` with the group name); the
  group token's committed state through `TokenOutcomes`, defaulting to `CANCELLED_BY_CALLER`
  when no path committed.
- A recorded failure therefore always outranks a cancellation, even one that committed first; an
  `ABORTED_BY_FAIL_FAST` cancellation is only ever a consequence on siblings and names the scope
  only when nothing else does.
- `termination()`, `failedTaskName()`/`failedTaskResult()`, `orThrow()`, and the group values
  future name the same failed task, so two failures racing in one run cannot make them disagree.

Rejected alternative (2026-11-28): the arrival-order `ScopeTerminationAccumulator`, a
first-writer-wins compare-and-set with a provisional fail-fast slot. When two elements of a
batch failed and the later-indexed one settled first, `termination().failure()` named that one
while `orThrow()` and `failedTaskResult()` selected the first in input order; a group kept the
failed task name and the primary termination in two separate first-writer slots that could name
different members. The same run could thus report two different primary failures, and the
reported one depended on scheduling.

`TaskBatchResult.termination()` and `TaskGroupResult.termination()` return this frozen
projection. An empty scope has only `SUCCESS`, with no failure or cancellation payload.

## 5. Cancellation and source identity <a id="cancellation-sources"></a>

Tasks and scopes use the following cancellation reasons.

| Category | Semantics |
|---|---|
| `CANCELLED_BY_CALLER` | Direct cancellation by the caller, including a [request signal](cancellation-propagation.md#explicit-request-cancellation-inputs) that cancels the scope |
| `CANCELLED_BY_PARENT_SCOPE` | Cancellation propagated from the enclosing scope, including to tasks cancelled by that scope's request signal |
| `DEADLINE_EXCEEDED` | The effective deadline expired |
| `ABORTED_BY_FAIL_FAST` | A [fail-fast cascade](cancellation-propagation.md#join-policy), including a skipped combine under `AWAIT_ALL` |
| `CANCELLED_BY_MEMBER` | A scope cancellation caused by direct member cancellation |
| `QUORUM_REACHED` | [`MappedBatch.raceK`](batch-race.md) already accepted its `k` winners. The race scope itself is `SUCCESS`. |

For an [adopted future](task-group-cancellation.md#outcome-attribution-mapping),
distinguish the member's own reason from the [group's primary termination](#scope-termination).

Reason objects carry a source identity, used especially for diagnosing multi-level parents and
multiple members. Enum names cannot substitute for source identity. A task's cancellation reason
is expressed only by `CancellationReason`; the kernel keeps no second attribution vocabulary
(see §6).

## 6. The single source of attribution <a id="single-attribution" data-invariant></a>

Read one frozen termination value and query live state separately:

```java
ImmediateResult<Value> result = ...;
TaskTermination<Value> termination = result.termination();
switch (termination.kind()) {
    case SUCCESS:
        return termination.value();
    case FAILED:
        log(termination.failureCause());
        break;
    case CANCELLED:
        log(termination.cancellationReason());
        break;
    default:
        throw new AssertionError("unknown termination kind");
}
```

Every task has exactly one public attribution. Use the
[batch settle pin](batch-settle-attribution.md#settle-attribution) or the
[group classification](task-group-cancellation.md#outcome-attribution-mapping) in
`memberCompleted`. The latter also defines how committed token state distinguishes a
cancellation signal from a user failure. Reports count frozen data without rereading tokens.

Public observations in `completions()`, `members()` and `terminal()` MUST carry the same
termination as the corresponding `ImmediateResult`. Compose them with
`TaskExitObservation.withResult`. The internal task and batch aggregate observation futures
keep their original snapshots for kernel and test use. Their token readings MUST NOT
determine the result or escape unchanged as public observations. An element can observe
a later token state at exit. A group sibling or batch combine can observe its own child
token before or after propagation, yielding `CANCELLED_BY_CALLER` or
`CANCELLED_BY_PARENT_SCOPE` internally while the frozen reason is `ABORTED_BY_FAIL_FAST`.
Exposing both answers was rejected because there is no separate public event consumer and
the two reads would disagree about one task.

The development line previously kept an internal outcome enum as the old vocabulary and
projected `TaskTermination` from it. That projection is deleted: the dual model was lossy —
reason categories drifted through the round trip (`CANCELLED_BY_MEMBER` and `DEADLINE_EXCEEDED`
were flattened and then rebuilt as `CANCELLED_BY_CALLER`), one fact was stored twice per task in
the termination and the outcome, and the observation snapshot and the frozen result could be
attributed independently. The rejected alternative was to keep the legacy enum as the internal
vocabulary with the new model as a projection only: it demotes the documented model to a derived
view, and four attribution defects found in review (a token-committed cancellation projected as
a user failure, a fail-fast replayed before its trigger, an early callable release before the
claim, and caller/member/parent sources flattened) all stemmed from such after-the-fact
classification.

P0037's staged path consumes `TaskTermination`'s three branches and `CancellationReason`. Java 8
has no sealed unions, so all public result types use final classes, private constructors, and
restricted factories.

## 7. Invariants

Every rejection, window abandonment, inline guard and cancellation interleaving must
reach a terminal result. Leave no future pending. Preserve secondary events in individual
task results even though the [scope](#scope-termination) selects one primary termination.
