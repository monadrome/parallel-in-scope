# TaskGroup Terminal Combine Design

> This document constrains the TaskGroup terminal combine's join model, preparation phase,
> cancellation, and observation mechanics.

## 1. Goal

A request often reads several independent resources in parallel, then assembles a final value:

```text
load-user ──┐
load-orders ├── assemble-page ──> AccountPage
load-stock ─┘
```

Having the caller wait on member futures itself and then assemble (such as
`Futures.whenAllSucceed(...).call(...)`) leaks waiting, failure handling, executor selection,
and cancellation boundaries. This design expresses the fan-out / join / final-call shape inside
the Group while forbidding it from evolving into an arbitrary DAG.

## 2. Scope

A Group has zero to many mutually independent **members**, and zero or one **terminal
combine**.

- members have no dependencies on each other;
- the combine depends on all members and is submitted for execution only after every member
  succeeds;
- without a combine, the Group keeps its "complete when all members are terminal" semantics,
  with no new API surface;
- with a combine, the Group also waits for the terminal future to go terminal.

## 3. Core model: a member with a join precondition

The combine is not a completion listener and not a new scheduling primitive, but a special task
**whose entire runtime preparation completes in the submission phase, with only the executor
submission deferred until the join condition is met**:

- Completed in the submission preparation phase (synchronous with members, on the submitting
  thread, inside the same `ParRuntime.whileOpen()`): the combine token (a child of the group
  token), `TaskExecutionContext`, TTL snapshot, structural parent, observation, and the
  terminal future's creation and registration;
- At join time (after all members converge successfully) only one thing happens: calling the
  target executor's `execute()` on the already-prepared terminal future outside the Group lock;
- Except for submission timing, the combine reuses all member mechanisms: cancellation
  cascading, deadline computation and escalation, rejection handling, `TokenOutcomes`
  attribution, observation snapshots (`TaskExitObservation`), and `retainUntilComplete()`.

Direct corollaries:

- the combine's user execution runs only after join, **executed** by the target executor; the
  preparation phase never touches user execution. The exceptions of pool rejection inlining and
  explicit direct executors are in the thread-role description below;
- the TTL snapshot timing is the same as members' (the submission preparation phase); it does
  not capture the join callback thread's context;
- the combine has completed ParRuntime admission and retain at submission time; the join-time
  submission does no `whileOpen()` check, so "`ParRuntime.close()` after submission racing the
  join" produces no new problem — once the group is fully admitted, the combine is submitted
  and goes terminal as usual;
