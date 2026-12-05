## 3. Public results <a id="public-results"></a>

| API | Semantics |
|---|---|
| Par.map | Synchronous TaskBatchResult<T> |
| Each group stage.runAll | Synchronous TaskGroupResult<R>, keeping the one-shot, creating-thread, and stage guards |
| Batch.results | Input-ordered ImmutableList<ImmediateResult<T>> |
| Batch.termination | ScopeTermination three-state snapshot and a single primary cause |
| Group.results / resultOf / resultAt | Untyped terminal containers by name/position |
| Group.resultOf(TaskKey) | Immediate member or terminal container read by the original declaration key's object identity; rules in the [group declaration contract](group-one-shot-api-refactor-codex.md#typed-declaration-keys) |
| Group.valuesResult | ImmediateResult<GroupValues>; a combine failure also fails the aggregate |
| Group.termination | ScopeTermination three-state snapshot, retaining the failed task, member results, and source identity |
| Group.terminalResult | @Nullable ImmediateResult<R>; null only means no combine |
| valuesOrThrow / terminalValueOrThrow / orThrow | Immediate reads: no waiting, no flag consumption |
| executionExitConfirmed / unexitedExecutions | At-return direct-execution exit state: shallowly immutable, no polling |
| Batch.completions | Input-ordered @Nullable TaskExitObservation list; missing entries are null |
| Group.members / terminal | Available final snapshots; missing members omitted, missing combine null |

TaskGroup, TaskFuture, TaskBatch, and TaskGroupReport are all package-private.
Par.submit/submitBatch serve only the internal kernel; public results hold no executor, token,
future, or user Callable. The old run objects are kept internally for cancellation, scheduling,
observation barriers, and the existing concurrency tests. Group results hold a pure-data
internal convergence report; public member observations are rebuilt from completed observation
signals, retaining the real success values and final times. Counts cover all tasks even when a
final observation is missing.

**Every non-success public ImmediateResult carries a non-null throwable; a success result may be
null, and a null value is legitimate.** Meanwhile, `termination()` is a three-branch logical
termination with no `RUNNING`; submission failure is expressed through
`FailureCause.Kind.SUBMISSION_REJECTED`, and cancellation through `CancellationReason`. The
factories are typed: `failed(FailureCause)` stores the cause's throwable, and
`cancelled(CancellationReason, Throwable)` requires a non-null reason and a non-null Throwable;
valueOrThrow's Left uniformly throws ExecutionException whose cause is the stored original.
Member results are normalized by the kernel: `FAILED` results (`USER_CODE_FAILURE` or
`SUBMISSION_REJECTED`) and existing CancellationExceptions keep the original object; other
`CANCELLED` terminations freeze as a LeanCancellationException named with the task name and the
`CancellationReason.Kind` (the original exception kept in the cause chain). Successful nulls and
failures are distinguished by `termination().kind()`.

**The exception of group-level valuesResult**: when the group already has a recorded failed
member or terminal combine, the container is `FAILED` with that task's `FailureCause` (the
business exception as-is, not normalized), matching the failure-first scope termination even
when a deadline or cancellation also committed — the container is constructed in finish()
directly from the frozen scope termination and does not take the member-result normalization
path. Only when the group has no recorded failure is the container `CANCELLED` with the scope's
`CancellationReason` and a LeanCancellationException naming its kind. The adapter therefore only
promises "the stored original as the ExecutionException.cause", not an exception type.

Aggregate reads (`TaskBatchResult`, `BatchCombinedResult`, `TaskGroupResult`) share one rule.
`orThrow()` is the only failure gate of each result, and `valuesOrThrow()` and
`terminalValueOrThrow()` pass through it first. The selected failure: for a batch, the first
`FAILED` element (`USER_CODE_FAILURE` or `SUBMISSION_REJECTED`) in input order; for
batch+combine, elements first, then the combine itself, so an element failure is never reported
as the combine's `ABORTED_BY_FAIL_FAST` cancellation; for a group, the recorded failed member or combine. A selected failure that is a
`RuntimeException`/`Error` is thrown as-is; a checked one is wrapped in `CompletionException`
(the message names the scope and locates the task); with no recorded failure and a
non-`SUCCESS` termination, `CancellationException` is thrown. A `CancellationException` thrown
by the execution itself, with no committed framework cancellation, is `FAILED` with
`USER_CODE_FAILURE`; thrown as-is it has the same type as a framework
cancellation, and the distinction requires reading `termination()`. The single-task container
`ImmediateResult.valueOrThrow()` is not an aggregate read and stays checked: scope-level join is
unchecked while the single-task Either is checked, matching the division between JDK 25
`StructuredTaskScope.join()` and `Future.get()`. Result functions do not rerun executions.
Typed reads use the original TaskKey; no TypeToken or raw-class check is kept. GroupValues
preserves declaration order, nullable values, and the distinguishability of an empty group.

