# TaskGroup Design Contract: Observability and Concurrency Invariants

> The group's declaration shape is in [group-one-shot-api-refactor-codex.md](group-one-shot-api-refactor-codex.md);
> the public execution/result shapes are in the [synchronous exit contract](synchronous-scope-exit.md).
> This document constrains observation snapshots, executor-wait rules, and the group's
> concurrency invariants, and names the test classes that lock them.
>
> This document is part of the TaskGroup design contract series (split by chapter from the
> original "Independent Parallel Task Group Final Design Contract").
> Series navigation: [API and options](task-group-api-and-options.md) · [Lifecycle and state machine](task-group-lifecycle.md) · [Submission and rejection](task-group-submission.md) · [Cancellation and attribution](task-group-cancellation.md) · [Observability and invariants](task-group-observability-and-verification.md); the route index is [design/AGENTS.md](AGENTS.md).

## 10. Task observation and Group telemetry

### 10.1 Member-level observation snapshots

A member has two independent observable values: logical termination, frozen by
`ImmediateResult.termination()` at future terminality; and post-exit observation, published by
`TaskExitObservation` after the execution-exit signal. Logical termination may precede the user
thread's exit; callers must use `executionExitConfirmed()` to determine whether a direct
execution has exited.

A unified `TaskExitObservation` terminal snapshot is published when a member completes (the
confluence of two signals: member future terminality and execution exit), ultimately visible
through `TaskGroupResult.members()`/`terminal()`:

- success results and user exceptions (`result()`/`failure()`);
- submit/start/end timing;
- queue-wait classification (`enqueued()` derived from the wait duration);
- flattened identity fields `taskName()`, `unitId()`, `taskIndex()` (taken from the owning
  `MultiTaskContext`);
- `termination()`: the same frozen logical termination as `resultOf(name).termination()` — one
  conclusion per member, and the sole attribution: the observation snapshot and the frozen result
  share the same value ([task termination contract](task-termination-and-scope.md)).

A snapshot is published only after the member future is terminal **and** the task code has
entered `EXITED`/`SKIPPED`, so the end timing is always final. Members cancelled before
execution or failed at submission have no real start/end (timing is zero), but they appear in
observation snapshots with their real `TaskTermination` — timing is never fabricated. They must
also be visible in `TaskGroupResult`.

The Group correlates memberName with TaskExitObservation/results through the
`TaskExecutionContext` identity saved in MemberState; no new current-group context is needed.
TaskExitObservation exposes only flattened read-only fields and carries no groupId; a group
snapshot's `taskName()` is the registered member name.

### 10.2 Group-level completion observation

The only public entry for group completion observation is `runAll()`'s synchronous return
value: returning means every frozen member (including the terminal combine) is terminal and the
immutable results have been published; there is no registration entry for group completion
callbacks.

Historical attribution: `TaskGroupListener`/`TaskGroupEvent` were deleted with the v0.3 API
redesign. Rationale: future composition is the Guava idiom, the callback executor should be the
caller's choice, and the framework no longer holds and invokes user code; the original
listener's guarantees (exception isolation, not changing results, invoked only once) were taken
over by future semantics, and "no callbacks inside the group lock" and "no current-task
installation during callbacks" died with the framework no longer invoking listeners. The later
group-level completion Future and Guava callback forms were deleted together with the
synchronous exit — synchronous return makes "observe terminality before consuming" a structural
guarantee, so callback semantics are no longer needed.

## 11. Executor-wait rules

The contract of the executor wait graph (nodes, wait recording, detection and reporting of
cyclic strongly connected components, diagnostic publication) is in
[task-graph.md](task-graph.md). This section constrains only the Group side.

Group membership is not a wait relationship:

```text
group
├─ member A
├─ member B
└─ member C
```

MUST NOT produce:

```text
A -> B
B -> C
fake-group-batch -> A/B/C
```

Rules:

- one `runAll`'s waits are installed as **one set**: when created inside a scoped task, the
  structural parent unit's executor waits on the starvation-prone executors of each member and
  the combine; a Group created on a request thread has no waiter and records nothing;