- the [inline guard](#combine-inline-guard) rejects a recognized thread pool
  running a combine on the submitting thread during handoff. A direct executor
  may run it inline. The guard allows ordinary dispatch regardless of policy name.
- the combine's structural parent is the same as members' (the outer scoped task at the
  submission site, or null); the last-completing member MUST NOT be treated as the structural
  parent.

Because the [convergence barrier](task-group-lifecycle.md#group-convergence) counts the
combine, a skipped combine must still settle as cancelled with token attribution. Leaving
it pending would strand the group.

## 4. API

The typed keys and the `GroupValues` input choice are in
[group declaration contract](group-one-shot-api-refactor-codex.md#typed-declaration-keys).
`combineValues` merely writes the by-key read intent into the method name; it shares the same
prepared terminal with `combine`, and the preparation, join, cancellation, TTL, and rejection
rules below are exactly the same.

The combine is declared at the chain tail: `GroupStep.combine(key, par, [options,] taskCode)`
returns `CombinedGroupStep`, which exposes only `runAll()` — no further `par` or a second
combine can be declared (excluded at compile time; duplicate calls on a stale step reference
are rejected at runtime by the draft's stage guard). A combine execution is a
`Combiner<GroupValues, R>`, reading ordinary members' values through the declaration-time
`TaskKey`s:

```java
TaskKey<User> user = TaskKey.named("user");
TaskKey<List<Order>> orders = TaskKey.named("orders");
TaskKey<Inventory> inventory = TaskKey.named("inventory");
TaskKey<AccountPage> pageKey = TaskKey.named("assemble-page");
TaskGroupResult<AccountPage> result =
        runtime.group("account-page", Duration.ofSeconds(3))
                .par(user, databasePar, () -> users.load(request.userId()))
                .par(orders, httpPar, () -> orderClient.load())
                .par(inventory, inventoryPar, () -> inventoryClient.load())
                .combine(pageKey, cpuPar, values -> new AccountPage(
                                values.valueOf(user), values.valueOf(orders), values.valueOf(inventory)))
                .runAll();
AccountPage page = result.terminalValueOrThrow();
```

`Combiner` must declare `throws Exception`: member tasks are `Callable`s (checked exceptions
converge as-is into `FAILED` with `USER_CODE_FAILURE`), and the combine sits alongside members on the same
declaration chain, so checked-exception handling must be symmetric; no JDK functional interface
is "single-argument and throws checked" — that is the sole reason for adding this interface.
`BatchStart.map` takes a JDK `Function` that throws no checked
exception — this is the existing fork (batch elements follow `Stream.map`, group members follow
`ExecutorService.submit(Callable)`), and the combine follows the member side.

Key points:

- the combine's value view provides only succeeded values — it exposes no futures and performs
  no waiting; member value types are guaranteed at compile time by the `TaskKey<T>` shared
  between declaration and read (see group-one-shot's `GroupValues` contract), and a successful
  member's return value may be null;
- at most one combine, declared only after all `par`s: the chain-tail `CombinedGroupStep`
  exposes only `runAll()`, so a second combine and a `par` after a combine are both
  inexpressible at compile time;
- declaration-phase validation is symmetric with members: null arguments, a null/blank name, or
  a name duplicating any member's are rejected immediately; the executor is taken directly as
  the resolved `Par` at declaration (owner-bound); options may be omitted, equivalent to
  `TaskOptions.inheritTimeout()`;
- the terminal result is expressed through `TaskGroupResult<R>`: the value via
  `terminalResult()`/`terminalValueOrThrow()`, the observation snapshot via `terminal()`
  (@Nullable, null when there is no combine); `members()` keeps containing only ordinary
  members;
- `combineOptions` uses the same `TaskOptions` as members to set a timeout.
  The [inline guard](#combine-inline-guard) explains how submission failure
  competes with cancellation.
  Identity is the combine's declaration name. `TaskOptions` contains no name/listeners, so a
  combine cannot override the Group's name or cancellation policy through options (see
  [API and options](task-group-api-and-options.md#scope-options));
- a Group without a combine creates no fictitious terminal task and has no `Void` special path.

## 5. Member value-view contract

- the combine execution receives a `GroupValues` holding members in declaration order;
  successful member values may be null, and an empty group never declares a terminal combine;
- reads do not block: when the combine runs, every member has succeeded;
- type safety is carried by the `TaskKey<T>` shared between declaration and read, with no
  runtime type check of results; after-the-fact queries by name/position return untyped
  results, and original-key queries return typed results;
- the combine function may depend only on member values and the environment reachable before
  declaration. The combine is scheduled by the framework when the last member succeeds, and
  there is no synchronization edge between it and other calling-thread code between
  declaration and submission.

The combine is not a user-written future orchestrator but a single business computation the
framework runs after confirming the join condition.

## 6. Lifecycle and submission timing

`runAll()`'s submission has three steps:

1. Inside one `ParRuntime.whileOpen()`: freeze the member registry and the combine
   declaration, create the group token, all member futures, the terminal future, and the
   combine's entire runtime plumbing (token/context/TTL snapshot/structural parent), register
   everything, publish the registry and bind the group and any tighter member deadlines.
2. Submit the members, handling failures, rejections, timeouts, and cancellations per the
   structured rules;
3. After all members succeed, check the combine's cancellation path before calling
   the executor. A cancellation already committed on that path MUST prevent handoff.
   The winning broadcaster settles the prepared future after notifying aborts. A
   future can still be pending during this interval. Submitting it could let an
   executor rejection replace the timeout or block the final member's callback.
   Cancellation racing a handoff already admitted still competes with execution
   and settlement. The group waits for the terminal result in either case.

A group with zero ordinary members may not declare a combine (use a single-member group for a
single task); an empty group without a combine succeeds immediately and creates no timer — the
rules are unchanged.

### Execution threads and thread roles

The join callback submits the prepared combine through the declared `Par`.
The combine task builds its value view from the [recorded member successes](task-group-lifecycle.md#group-convergence)
before invoking the combiner. With normal pool dispatch a worker executes the
body. The callback and the body can share a thread with a direct executor.
The [inline guard](#combine-inline-guard) covers a recognized thread pool
executing on the submitting thread during handoff. A custom executor may
redirect work. No universal thread identity or bound on `execute()` follows
from the API.

Let the executor schedule the combine. Calling the body directly in the
last member's callback could put heavy work on an arbitrary I/O thread and
cause reentrancy or deadlock. The original caller need not be running the
join callback. A hidden shared pool would defeat the application's choice
of isolation. Apply the same `TaskExecutionContext`, TTL replay and
observation rules as for an ordinary member.

## 7. Results and terminations

The internal terminal future keeps ordinary Guava semantics, consistent with member futures:
success returns `R`, failure throws `ExecutionException`, cancellation appears as cancelled;
the public side reads through `terminalResult()`/`terminalValueOrThrow()`. `runAll()` returns
`TaskGroupResult` normally, and a Group's scope termination is result data, not exception-encoded.

| Situation | combine | terminal result | Group scope termination |
|---|---|---|---|
| All succeed | Executes and succeeds | Success returning `R` | `SUCCESS` |
| Member non-success | Does not execute | `CANCELLED` under the [join policy](cancellation-propagation.md#join-policy) or a prior cancellation | [Primary task or token](task-termination-and-scope.md#scope-termination) |
| combine user failure | Executes | `FAILED` (`USER_CODE_FAILURE`, original exception) | `FAILED` (`USER_CODE_FAILURE`) |
| Executor rejection settles the future first | Submitted but rejected | `FAILED` (`SUBMISSION_REJECTED`) | `FAILED` (`SUBMISSION_REJECTED`) |
| Inline guard settles the future first | Combine body skipped | `FAILED` (`SUBMISSION_REJECTED`) | `FAILED` (`SUBMISSION_REJECTED`) |
| combine's shorter timeout wins | Reports timeout to the group | `CANCELLED` (`DEADLINE_EXCEEDED`) | `CANCELLED` (`DEADLINE_EXCEEDED`) |
| group deadline expires first | Does not execute or is interrupted | `CANCELLED` (`DEADLINE_EXCEEDED`) | `CANCELLED` (`DEADLINE_EXCEEDED`) |
| ancestor cancellation | Does not execute or is interrupted | `CANCELLED` (`CANCELLED_BY_PARENT_SCOPE`, or `DEADLINE_EXCEEDED` when the ancestor timed out) | `CANCELLED` with the same reason |
| caller cancellation (`cancelOn`) | Does not execute or is interrupted | `CANCELLED` (`CANCELLED_BY_PARENT_SCOPE`) | `CANCELLED` (`CANCELLED_BY_CALLER`) |

The cancellation rows assume cancellation settles the combine. A value or
failure that wins first follows [member attribution](task-group-cancellation.md#outcome-attribution-mapping).
A registered combine always has a terminal result. Its
[observation](synchronous-scope-exit.md#public-results) may still be absent at freeze.
`members()` keeps containing only members. When the combine fails or is rejected,
`failedTaskName()` takes the combine's registered name; the field is named task rather than
member to avoid disguising a combine failure as a member failure.

## 8. Cancellation, deadlines, and attribution

- The combine token [registers as a child](cancellation-propagation.md#parent-listener-release)
  of the group alongside the other members. Group cancellation prevents an
  unstarted combine from running and requests interruption of a running combine.
- the [join policy](cancellation-propagation.md#join-policy) determines which member
  completion cancels a skipped combine, including the last member under `AWAIT_ALL`;
- apply the [member deadline rules](task-group-cancellation.md#group-deadline) to the
  combine for inheritance, tighter timeouts, skipping bind and escalation;
- the group deadline counts from the submission-preparation boundary and covers both the
  fan-out wait and the combine run — the combine does not regain a whole fresh group timeout;
- apply [member attribution](task-group-cancellation.md#outcome-attribution-mapping)
  to the combine. Once admitted to execute, it has no unfinished siblings to roll back.
  Its own failure names it as the failed task, direct cancellation can name it as
  `CANCELLED_BY_MEMBER`, and its timeout can yield `DEADLINE_EXCEEDED`. Under
  [scope selection](task-termination-and-scope.md#scope-termination), a synchronous
  `groupToken.failFastCancel()` on combine failure had no observable effect and was removed
  on 2026-11-28;
- the combine reuses the Group's token system, `ParRuntime.timeoutScheduler()`, and the
  `TaskSubmissions` two-phase kernel, creating no new executor or timer service.

## 9. Observation and executor dependencies

- use [member snapshot timing](task-group-observability-and-verification.md#member-snapshots)
  for a skipped combine as well as an executed one;
- membership still produces no member-to-member relationships. The combine is a real all-to-one
  data dependency:

```text
member A ──┐
member B ──┼──> combine
member C ──┘
```

- The graph MUST NOT turn member results flowing to the combine into executor edges.
  [One admission](task-graph.md#admission-points) records the caller's dependencies on the
  selected member and combine executors together. It MUST NOT invent single-parent
  edges or a group batch node.

## 10. Why a single join

A terminal combine runs after all inputs succeed. This fixed dependency
lets the combine share the group's cancellation, deadline and observation
rules. A general [dependency graph](../docs/en/design/idea-graveyard.md#composition)
would also require policies for intermediate failures, recovery and the
lifetime of each dependent stage.

## 11. Non-goals

This design provides no multiple combines, partial dependencies, post-combine derived tasks,
`dependsOn(...)`, topological sorting, arbitrary DAGs, or turning member failures into fallback
values. Those require fully handling ready-set scheduling, cycles, partial success, dependency
failure, cancellation propagation, and graph observation; they cannot masquerade as a Group
convenience method.

## 12. Advantages and drawbacks

Advantages: it directly expresses assembly after parallel fetching; the caller no longer writes
multi-future waiting and executor switching; the terminal computation is cancellable,
observable, and deadline-bound; declaration-time type matching preserves type safety, and the
group result generic refines as the declaration chain grows; the combine reuses member
mechanisms, concentrating the new surface at the single point of "submission timing"; the
single full join controls API expansion.

Drawbacks:

1. **More concepts.** Users must distinguish members, completion observation, and the combine;
   when only observing or consuming results separately, the combine has no value.
2. **Java 8 generics are not natural.** Heterogeneous members cannot be auto-inferred into a
   multi-argument lambda; `GroupValues.valueOf(TaskKey)` binds types to declaration keys, while
   dynamic name/position reads stay `Object`.
3. **A larger failure surface.** Assembly becomes a task that can fail, be rejected, cancelled,
   or time out; results, metrics, tests, and documentation all expand.
4. **One extra submission.** An executor can move the work off the last member's
   thread. Even simple field assembly then pays for queuing and scheduling.
5. **A tighter end-to-end budget.** After members consume most of the deadline, the combine may
   time out before starting; this is the correct end-to-end semantics but must be clearly
   communicated to users.
6. **It invites DAG requests.** Users may next ask for partial dependencies or multiple stages.
   The single full terminal-combine limit must be firmly held.

## 13. Adoption threshold and the inline guard <a id="combine-inline-guard"></a>

The combine is only for non-trivial business computation that needs framework scheduling and
observation. A combine body should be in-memory computation (assembly, trimming, aggregation,
validation, serialization); if you find yourself making a second remote call inside a combine
and caring about its failure semantics, what you need is the next Group or a separately
designed DAG — not a more complex combine. For metrics only, use `TaskGroupResult`'s
observation snapshots; when the caller needs to consume results item by item, read them itself
through `results`/`resultOf`/`resultAt`; for partial results, fallbacks, or multi-dependency
nodes, design a workflow/DAG API separately.

Once admitted, submit the prepared combine to its declared executor.
The library makes no inline fallback. For a recognized `ThreadPoolExecutor`,
the guard checks whether `run()` entered on the thread still inside the
corresponding `execute()` call. If so, the combine body MUST NOT run.
A saturated pool using `CallerRunsPolicy` can take this path without throwing.
An override of `execute()` can do the same without invoking a rejection handler.
When diagnosing this failure, check the handoff itself. The exception message
can mention saturation even when an override ran the command directly.

The guard attempts to settle the combine future. If the rejection wins,
the terminal result is `FAILED` with `SUBMISSION_REJECTED`. If cancellation
settles the future first, the result stays `CANCELLED` with its
[attributed reason](task-group-cancellation.md#outcome-attribution-mapping).
Claiming the execution phase does not reserve the outcome. For example, a
deadline can still cancel the future before the guard records the failure.

Checking the policy name would reject normal dispatch on an unsaturated pool.
Another worker can start the task before `execute()` returns. The submitting
worker can also take it from the queue after `execute()` returns. Both are
valid. Mark the submitting thread only for the duration of the handoff.

An explicitly registered direct executor runs inline by design. Custom
executors or handlers can reroute work. Choosing an executor cannot
guarantee the identity of the physical thread.