The batch failure check remembers the first cancellation in a single scan and throws
immediately on the first recorded execution failure; only when the whole scan finds no
execution failure does it throw the cancellation. Success values are collected separately after
the failure gate passes. The single-pass check-while-collecting alternative is rejected: on a
later element's failure or cancellation it would have allocated and discarded the whole value
list, and local measurements showed no stable gain for medium batches. Reducing the failure
check's repeated scans is enough to speed up large-list reads while keeping failure reads free
of speculative value-list allocation; no caching or indexing is added.
Historical source: `proposal:P0007`; the measurement candidates for statistics, value
projection, and queries are in [BACKLOG](../BACKLOG.md) (from `P0027`).

asFuture returns ListenableFuture<@Nullable T>: always done, cancel=false, isCancelled=false.
A cancellation produced by library execution is a failed future: with no recorded failure the
cause is the normalized cancellation exception; when the group aggregate has a recorded failure
the cause is that stored failure (see above). Manual `failed(FailureCause)` and
`cancelled(CancellationReason, Throwable)` keep the given exception; the termination kind does
not convert the exception type. Both gets use
Futures.getDone, reading immediately and preserving the interrupt flag; the timed get validates
a non-null TimeUnit and never waits out a timeout. Listeners use the consumer executor, outside
business resource scopes.

**Three-branch terminal consumption**: `ImmediateResult.fold(onSuccess, onFailure, onCancelled)`
delegates to `TaskTermination.fold` and branches by termination kind, with the throwable as
mere payload: `SUCCESS` goes to onSuccess (the value may be null), `FAILED` to onFailure with the
`FailureCause` (its `Kind` separates `USER_CODE_FAILURE` from `SUBMISSION_REJECTED`), and
`CANCELLED` to onCancelled with the `CancellationReason`. The split between execution failure and
cancellation uses the same criteria as aggregate reads' failure selection. The stored throwable
stays on `failure()` and MUST NOT be promised to be a `CancellationException` for a cancelled
result: manual `cancelled(CancellationReason, Throwable)` keeps the original exception. An
unclassified kind MUST fall to `AssertionError` inside `TaskTermination.fold`, never absorbed by a
default branch: when a new `TaskTermination.Kind` value is added, the test iterating all kinds
goes red first, forcing explicit classification. All three handlers MUST be non-null; fold and
`successful()` only read frozen data — no waiting, no interruption consumption. The rejected
parallel snapshot types, typestate chain, and single-task fetch entry are in
[decision-log.md](decision-log.md).
Historical source: `proposal:P0019`; the implementation facts of the three-branch terminal
dispatch are maintained by the current `ImmediateResult` contract and its tests.

### Input snapshots and the observation barrier

A non-empty batch's input MUST be shallow-copied into an input-ordered immutable list before
any task preparation — including inputs that are already Lists — to avoid quadratic cost from
per-index reads on sequential linked lists. Input elements MUST be non-null; a copy failure
MUST terminate the already-admitted units' tokens and release their parent-propagation links
rather than leave running child units that will never bind. The copy still counts against the
unit's deadline budget; snapshot consistency under unsynchronized concurrent modification of an
ordinary collection is not promised. Null collections and empty collections keep each entry
point's existing rules; successful null results are unchanged; migration is in the 0.4 guide.

User code is `par.map(items, mapper, options).valuesOrThrow()` before and after; what is
removed is the repeated traversal of sequential inputs and the cost of collecting the complete
observation list early when only observation publication is awaited. No public entry is added.

Synchronous freezing MUST wait for element observations to publish or exhaust the existing
cleanup budget. When the internal complete observation list was not requested, this barrier
MUST NOT collect every observation value or build the complete aggregate result list; it uses a
Guava success combination that does not collect values, and observation-construction exceptions
MUST stay visible — a failed input must not be published as a success. The complete list is
built lazily only when the internal observation entry is requested; its future MUST keep a
stable reference and ignore cancellation, and the list stays read-only and keeps the original
per-element observation objects. When the internal `awaitExecutionExit` returns true, an
existing complete-list future MUST also have completed; waiting only on the lightweight barrier
is insufficient to guarantee that complete-list listeners registered afterwards have been
published.

Final snapshots still freeze results by each element's settle pin and read final times from
available observations; they MUST NOT replace settle attribution with a later shared token
state, and MUST NOT backfill missing observations after return. Execution exit, future
terminality, and observation publication stay independent; execution/observation cleanup shares
one budget start. Merely lazy-ifying the same aggregate list while continuing to wait for it at
the synchronous exit cannot remove the main path's collection cost; directly reusing all the
original observations would also lose the attribution correction.