- no waits MUST be recorded between members, or between members and the combine, and no group
  node MUST be fabricated; the groupId/memberName membership is written only into Group
  telemetry;
- when a member callable calls `Par.map()` inside, the existing
  `TaskExecutionContext.current()` makes that Batch the member's real structural child, and the
  member's executor waits on that Batch's executor;
- members on the same physical executor do not produce self-loop/deadlock warnings merely for
  being in the same group;
- a Group whose preparation fails MUST NOT record any waits;
- recording and warning MUST NOT change the Group's submission, cancellation, deadline, or
  results; warnings do not run on the submitting thread.

## 13. Concurrency invariants

Implementation and tests must prove:

1. each memberName is declared at most once in one group declaration;
2. each callable executes at most once per submission;
3. a draft is single-use; the complete member set is frozen at once at submission;
4. once published, a Group's registry is complete and non-extensible, and every member owns a
   member future with a final terminal state;
5. executor rejection cannot leave a pending future; any failure thrown by a submission call
   (including an `Error`) MUST likewise end in a terminal future and MUST NOT leave one
   pending;
6. `completedTasks` is incremented exactly once per task (member or combine): the
   `MemberState.counted` CAS guarantees "at most once", and the `finally` guarantees it is not
   lost because classification or cascade cancellation throws an `Error`;
7. the Group completion reason is fixed only once;
8. group completion is published exactly once: the internal completion completes exactly once,
   and `runAll()` returns exactly one frozen result, which repeated reads neither consume nor
   change;
9. the internal completion future completes only after every frozen member is terminal;
10. when cancellation wins the execution claim, the user callable does not execute;
11. before any inline execution, all members already appear in the registry;
12. all ThreadLocal/TTL is restored on the normal, exceptional, cancelled, rejected, and inline
    paths;
13. internal state updates (classification, success count, first-failure name) hold no locks
    and make no external calls; cascade cancellation and combine submission are triggered after
    these updates, and the convergence barrier's increment and the convergence itself come last
    (and in that callback's `finally`) — reentrancy safety is guaranteed by the idempotence of
    atomic state, not mutual exclusion;
14. the same member's `TaskTermination`, member result, and Group result are consistent;
    execution exit and logical termination are verified separately;
15. framework code holding a callback point in a Guava listener fan-out catches `Throwable`
    itself and establishes its invariants on both the "value written" and "value not written"
    paths: the fan-out catches only `RuntimeException`, so an escaped `Error` skips later
    listeners and the framework's own completion (futures pending forever, a barrier that never
    counts down). Logging on those recovery paths is guarded against a throwing JUL handler,
    because convergence matters more than the diagnostic. A caller listener that blocks on the
    completion future from the convergence thread deadlocks; that risk is the caller's and is
    declared in Javadoc rather than designed around.

## 14. Regression locks

Each invariant group above names its owning test classes; the rules themselves are in this
series and its sibling contracts.

- Declaration, single-use drafts, and declaration-time validation: `GroupDraftContractTest`,
  `GroupDraftLifecycleTest`, `TaskGroupTest`.
- Admission, registration before execution, rejection and inline paths, and admission racing
  `ParRuntime.close()`: `TaskGroupStartupFailureTest`, `InlineSubmissionLivenessTest`,
  `DirectExecutorSafetyTest`, `TaskGroupTest`.
- Cancellation, failure attribution, and convergence counting: `TaskGroupConvergenceTest`,
  `TaskGroupCascadeAndLoudFailureTest`, `TaskGroupFailedTaskResultTest`,
  `TaskGroupListenerFailureTest`.
- Deadlines and timers: `TaskGroupTest`, `VirtualDeadlineTest`.
- Context, TTL, and submission-scope restoration: `ScopedCallableContextRestoreTest`,
  `SubmissionScopeTest`, `TaskExecutionContextTest`.
- Observation snapshots and execution exit: `TaskGroupExecutionExitTest`,
  `TaskExitObservationTest`.
- Executor waits: `ExecutorWaitAdmissionTest`.
