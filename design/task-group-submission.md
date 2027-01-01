# TaskGroup Design Contract: Submission and Rejection

> This document constrains TaskGroup declaration-phase validation, freezing and unified
> submission, executor rejection, and the reuse boundary of the single-task submission kernel.

## 7. submit, freeze, and the unified submission contract

### 7.1 Declaration-phase validation

The chained declaration's `par(...)`/`combine(...)` should reject the following definition
errors as early as possible, without producing any run state:

- memberName null/blank or duplicate;
- null arguments;
- a `Par` not belonging to the owner `ParRuntime` (foreign Par).

At most one terminal combine is guaranteed by the chain-tail type: the `CombinedGroupStep`
returned by `combine(...)` exposes neither `par` nor a second `combine`; continuing to call a
saved stale step reference (including a duplicate combine) is rejected at runtime by the draft's
stage guard (`IllegalStateException`, see §7.2).

A member `Par` is resolved and saved into the draft at declaration time (owner-bound); there is
no "resolve the executor by registered name at submit time" path; declaration-phase validation
precedes any run state. `par(...)`/`combine(...)` neither check nor consume the deadline,
because the Group's logical execution time starts at the uniform start on the
submission-preparation boundary.

Executor rejection is knowable only at actual submission, so it belongs to the member's run
result after submission, not to declaration validation. A member rejected by the target executor
does not run the user callable. That member terminates `FAILED` with `SUBMISSION_REJECTED`.
The [join policy](cancellation-propagation.md#join-policy) decides whether to cancel siblings.
[Batch rejection](#prepared-submission) also affects the unsubmitted suffix. The library
itself has no inline fallback path — if the executor's own rejection policy executes inline on
the submitting thread (such as `CallerRunsPolicy`), that is the executor's contract and still
passes through the unified kernel's execution-rights race.

This rule also covers any failure thrown by the target executor's `execute()` — including an
`Error` thrown directly in breach of contract and a checked exception smuggled through generic
erasure (the catch scope is in the [extension contract L7](extension-and-wrapping.md)): it is a
member submission result and must terminate the member result with `SubmissionException`; it
must not escape from `runAll()` after the Group has crossed the admission boundary. `runAll()`
still returns `TaskGroupResult` normally, and the caller observes `SUBMISSION_REJECTED` and its
original cause through the member result container. Options provide no switch to turn member
handoff failures into synchronous throws, because even though a Group's member submissions are
currently initiated by the calling thread, the unified convergence contract must stay consistent
with the Batch/shared `TaskSubmissions` kernel.

### 7.2 submit linearization and steps <a id="group-admission"></a>

`GroupDraft.runAll` consumes the declaration and gives the run its adopted
sources before admission. `GroupScope.start` passes the single reservation
to `ParRuntime.submitPreparedGroup`. If admission is refused, the scope
still owns the cancellation attempt for the detached sources.
It must linearize with `ParRuntime.close()` as one integral admission. It must not
cross the close boundary member by member. The whole
start-up — preparation, all binds (arming the deadlines of the group and tighter members), and
the actual submissions to the target executors — takes place inside the same
`ParRuntime.whileOpen()`:

- A historical rule once required "actual executor calls happen outside the admission" to keep
  executor behavior from extending the admission. That rule was rejected by a reproduced race
  (round 7 of the clock-domain review, 2026-10-08): with start outside the admission, close
  could retire this runtime's deadline scheduler between the group bind and a tighter member's
  bind, making the member bind throw RejectedExecutionException out of runAll. With the
  admission covering all binds, this runtime's services are necessarily alive for the whole
  start-up.
- [Runtime drain](task-group-lifecycle.md#runtime-quiescence) lets `close()` return while
  a `CallerRunsPolicy` execution is still inside admission. This avoids a self-deadlock
  while keeping the services available during startup.

"Unified submission" in this document means all members share one logical submission boundary:
the declaration phase has no run state or execution, and at submission the complete set is
frozen at once with the same submission baseline time. It does not mean a physically atomic
broadcast of `execute()` to multiple different executors; those calls necessarily have an
order, but they may begin only after every member is prepared and registered.

Required:

1. validate the draft's ownership (creating thread, stage valid), freeze the ordered member
   declarations and this run's payload;
2. resolve the structural parent task/observation inside `ParRuntime.whileOpen()` (member
   executors are the `Par`s resolved at declaration time), freeze the ordered member
   definitions;
3. read the uniform `startTimeNanos`, resolve the Group deadline, and create the Group
   token/run object;
4. create each declaration's member Batch, TaskExecutionContext, member future, and
   execution-rights race object;
5. register all `MemberState`s with the Group and publish the complete members registry;
6. an empty group publishes `SUCCESS` immediately and returns, creating no timer and
   registering no request source; a non-empty group registers the declared request sources
   after all preparation succeeds, then completes the group and
   [tighter member deadline registrations](task-group-cancellation.md#group-deadline)
   before handoff.
7. submit the same prepared future to each target executor in declaration order (still within
   the same admission);
8. leave admission after the submission loop. [Convergence](task-group-lifecycle.md#group-convergence)
   can occur inline. A fail-fast cascade must also reach and settle prepared futures
   whose executors have not been called.

Declaration-validation exception types have a boundary: draft lifecycle errors (calls off the
creating thread, continuing to use an old step on an advanced stage, duplicate submission)
throw `IllegalStateException`; declaration argument errors (name null/blank/duplicate, `Par`
null or not belonging to the owner, execution/options/key null) throw
`NullPointerException`/`IllegalArgumentException` per JDK convention.

No `executor.execute()` may be called before all members are registered, or a direct executor
or rejection fallback could execute user code before the Group has seen the complete member
set.

Nor may `executor.execute()` be called while holding the Group lock to avoid that race; the
executor may inline arbitrary user code, leaving cleanup/cancellation unable to acquire the
lock for a long time.

Before the submission loop starts, the complete members registry must have been published; the
submission loop attempts one target-executor submission per member not yet terminated by
fail-fast/timeout/cancel, in declaration order. Because a direct executor can execute inline,
some or even all members being terminal during the loop is legitimate behavior.

After successfully crossing full registration, a single executor rejection, executor handoff
`Error`, [adopted listener rejection](task-group-adopted-futures.md#ownership-and-cancellation),
inline user exception, or fail-fast is expressed through member results and
`TaskGroupResult`, and `runAll()` SHOULD still return results normally rather than throw for a
task run result. An exception escaping a callback during submission or service shutdown follows
[exceptional scope cleanup](synchronous-scope-exit.md). Before submission,
declaration-validation failures, a closed ParRuntime, or framework-level
preparation errors that cannot build the complete run object may throw directly from the
submission path; in that case the created futures must be terminated, retain/timer resources
released, registered executions cleared, and no user callable executed. This requirement covers
the start-up phase after preparation and before the first submission: when admission of the
caller's `cancelOn` signal fails (for example its `addListener` throws) or the group/member
bind fails, the start-up path first terminates the group token, then cancels all prepared
futures, so execution-exit slots, retains, and adopted ownership are released through normal
convergence, and the runtime can still reach quiescence. The caller receives
the original startup failure. The [adoption cancellation
rule](task-group-adopted-futures.md#ownership-and-cancellation) still applies. Exceptions from
the source's `cancel` call are logged because they can come from a listener running inline.

A batch owns its token before it copies the inputs. On preparation failure,
both scopes MUST terminate their token, cancel the prepared prefix and
close their own bindings. A partial registry has no complete exit barrier
to wait on. The group draft also abandons any unconnected adopted sources.

A failure to
register the request or bind the deadline MUST terminate that token, sever the
request and parent links, cancel every prepared task and the submission signal,
and release its own deadline registration. Cancellation includes the deferred
combine and any positions outside the window. Other scopes keep their coverage.
A signal can retain a listener before throwing, and a cancelled token can
still have pending work after a callback interrupted the cascade. Attempt
each cleanup separately. [Diagnose cleanup failures by type](task-group-api-and-options.md#logging)
and rethrow the original exception. Mapper execution requires successful
registration. The caller retains ownership of the request source.

### 7.3 Prepared single-task submission <a id="prepared-submission" data-invariant></a>

Batch and Group share `TaskSubmissions.prepare` and `ExecutionPhaseHintFuture` for context,
observation and execution claims. Single tasks and combines use the future's own handoff:

```java
ExecutionPhaseHintFuture<Object> prepared = TaskSubmissions.prepare(taskContext, callable);
// prepared exists (the member future) but has not been handed to the executor

registerAll(preparedTasks); // all futures simultaneously become the complete frozen set

prepared.submitPrepared(executor); // executor.execute outside group lock
```

Pass the prepared future to `execute` on the executor as registered, including
any caller-supplied wrapper. The future already supports listeners. Unwrap a TTL
executor only to inspect capabilities. Submitting to the underlying pool would
bypass the wrapper's execution behavior.

The callable owns entry checks and context restoration. The prepared future
owns cancellation, completion listeners and the execution claim. A callable
alone cannot report settlement. A future alone cannot restore the worker's
context. Keep the prepared execution reachable through the same view before
handoff, even outside the window. Creating all views delays the first handoff
but preserves input order and lets cancellation reach a task already running
inline. A placeholder awaiting delegation misses that task.

A distinct completion-service wrapper can remain queued after its inner future
is cancelled. `CompletableFuture.cancel` cannot request interruption of the
underlying runner. Submitting everything behind a semaphore would bound execution
while still filling the executor queue.

Must guarantee:

- from creation, a member future is the same logical future that is registered, races for
  execution rights, and is phase-observed — no placeholder and no later bind;
- use [member classification](task-group-cancellation.md#outcome-attribution-mapping)
  for direct and propagated cancellation, fail-fast and timeout. A prepared submission
  must honor the [execution claim](task-termination-and-scope.md#execution-claim) even
  when a cancelled task reaches an executor late;
- when a prepared submission is rejected by the executor or its handoff throws an `Error`, the
  future must be completed as a submission failure — no pending future left behind;
- every entry point MUST follow the [bind protocol](cancellation-propagation.md#bind-protocol)
  before its first handoff, including an executor that may run the task inline;
- in a batch, a handoff failure is the verdict for the failing element and every element after
  it; because the bound token cascades as soon as one of them settles, settlement MUST claim
  every affected future (record its attribution and publish its observation) before settling any
  of them, and a recorded submission failure MUST outrank the future's own state when the two
  disagree. A group member's handoff failure is claimed on that member alone, and the group's join
  policy decides its unfinished siblings (fail-fast cancels them);
- the user callable executes at most once;
- retain the [phase query contract](execution-future-simplification.md#the-phase-query-contract),
  including the distinction between `CANCELLED_BEFORE_RUN` and `CANCEL_REQUESTED_RUNNING`
  and the executor owner's responsibility for physical queue cleanup;
- The library MUST hand the prepared future to the executor without installing a queue policy.
- the library itself does no post-rejection inline fallback (the submission-time option
  `runOnCallerThread` was deleted before the 0.3.0 release); if the executor's own rejection
  policy executes inline (`CallerRunsPolicy`, direct executor), the inline path must still
  respect registration and the execution-rights race;
- every frozen future eventually reaches a terminal state.

This kernel serves both Batch and Group, avoiding two sets of
cancellation/phase/TTL/ScopedCallable implementations. Batch keeps `SlidingWindowSubmitter`'s
sliding window on top of it; Group uses no sliding window.

### 7.4 Batch call arguments <a id="batch-call-arguments"></a>

Apply the [declaration guards](task-group-api-and-options.md#batch-declaration) first.
`Par.batch(options)` checks the options at entry. `BatchStart.map` MUST reject a null
function immediately with a `NullPointerException` naming the parameter, even for null
or empty input. It MUST NOT turn that error into a `USER_CODE_FAILURE`. Only a terminal
call checks runtime admission and the inherited deadline. A null collection and a
[null element](synchronous-scope-exit.md#batch-observation-barrier) have different rules.
Historical source: `proposal:P0010`; the remaining executor-diagnostic directions are in
[measurement questions](../verification/benchmarks/README.md#measurement-questions) (from `P0021`).

## 9. The single-task run kernel's reuse boundary

### 9.1 Must reuse

| Existing capability | Use in Group |
|---|---|
| `ParRuntime.whileOpen()` | Linearization of the integral submit against shutdown |
| `ParRuntime.timeoutScheduler()` | Group/member deadlines |
| `ParRuntime.trackAdmission` | Retain internal services through member completion and track execution exit separately |
| `Par`/`ExecutorRuntime` | executor, identity, label |
| `ScopedCallable` | current task, checkpoint, timing, execution-exit publication, restoration |
| `TaskExecutionContext` | Single-member task execution identity and timing |
| `ExecutionPhaseHintFuture` | run/cancel execution-rights race and current-phase query |
| `CancellationToken` | outer→group→member cancellation propagation and interruption |
| `TaskSubmissions.CapturedTask` | Submission-time snapshot and restoration of configured TTL |

### 9.2 Must not reuse

- `SlidingWindowSubmitter` controls batch admission. Groups share the prepared
  views but have no window or refill queue.
- A group cannot use a `TaskBatchResult` to represent heterogeneous, named members.
  `TaskGroupResult` reuses its static exception translation and counting helpers on frozen
  outcomes without constructing a batch or scheduling work.
- Running a singleton batch for each member would add a needless window and result wrapper.
- a fictitious Group `MultiTaskContext`: membership is not a Batch;
- Group ThreadLocal/TTL: a Group is held by explicit objects, not implicit thread state.

### 9.3 Code organization

The group's declaration, run, definition, and result types all live in the root package next
to the shared kernel — one package, with the public surface and the package-private kernel
boundary owned by §3 of [API and options](task-group-api-and-options.md); no conceptual
subpackage is introduced for the group path.

`ParName` was renamed `ParId` and kept: the v0.3 redesign once proposed deleting `ParName` and
having endpoints take bare `String`, and review rejected it — the value type is the only
validation point and lookup key at the executor lookup boundary (`ParId.of` validates non-null,
non-blank at construction); deleting it would only sink the same validation into every endpoint
without merging any functionality. Group names and member names were never lookup keys and stay
`String`.

`ExecutorRuntime` and `TaskSubmissions` are both package-private types in the root package.
After resolving the owner, policy, runtime identity, and executor, `Par` and `TaskGroup` call
the same-package kernel directly; task preparation and the real submission target are resolved
by the same binding, and no second preparation or wrapping mechanism MUST be kept for the group
path.

### 9.4 Lifecycle ownership <a id="lifecycle-ownership"></a>

All five public terminals MUST leave `ParRuntime.whileOpen` after setup and
initial handoff, before waiting for results or spending the cleanup budget.
Keep registration, binds and the initial submission inside admission. The
executor may run inline during that handoff. A later window refill or combine
can still run on the strength of the retained futures and registered exit
slots. Extending the reservation through result freezing counted waiting
races and combined batches as new admissions and let a later shutdown
failure discard a frozen result.

When initial handoff throws, cancel the prepared work and retire unsubmitted
slots inside admission. A concurrent cancellation may still be notifying
workers. [Reach remaining aborts](cancellation-propagation.md#token-commit)
before releasing deadlines and requesting interruption. Transfer the remaining
cleanup to the submitting thread. It MUST drop its admission count before the bounded wait, even
when no run handle was assembled. Waiting inside rollback would report a
new submission for the whole grace period.

The runtime owns recovery until it releases admission successfully. If
release fails, use the prepared [exit](synchronous-scope-exit.md#decision-and-boundaries)
with all its observation barriers, including any combine. After release the
caller owns that exit. A shutdown failure on another thread cannot replace
the caller's result. The [runtime](task-group-lifecycle.md#runtime-quiescence)
continues tracking unfinished work after return.

Keep orchestration out of `TaskSubmissions`, `ScopedCallable` and `ExecutionPhaseHintFuture`.
A change to context replay, execution claims or observation attachment belongs in that
shared path. A change to which tasks may proceed belongs with the scope that owns them.

| Decision | Batch | Group |
|---|---|---|
| What gets prepared? | `Par` validates the copied positions. `PreparedBatch` shares the same resolved inputs across mappers, including those waiting for a window slot. Each mapper captures only its own item. | `TaskGroupPreparation.prepare` builds the full named registry. [Adopted sources](task-group-adopted-futures.md#adopted-exit) supply their own execution and connect through mirrors. |
| What binds before handoff? | `PreparedBatch.submit` links request cancellation and includes the submission signal. A [race](batch-race.md#race-decision) subscribes before `bindRace`. A combine installs its listener after binding. | `TaskGroup.bindTokens` binds the scope and [tighter member deadlines](task-group-cancellation.md#group-deadline) after registering completion observers. |
| Who handles rejection? | The [window](sliding-window-refill.md) claims the affected suffix before settling it. | Each prepared member handles its own rejection. Applying the window rule here would fail independent siblings under `AWAIT_ALL`. |
| What starts bounded cleanup? | `TaskBatch` waits for submission and [settle attribution](batch-settle-attribution.md#settle-attribution), plus the combine or race decision when present. | `TaskGroup` waits for the [convergence report](task-group-lifecycle.md#group-convergence), including the terminal task when declared. |

Only `TaskGroupPreparation` needs a partial registry and the detached
payloads. It records the attached sources for rollback. Once prepared,
`TaskGroup` coordinates submission, completion and convergence across the
full registry. `TaskGroupFreezer` reads settled values and available
observations after cleanup. It has no authority to submit or wait.

Both coordinators give `ScopeExit` their execution tracker for the [shared cleanup budget](synchronous-scope-exit.md#decision-and-boundaries).
The batch waits for aggregate element observations and any terminal observation.
The group waits for each member and terminal observation. Moving the start of that budget
into generic future completion would charge the wait for logical outcomes against cleanup.
