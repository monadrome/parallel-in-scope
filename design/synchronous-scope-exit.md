# Parallel Scopes with Synchronous-Only Exit

> Public execution returns synchronously only; internally it is parallel. The exit strategy uses
> the existing bounded cleanup, keeps closeGrace, and does not adopt unbounded waiting for
> execution exit. This document is the authoritative contract for the public execution/result
> shapes.

## 1. Decision and boundaries <a id="decision-and-boundaries" data-invariant></a>

Public execution returns frozen data. `ImmediateResult<T>` resembles
`Either<Throwable,T>` and offers an already-completed `asFuture()` adapter.
The [completion layers](task-termination-and-scope.md#completion-layers) set the limits
on what callers can infer from that data.

1. Wait for every logical result. Batch waits for the
   [settle pins](batch-settle-attribution.md#settle-attribution) and the submission loop,
   including the terminal pin for `CombinedBatch.runAll` or the
   [race decision](batch-race.md#race-decision) for `raceK`. Group waits for the
   [convergence report](task-group-lifecycle.md#group-convergence). Returning initiates
   no cancellation.
2. Wait for direct execution exit and observation publication, including combines,
   until both complete or one shared cleanup budget expires. Use explicit `closeGrace`
   or the remaining effective deadline
   under the [clock rules](cancellation-propagation.md#deadline-clock-domain). Zero
   means a single check. No barrier resets the budget. Cleanup neither extends
   execution eligibility nor revives cancelled tasks.
3. Freeze results with [one attribution](task-termination-and-scope.md#single-attribution)
   per task. Include only available final observations. Never invent times, backfill
   missing entries or poll after return. `executionExitConfirmed()` reflects whether
   `unexitedExecutions()` is empty at the exit check. It can be true even if a snapshot
   was unavailable. When either cleanup wait runs out of time, the terminal
   MUST request one best-effort warning after binding revocation. Record
   the scope name and both wait outcomes. A final snapshot may show that
   execution exited in the meantime. Rechecking the task or treating an
   empty map as proof of timely cleanup would lose that distinction.
   [Runtime tracking](task-group-lifecycle.md#runtime-quiescence) continues after return.

For a group or batch with [binding revocation](task-group-lifecycle.md#scope-inputs)
enabled, the terminal call MUST revoke its own bindings after bounded cleanup and
before returning or throwing, including when exit remains unconfirmed. Cancellation,
result settlement and internal group convergence MUST NOT revoke them. Revoking
earlier could break cleanup while the caller is still waiting. Waiting for every
execution to exit could leave lookups available indefinitely.

An ordinary executor rejection remains a task outcome under the selected join
policy. If an exception escapes the submission loop before it can deliver a run
handle, cancel outstanding work. Signal each task independently in case a failing
listener interrupted the cancellation cascade. Abandon adopted sources in the
unsubmitted suffix before waiting. Otherwise even a completed source can hold
an exit slot for the entire cleanup budget.

If service shutdown fails after settlement but before the caller receives a run
handle, the admission path owns cleanup. Both exceptional paths preserve the
first failure, suppress distinct cleanup failures and warn on budget exhaustion.
No result is available to communicate unfinished executions in these paths.
For an undelivered run, include the outstanding execution counts alongside
both wait outcomes in the warning. Counts are sampled after cleanup and
can be empty even when the execution wait timed out. Report what each check
observed. A signal can become ready after the shared budget expires and
before the next check. Neither outcome establishes a publication time.
For both normal and exceptional return, use the
[announcements executor](task-group-api-and-options.md#logging) only after
revocation. Handoff MUST NOT copy the submitting thread's inheritable
thread locals. Never wait for a handler or retry via the caller if
delivery fails.

Each terminal creates one caller-confined `AbstractScope` before admission.
Its final `run` method owns the sequence. Only `start` runs under
[admission](task-group-submission.md#lifecycle-ownership). The returned
`ScopeExit` carries the resources acquired during startup and three
strategy-specific operations. The caller waits for a decision, calls
`awaitExitAndObservations` with the supplied observation checks, then freezes
a typed result from the decision. The caller keeps both wait outcomes until revocation
and diagnostic delivery. Passing a timeout flag through every result constructor
would give the freezer a second responsibility and still lose which wait expired.
Revocation precedes diagnostics and statistics. The ordered calls
need no second state machine. Concurrent decisions still use the
[token transition](cancellation-propagation.md#bind-protocol).

A failed startup retires its prepared prefix. If a started run cannot
deliver a decision, `abort` uses the same bounded waits and binding revocation,
skipping result construction. Cleanup failures are suppressed on the
original failure. A task throwing in user code supplies an ordinary
decision and still goes through freezing. Internal cancellation on
`close()` and interruptible exit queries have separate wait semantics.

Sharing the sequence preserves independent result types. Group keys,
batch positions and a race's accepted prefix require different evidence.
A common task representation would push those distinctions into every
consumer. Keeping the coordinators separate leaves each responsible for
choosing its own decision and observations.

Cleanup timing ends before freezing. Assembly counts toward total elapsed time. A final observation can
arrive while the result is being built, so each observation is sampled where it is
used. The unfinished execution count is a separate snapshot.

A nested call can return with an unconfirmed exit even if its parent later succeeds.
Java cannot force an arbitrary callable or resource close to finish. Even
`executor.execute` may block in inline user code. This budget bounds cleanup waits,
without promising resource closure or a wall-clock cap on the whole call.

## 2. Best user code and the failure modes removed

The historical batch API required the caller to manage a run handle.

```java
List<Price> loadPrices(List<String> skus) throws ExecutionException {
    try (TaskBatchResult<Price> batch = par.map(skus, this::fetchPrice, options)) {
        return batch.valuesOrThrow();
    }
}
```

On the development line, the [batch terminal](task-group-api-and-options.md#batch-declaration)
returns the frozen result.

```java
List<Price> loadPrices(List<String> skus) {
    return par.batch(options).map(skus, this::fetchPrice).runAll().valuesOrThrow();
}
```

Group, before:

```java
try (TaskGroup<Tuple2<User, Account>, Profile> group = runtime
        .group("profile", Duration.ofSeconds(3))
        .par("user", dbPar, User.class, () -> loadUser(id))
        .par("account", httpPar, Account.class, () -> loadAccount(id))
        .combine("profile", httpPar, Profile.class,
                values -> buildProfile(values.first(), values.second()))
        .submitAll()) {
    return group.terminalFuture().get().get();
}
```

Group, after:

```java
TaskKey<User> user = TaskKey.named("user");
TaskKey<Account> account = TaskKey.named("account");
TaskKey<Profile> profile = TaskKey.named("profile");
return runtime.group("profile", Duration.ofSeconds(3))
        .par(user, dbPar, () -> loadUser(id))
        .par(account, httpPar, () -> loadAccount(id))
        .combine(profile, httpPar,
                values -> buildProfile(values.valueOf(user), values.valueOf(account)))
        .runAll()
        .terminalValueOrThrow();
```

Removed: forgetting to wait, forgetting to clean up per execution, treating a run handle as a
completed value. Cleanup still does not promise all executions exited, and results expose this
fact explicitly. Single tasks migrate to single-member groups; no separate unary public API is
added and no async variants are provided. Breaking changes to public interfaces and signatures
have no compatibility shims.

Polling an application flag for request cancellation leaves a gap between checkpoints.

```java
par.batch(options).map(ids, id -> {
    if (requestCancelled.get()) throw new CancellationException();
    return fetch(id);
}).runAll();
```

A caller-held `ListenableFuture` can signal the whole scope.

```java
SettableFuture<Void> disconnect = SettableFuture.create();
onClientDisconnect(() -> disconnect.set(null));
par.batch("fetch", timeout).cancelOn(disconnect).map(ids, this::fetch).runAll();
```

The removed failure mode is cancellation being unreachable between checkpoints (especially
inside blocking I/O); nor does an outer future's cancellation prove the inner synchronous call
has exited. The new entry restores no run handle or public token, and does not exaggerate
cooperative interruption into arbitrary I/O having stopped.

## 3. Public results <a id="public-results"></a>

| API | Semantics |
|---|---|
| `MappedBatch.runAll` | Synchronous `TaskBatchResult<R>` |
| `MappedBatch.raceK` | Synchronous `BatchRaceResult<R>` with [winner positions](batch-race.md#race-decision) |
| `CombinedBatch.runAll` | Synchronous `BatchCombinedResult<R, C>` with [element and combine results](batch-terminal-combine.md) |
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
observation barriers, and the existing concurrency tests. At convergence, `TaskGroupReport`
records the decision and the observations available at that point. `TaskGroupFreezer` copies
group identity, timing and termination into `TaskGroupResult` and reads completed observation
signals for final times and values. The returned value retains no interim report. Throwing
accessors, formatting and counts belong to the frozen result. Counts cover all tasks even
when a final observation is missing.

A successful `ImmediateResult` reads its value from the settled `TaskTermination`,
including a successful null. Its adapter and the final observation use that same
reference. Rereading the task while freezing would give one outcome two sources
of truth. Cancellation can still require the settled exception for transport.

**Every non-success public ImmediateResult carries a non-null throwable; a success result may be
null, and a null value is legitimate.** Meanwhile, `termination()` is a three-branch logical
termination with no `RUNNING`; submission failure is expressed through
`FailureCause.Kind.SUBMISSION_REJECTED`, and cancellation through `CancellationReason`. The
factories are typed: `failed(FailureCause)` stores the cause's throwable, and
`cancelled(CancellationReason, Throwable)` requires a non-null reason and a non-null Throwable;
`valueOrThrow()` throws `ExecutionException` with that exact object as its cause.
Both adapter reads share this rule. Wrapping MUST NOT render the throwable. The
cause-only constructor of `ExecutionException` calls user code through `toString()`,
which can throw and replace the original outcome. An explicit message containing the
class name avoids that call and keeps the original cause available.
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
`RuntimeException`/`Error` is thrown as-is. A checked one is wrapped in `CompletionException`
with a message naming the scope and locating the task. When no task failed, a batch read throws
the first element cancellation in input order, if any. A combined read checks the elements
before propagating the combine's own cancellation. A cancelled group throws its cancellation.
A `CancellationException` thrown
by the execution itself, with no committed framework cancellation, is `FAILED` with
`USER_CODE_FAILURE`; thrown as-is it has the same type as a framework
cancellation, and the distinction requires reading `termination()`. The single-task container
`ImmediateResult.valueOrThrow()` is not an aggregate read and stays checked: scope-level join is
unchecked while the single-task Either is checked, matching the division between JDK 25
`StructuredTaskScope.join()` and `Future.get()`. Result functions do not rerun executions.
Typed reads use the original TaskKey; no TypeToken or raw-class check is kept. GroupValues
preserves declaration order, nullable values, and the distinguishability of an empty group.

`TaskBatchResult.orThrow()` and `valuesOrThrow()` MUST use the element outcomes. A successful
batch scope guarantees every element succeeded. The converse can fail when the caller cancels
during the combine. In that case `batchResult().termination()` reports `CANCELLED` with reason
`CANCELLED_BY_CALLER`, `batchResult().orThrow()` succeeds and `batchResult().valuesOrThrow()`
returns the successful values. Treating a cancelled scope as a cancelled element would hide
those values and mask the combine's own cancellation.

When the scope did not succeed, the batch check remembers the first cancellation and throws
immediately on the first recorded execution failure. It throws a recorded cancellation only
after checking every element for failure. Success values are collected separately after
the failure gate passes. The single-pass check-while-collecting alternative is rejected: on a
later element's failure or cancellation it would have allocated and discarded the whole value
list, and local measurements showed no stable gain for medium batches. Reducing the failure
check's repeated scans is enough to speed up large-list reads while keeping failure reads free
of speculative value-list allocation; no caching or indexing is added.
Historical source: `proposal:P0007`; the measurement candidates for statistics, value
projection, and queries are in [measurement questions](../verification/benchmarks/README.md#measurement-questions) (from `P0027`).

`ImmediateResult.throwable()` returns null on success and the stored throwable for both
failure and cancellation. The previous name `failure()` invited callers to count every
non-null throwable as a failure. Keeping an alias would leave that mistake compiling.
Returning null on cancellation would discard the cause callers need for diagnostics.
Use `failureCause()` for failure alone and `cancellationReason()` for cancellation alone.

`asFuture()` returns an already completed `ListenableFuture<@Nullable T>`. Its `cancel`
and `isCancelled` methods always return false.
A cancellation produced by library execution is a failed future: with no recorded failure the
cause is the normalized cancellation exception; when the group aggregate has a recorded failure
the cause is that stored failure (see above). Manual `failed(FailureCause)` and
`cancelled(CancellationReason, Throwable)` keep the given exception; the termination kind does
not convert the exception type. Both `get` overloads read the frozen result immediately
and preserve the interrupt flag. The timed overload validates a non-null `TimeUnit` and
never waits for a timeout. Listeners use the consumer executor, outside
business resource scopes.

The adapter carries the value or throwable. A failure and a cancellation can carry the same
throwable instance, so even its type and identity together cannot recover the termination.
When a consumer needs that distinction, `Futures.immediateFuture(result)` carries the whole
snapshot as a successful value. An arbitrary external future also lacks the scope's original
failure category and cancellation reason. A `CompletableFuture` completed exceptionally
with a `CancellationException` reports cancellation even for a user-code failure.
Use `CompletableFuture.completedFuture(result)` to retain the recorded termination.

**Three-branch terminal consumption**: `ImmediateResult.fold(onSuccess, onFailure, onCancelled)`
delegates to `TaskTermination.fold` and branches by termination kind, with the throwable as
mere payload: `SUCCESS` goes to onSuccess (the value may be null), `FAILED` to onFailure with the
`FailureCause` (its `Kind` separates `USER_CODE_FAILURE` from `SUBMISSION_REJECTED`), and
`CANCELLED` to onCancelled with the `CancellationReason`. The split between execution failure and
cancellation uses the same criteria as aggregate reads' failure selection. The stored throwable
stays on `throwable()` and MUST NOT be promised to be a `CancellationException` for a cancelled
result: manual `cancelled(CancellationReason, Throwable)` keeps the original exception. An
unclassified kind MUST fall to `AssertionError` inside `TaskTermination.fold`, never absorbed by a
default branch: when a new `TaskTermination.Kind` value is added, the test iterating all kinds
goes red first, forcing explicit classification. All three handlers MUST be non-null; fold and
`successful()` only read frozen data. Neither waits nor consumes an interrupt.

A separate snapshot would duplicate `ImmediateResult`. Reading a live future
cannot recover the frozen cause. A staged handler chain can be left unfinished
in statement position, and one handler per outcome would break callers on
every new outcome. A one-element batch or group already serves a single
synchronous read. Reconsider with concrete consuming code these entries and
`fold` cannot serve. Historical source `proposal:P0019`.

### Input snapshots and the observation barrier <a id="batch-observation-barrier"></a>

A non-empty batch's input MUST be shallow-copied into an input-ordered immutable list before
any task preparation — including inputs that are already Lists — to avoid quadratic cost from
per-index reads on sequential linked lists. Input elements MUST be non-null; a copy failure
MUST terminate the already-admitted units' tokens and release their parent-propagation links
rather than leave running child units that will never bind. The copy still counts against the
unit's deadline budget; snapshot consistency under unsynchronized concurrent modification of an
ordinary collection is not promised. Follow the [terminal's input rules](task-group-api-and-options.md#batch-declaration)
for null and empty collections. A mapper may still return a successful null value.

After admission, the snapshot supplies the task count and caps the requested parallelism.
A size change during copying preserves the original deadline and cancellation token. If the
copy is empty, release the admission before registering any cancellation source. `MappedBatch.runAll`
returns an empty success. `CombinedBatch.runAll` and `raceK` reject the input. A race also rejects a
snapshot with fewer than `k` candidates.

Both the cleanup barrier and final sampling use the same read-only
`TaskFuture.completionFuture()` for each task. The barrier checks publication.
Freezing combines the available timing with the scope's settled attribution.

For the [cleanup wait](#decision-and-boundaries), the batch observation barrier MUST
use a Guava success combination that collects no values when the complete observation
list was never requested. Observation-construction failures must remain visible.
Build the complete list lazily only on internal request. Its future MUST retain a
stable identity and ignore cancellation. The list is read-only and preserves the original
observation objects. The [explicit exit wait](task-termination-and-scope.md#exit-wait)
must cover that future because listeners building it may run after the lightweight
barrier. Waiting for the same lazy list at synchronous exit would still incur collection
cost. Reusing its snapshots unchanged would lose the public attribution correction.

## 4. Interruption and bounded cleanup <a id="interruption-and-bounded-cleanup"></a>

`raceK` and `runAll` declare no `InterruptedException`. Apply the
[caller interruption exception to P2](interruption-contract.md#caller-interruption)
throughout [both waits](#decision-and-boundaries) using Guava `Uninterruptibles`.
Direct and CallerRuns executions on the caller's thread remain subject to borrowed-thread
isolation. External interrupts arriving inside an inline execution can still be lost.
Keep [binding before handoff](cancellation-propagation.md#bind-protocol) even on that path.

Task-local resources use in-execution try-with-resources; the library registers no resources
and does not discover captured/returned objects. Closing's primary exception/suppressed follow
Java rules; a late execution/close failure arriving after cancellation settled is recorded with
the original Throwable (including suppressed) in the shared future execution kernel, and a
logger handler failure does not block cleanup. MUST NOT filter by exception type: a
`close()` independently throwing `InterruptedException`/`CancellationException` is also a late
failure, and dropping by type would hide it. The level MUST be judged by source, reading only
the exception object, this future's own delivery marker, and its execution's abort marker, and
MUST NOT read the token (to avoid racing the cascade):
- A library-origin cancellation confirmation without suppressed (thrown after `Checkpoints`
  read a committed token, see the [interruption contract](interruption-contract.md#task-code-rules)) is
  logged `DEBUG`;
- An `InterruptedException` without suppressed, where this future's cancellation interrupt was
  delivered to this run ([interruption contract](interruption-contract.md#cancel-interrupt-delivery)) and the thread's interrupt flag is clear
  at recording time, is logged `DEBUG`. A JDK blocking call clears the flag when it throws for
  interruption; a still-set flag means this exception is not the consumption of that interrupt
  (for example, close throwing another `InterruptedException` after the execution restored the
  flag);
- Any failure without suppressed from an execution whose `Checkpoints.onCancellation` abort ran
  is logged `DEBUG`: closing the resource under a blocked call is expected to make that call throw
  ([interruption contract](interruption-contract.md#checkpoint-waits)). The marker is written
  once at execution exit and read by the runner afterwards. For results it makes such an
  execution's value, or its failure when that is an `Exception`, attributed through the token as
  the cancellation; it never supplies a reason;
- Everything else is `WARN`: with suppressed, unmarked or wrapped cancellation exceptions,
  user-constructed `CancellationException`, and `InterruptedException` not delivered by the
  kernel.

Accepted residual risk: after kernel delivery, with the flag cleared, an independently thrown
`InterruptedException` without suppressed is also logged `DEBUG`; the cancellation is already
committed and the result settled at that point, so the downgrade hides no result. Rejected:
filtering by type (would hide close failures); adding a `TaskTermination` for "the execution
observed the cancellation" (see [interruption contract](interruption-contract.md#task-code-rules)). `proposal:P0034`
Late failures cannot rewrite results. A [request source](cancellation-propagation.md#explicit-request-cancellation-inputs)
adds a cancellation input without changing the cleanup budget, synchronous return or
exit confirmation.
Historical source: `proposal:P0001`.

## 5. First principles

- Less forgetting: unified join/cleanup at the entry; unexited executions are explicitly
  reported.
- Reuse: shared submission/cancellation/TTL/phase/execution tracker; only a terminal Either
  container and frozen data are added.
- Structural inheritance: parent token/min deadline/TTL install-restore preserved.
- No second execution pipeline, implicit current group or open-ended failure policy.
  [Join policy](cancellation-propagation.md#join-policy) selects when a scope decides.
- Failure shapes follow TaskTermination; Batch is homogeneous, Group is heterogeneous, and
  single tasks reuse groups.
- The rejected ThrowingFunction is not reopened; map keeps the standard Function.

Migration paths and user code are in docs/en/migration-v0.3.md and docs/zh/migration-v0.3.md.
Executor dependency diagnostics are read through `ParRuntime.executorDependencyReport()` (see
[task-graph.md](task-graph.md)); it is a runtime diagnostic, not a business run handle.
Queues are outside this mechanism change.

## 6. Claims rejected in review

Confirmed findings from the independent review rounds have been merged into the rules above;
the following claims were rejected after reproduction or argument — answer their reasons before
reopening:

- "`fromTask` may freeze a successful future into a non-success outcome": a terminal future's
  success read decides `SUCCESS`; the result completed before freezing and is not rejudged by a
  later token cancellation.
- "Same-pool starvation can make result waiting unbounded": with a finite deadline, the
  independent timer and bind-before-submit can still cancel queued futures; starvation is an
  execution-layout limit, not a liveness defect of the synchronous exit. Uncooperative
  executions and `execute`'s wall-clock limits are in §1.
- "`SUCCESS` and a recorded failure may coexist": `SUCCESS` requires future success, and a
  submission-failed phase claim precludes entering task code, so a legitimate path is
  unreachable; it only manifests as exception-shape differences under internally contradictory
  inputs.
- "The convergence report makes a later freeze redundant": the report captures the
  group decision. `finish()` freezes `ImmediateResult` after report publication and
  bounded cleanup. Removing this separation would lose the interval for later callbacks.
- "'original cause' may misidentify the original execution exception": the guide means the
  stored Throwable, which reads as the `ExecutionException`'s cause; the original execution
  exception under a cancellation wrapper sits at the next cause level, and both levels' identity
  have regressions.
- "A deadline-read test must first prove with a latch that the execution started": the
  assertion targets the shape of the frozen read; whether the execution started or not, it
  lands on `CANCELLED` with `DEADLINE_EXCEEDED` and the read result is the same.
