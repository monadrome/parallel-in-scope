# TaskGroup Design Contract: API and Options

> This document constrains the TaskGroup Group/Batch semantic boundary, option types, and result
> types. In the TaskGroup contracts, MUST, MUST NOT, and SHOULD mean required, forbidden, and recommended
> respectively.

## 1. Goals and non-goals

`TaskGroup` submits a small number of named, potentially differently-typed, mutually
data-independent tasks inside one explicit coordination scope:

```text
account-page group
├─ get-user       -> User
├─ get-orders     -> List<Order>
└─ get-inventory  -> Inventory
```

It provides:

- a one-shot chained declaration opened by `ParRuntime.group(...)`/`groupInheriting(...)` that
  collects named members (each member declaration carries this run's `Callable`), with
  `runAll()` freezing uniformly at the single submission point and executing synchronously to
  completion;
- group-level deadline, cancellation, and a join policy (fail-fast by default, or await-all);
- an independently chosen registered `Par` per member (resolved and bound to the owner at
  declaration);
- a type-safe member value view (`GroupValues` queried by the original `TaskKey<T>`;
  name/position queries are untyped);
- the final convergence result of all frozen members plus group-level telemetry;
- reuse of the existing single-task execution, cancellation, queue-cleanup, and observation
  capabilities.

It does not provide:

- a task-dependency DAG or automatic result passing to the next task;
- retries, fallbacks, quotas, or new executors;
- list batch expansion or a sliding window;
- any promise to propagate arbitrary application `ThreadLocal`/MDC;
- an implicit "current task group" ThreadLocal.

Use a [batch](#batch-declaration) to map a collection. A group member that runs a batch
creates a nested scope. Its elements stay outside the group's member registry.

## 2. The Group/Batch semantic boundary

| Dimension | Batch (`Par.batch`) | Group (`ParRuntime.group`) |
|---|---|---|
| Business meaning | One function mapping homogeneous inputs | Multiple heterogeneous operations sharing a coordination scope |
| Set formation | `map` declares one collection and mapper. `runAll` or `raceK` snapshots the inputs. | Declare members one by one. `runAll` freezes the set and submits it. |
| Member identity | `taskIndex` | Unique `memberName` |
| Return type | All the same `R` | Each member may have a different `T` |
| Executor | One `Par` for all elements. An optional combine selects its own `Par`. | Each member chooses its own `Par` |
| Scheduling | `SlidingWindowSubmitter` sliding window | At submit, all members are prepared and then submitted independently one by one |
| Completion | All fixed futures terminal | All members frozen at submit terminal |
| Relationships | Nested Batches can add executor dependencies | Membership alone adds no dependency |

Group MUST NOT be implemented through a singleton batch and MUST NOT expose
`TaskBatchResult<Object>` externally.

## 3. Public API

Public types live uniformly in `io.github.monadrome.parallelinscope`; the execution kernel shares
the package and stays package-private.

The declaration chain (`GroupStart`/`GroupStep`/`CombinedGroupStep`), the value view
(`GroupValues`), and the submission shape are governed by
[the group declaration contract](group-one-shot-api-refactor-codex.md).

### 3.1 One-shot batch declarations <a id="batch-declaration" data-invariant></a>

`Par.batch(name, timeout)`, `Par.batchInheriting(name)` and `Par.batch(options)` MUST each
open a fresh `BatchStart`. The first two use the validation and defaults of
`BatchOptions.timeout` and `BatchOptions.inheritTimeout`. The third starts with the supplied
non-null `BatchOptions`. Only the initial stage offers `parallelism` and the
[shared scope settings](#scope-options). Each updates the same draft in place by
applying the corresponding options method in declaration order.

| Stage | Operation | Result |
|---|---|---|
| `BatchStart` | `map(elements, function)` declares one homogeneous mapping | `MappedBatch<R>` |
| `MappedBatch<R>` | `runAll()` executes the batch | `TaskBatchResult<R>` |
| `MappedBatch<R>` | [`raceK(k)`](batch-race.md#race-decision) races for k successful positions | `BatchRaceResult<R>` |
| `MappedBatch<R>` | `combine(combinePar, combiner)` declares one [all-success combine](batch-terminal-combine.md) | `CombinedBatch<R, C>` |
| `CombinedBatch<R, C>` | `runAll()` executes both parts in one scope | `BatchCombinedResult<R, C>` |

The public stages MUST expose only these transitions and the initial settings.
`map` accepts a nullable `Collection<T>` and a `Function<? super T, ? extends @Nullable R>`.
The combine takes a `Par` from the same runtime and a `Combiner<List<@Nullable R>, C>`.
Validate required references at declaration. Null options, mapper, combine executor or combiner
cause `NullPointerException`. A foreign `Par` causes `IllegalArgumentException`.

Every stage operation MUST check the creating thread and current stage before checking
arguments. Wrong-thread use and stale or consumed stages throw `IllegalStateException`.
Successful `map` and `combine` invalidate all aliases of their preceding stage. A failed
declaration MUST leave the current stage and its settings intact. `raceK` MUST also
preserve the stage when rejecting `k < 1` or `JoinPolicy.AWAIT_ALL` with
`IllegalArgumentException`. Both errors can be detected without touching the collection.

Declarations retain the collection by reference. They MUST NOT inspect it (even its size),
admit work, start timing or a deadline, resolve a parent or inherited inputs, capture TTL,
register cancellation, prepare tasks or submit work. Changes to the collection before the
terminal call are visible to that call. An abandoned draft can retain these references
but owns no running work.

The first legal `runAll` or `raceK` MUST consume the draft and detach its payloads before
admission or any input access. No stage may keep the options, inputs, mapper or combine
declaration alive through the draft. Even a reentrant call from the collection sees a
consumed stage. Admission failures MUST NOT restore the draft.

- A closed runtime causes `IllegalStateException`. Inheriting a deadline requires
  a scoped task enclosing the terminal call, even for an empty batch. Missing that task
  causes `IllegalArgumentException`.
- Null or empty input means empty success for plain `runAll`. A race or combined
  batch rejects it with `IllegalArgumentException`. A null element causes
  `NullPointerException`. A race rejects `k` larger than the available input count
  with `IllegalArgumentException`. Apply these rules to the
  [actual snapshot](synchronous-scope-exit.md#batch-observation-barrier).

The stages make the operation that starts work explicit and keep the window, race and
combine on the same [execution kernel](task-group-submission.md#lifecycle-ownership).
Keeping eager `Par` shortcuts would give mapping two different start times. A reusable
draft would retain request closures and mutable inputs across runs. Reuse `BatchOptions`
instead. A second mapping or a combine after a race would need new rules for intermediate
results, failures and cancellation. Revisit those shapes only for a concrete use case
that one mapper and a single all-success combine cannot serve. A separate `raceFirst`
would duplicate `raceK(1)`.

### 3.2 Options: one type per scope <a id="scope-options"></a>

Options appear in exactly two kinds of positions: **scopes** (Batch, Group) and **single task
executions** (member, combine). The three roles' field sets are mutually distinct, so each has
its own type; one superset type MUST NOT serve multiple roles.

The reason is not naming aesthetics but the error class this library eliminates: a superset
type lets `parallelism` be written in a member position — a field "parsed but read by nobody";
the user believes a concurrency cap was set, and the runtime silently ignores it. Fields must
be inexpressible at the type level, not warned against in documentation.

The group name and timeout choice come from `ParRuntime.group(name, timeout)`
or `ParRuntime.groupInheriting(name)`. Configure `closeGrace`, `cancelOn`, `joinPolicy`
and application inputs before the first group member or batch mapping.

**Shared declaration settings.** Both start stages extend `ScopeStart<S>`. Its methods MUST
return the same concrete start stage. A helper can bind a request or attach cancellation once
and let the caller continue with the right operations. This interface MUST NOT expose submission,
membership or the batch window. Members, mapped batches and immutable options never implement it.
Making the whole scope generic over a result would let a helper choose an execution shape before
the caller has declared any work. Keeping the common interface on the start stage avoids that.

Both start stages and both immutable option types support `binding` and one
[input source](task-group-lifecycle.md#scope-inputs) chosen with `inheritAll`,
`inheritNone`, `inheritOnly`, `inheritExcept` or `baseContext`. Only `ScopeStart` and
`BatchOptions` offer `revokeBindingsOnClose()`. A member or combine has no separate
public close boundary, so its explicit bindings follow the group policy.

The two drafts use the same immutable `ScopeSettings` for their common settings. A group transfers
the settings to its frozen definition and releases its draft reference, including the caller's
cancellation signal. The settings own no tasks, timers, executors or running tokens.

**Fields equal the consumption set.** The field set an option type exposes must equal the set
its consumers read: member and combine identities come from declaration names, and a single
task is one execution with no fan-out, so `TaskOptions` MUST NOT contain name, parallelism, or
listeners; a group is not a single task execution, so group-level configuration MUST NOT
contain parallelism.

**The call site fixes the option type.** Only `Par.batch` accepts `BatchOptions`.
A group's `par`, `combine` and `combineValues` accept `TaskOptions` for that task.
The API MUST NOT introduce a common public options supertype, role enum or runtime
discriminator. A shared parameter would let callers pass batch options to a group member.

**The explicit timeout choice is promoted to an entry/type invariant.** The group-level
one-of-two is carried by two factory entries: explicit `group(name, timeout)` and nested
inheritance `groupInheriting(name)`; there is no implicit unbounded default. The member-level
`inheritTimeout()` and `timeout(Duration)` are the only two factories: there is no "undeclared"
state (omitting the declaration is a compile error), and the two declarations cannot coexist
(both factories return terminal instances). This is stronger than the former "validate exactly
one of the two at `build()`"; the constraint's semantics are unchanged.

**Immutable options.** Each options method that changes a setting returns a new instance.
Updating a draft leaves any supplied options unchanged. No-arg factories (such as
`TaskOptions.inheritTimeout()`) MAY return a shared immutable instance.

Request cancellation belongs only to Batch/Group scopes: `TaskOptions` MUST NOT grow
`cancelOn`, or the same request would form a second interruption policy and attribution surface
at member level. The stage and thread guards on `BatchStart` and `GroupStart` apply to `cancelOn`
equally; the declaration phase only stores the value — the admission protocol is in the
[cancellation propagation contract](cancellation-propagation.md#explicit-request-cancellation-inputs). Historical source:
`proposal:P0001`.

Semantics are unchanged item by item (the split only changes the types carrying the values, not
any resolution result or execution behavior):

- factories require a non-blank name and a positive explicit timeout;
- the `timeout()` accessor returns an empty `Optional` to mean inheriting the outer deadline;
- a group declared with `groupInheriting` requires an outer scoped task at the submission site,
  otherwise the submission fails as a whole during run preparation (`IllegalArgumentException`,
  no result object; the v0.3 redesign's supplementary ruling — no group, future, or token is
  produced, and no code executes). Apply the [member deadline rules](task-group-cancellation.md#group-deadline)
  to both inherited and explicit timeouts;
- a member's diagnostic name is always its declaration name;
- member options MAY be omitted: the `par(key, par, taskCode)` overload without options is
  equivalent to passing `TaskOptions.inheritTimeout()`. Omitting relaxes no constraint — a
  member is always bounded by the group deadline and cannot gain unbounded execution from this;
  that forced choice was already made and documented at group level, so the member-side second
  declaration normally carries no information. Pass options explicitly for a tighter budget;
- a member is a single task and produces no multiple execution instances; a member's internal
  nested submissions (batches, nested groups) read the nested submission's own options;
- options hold no run state and are safe to reuse; options carrying a request source
  deliberately hold that source and therefore have request lifetime — they are not required to
  clear automatically after execution. Options carry no
  [group completion callbacks](task-group-observability-and-verification.md#group-completion-observation);
- validation timing: `Par` is resolved at declaration — the draft stores the resolved
  owner-bound `Par`, there is no "resolve the executor by registered name at submit time" path,
  and a Par not belonging to the owner `ParRuntime` fails at declaration; site-dependent
  validation (whether an inherit deadline exists) stays at submission.

**The kernel is agnostic to option types.** Unit resolution reads only the kernel carrier
`UnitSpec`, never a public option type; each option type adapts itself into that carrier. Request sources do not enter `UnitSpec`; they are wired into the execution token
separately at admission. The resolution entry and the three-parent decoupling semantics are in
[lifecycle and state machine](task-group-lifecycle.md#decoupled-parents).

#### Queue admission <a id="queue-admission"></a>

The registered executor decides whether to queue, hand off or reject each command,
including terminal combines. Batch, task and group options MUST NOT request
or override queue admission, even with an advisory hint. The batch window
bounds submitted, unfinished elements. A handoff failure follows the
[submission contract](task-group-submission.md#prepared-submission).

Choose buffering or direct handoff when building the pool. This gives up per-unit
buffering on a shared pool. A refusal flag would do nothing on ordinary queues.
On a fixed pool with all workers started, refusing an offer can reject work even
with an idle worker. Observing a free worker cannot reserve it. A queue cannot
predict whether a waiting group will cancel a sibling. Pool owners can use
[standalone queues](../core/AGENTS.md#queue-boundary) for capacity changes.

The library never retries rejected work inline. A fallback could run user
code on an unexpected thread. An explicitly registered direct executor may
run tasks inline. Ordinary tasks may also run inline under `CallerRunsPolicy`.
Both paths require [borrowed-thread isolation](interruption-contract.md#borrowed-thread-isolation).
After shutdown, that handler can silently discard a task.

[Batch](batch-terminal-combine.md#combine-submission) and
[group](task-group-terminal-combine.md#combine-inline-guard) terminal combines
have a stricter rule. If a recognized `ThreadPoolExecutor` runs the command
on the submitting thread during handoff, the combine body MUST NOT run.
A saturated `CallerRunsPolicy` pool is one example. The guard can report a
submission failure only if cancellation has not already settled the future.
An explicitly registered direct executor remains valid.

#### Admission diagnostics <a id="admission-diagnostics"></a>

Diagnostics MUST NOT change admission, task results, cancellation or cleanup.
Publish required information through reports or observations. Use the
[executor dependency report](task-graph.md) to see the executors selected at
admission. An edge can precede rejection or inline execution. A cycle cannot
prove that threads blocked or that their waits overlapped. Inferring starvation
from a few samples costs a monitoring thread and can give false reassurance
if sampling ends early. The application can monitor progress continuously.

Applications can enforce pool purpose with distinct types and use a blocking-call
detector in tests. Workload labels only catch known work wired to the wrong pool.
They miss hidden JDBC, logging and RPC calls. Using a label to reject work turns
misclassification into a failed request. CPU-time screening adds per-task timing
and mistakes pauses or CPU quotas for blocking. Sampling adds uncertainty and
opt-in checks miss unconfigured deployments. Revisit on missed incidents or a
cheap, reliable signal that needs no per-environment calibration.

The workload proposal used `proposal:P0025`, also used independently for
the internal cancellation token.

##### Logging <a id="logging"></a>

Core uses `org.slf4j:slf4j-api` with no bundled provider. Use one
`LoggerFactory.getLogger(Owner.class)` per class and the classic methods shared by
1.7 and 2.x. Avoid fluent calls, markers and MDC. Keep stable categories and levels
so applications can route failures, warnings and debug output independently.

- Send runtime diagnostics, including TTL registration warnings and dependency
  recording errors, through the runtime's announcements executor as assembled
  messages. The admitting thread MUST NOT call a handler for these records.
  Catching exceptions alone cannot isolate a blocking or reentrant handler.
  Delivery can fail, even at thread creation, or arrive out of order. Lose only
  the record. Preserve the submitting thread's [interrupt flag](interruption-contract.md#caller-interruption)
  even if submission consumes it. Restore a consumed interrupt on the
  same thread without clearing a later one.
- Each runtime can own one daemon for these records. Start it during
  construction, with TTL inheritance disabled. A cached pool let nine
  blocked records occupy nine deadline workers. A later timeout also
  saw the first request's inherited values. A separate worker per
  message can invoke application code during thread construction. On
  Java 8, 11 and 17, a failed or discarded unstarted thread can keep
  a daemon thread group alive. Even the first constructor can fail
  while copying inherited values, after the JVM reserves the thread.
  Skip this worker in a daemon thread group. The required deadline
  timer rejects that construction for the same reason. Moving workers
  to an ancestor would escape the application's thread group.
- A terminal caller MUST NOT invoke application inheritance hooks,
  capture request TTL for logging or query the caller's overridable
  `isInterrupted()` during diagnostic handoff. Each can wait on a
  resource held by a cancelled task. Submitting to a prestarted
  `ThreadPoolExecutor` still let the TTL agent invoke a copier.
  Acquiring a contended monitor can restore an interrupt by calling
  the caller's overridable `interrupt()` while holding the lock.
  Complete a private `SettableFuture` with no listeners instead.
  The worker takes no other work. It clears its own interrupt between
  records so a handler cannot leave the next one interrupted.
- Each slot accepts one record or a stop signal. Retirement detaches
  the current slot and attempts to complete it with the stop signal.
  An offer already in progress can win that race. Keep the slot occupied
  throughout delivery. Only the worker publishes the next slot, using
  one compare-and-set so it cannot undo retirement. This costs one
  future per delivered record. Drop overlapping records. A blocked handler MUST NOT delay quiescence
  or consume deadline workers. Retirement preserves an accepted record
  and wakes an idle worker. The channel stays independent of the action
  pool so even a pool that throws after marking itself stopped can report
  the failure.
- This costs one thread per open runtime, even when idle. Build the
  runtime outside requests. Ordinary inherited state from construction
  can reach the worker. A backend owns cleanup of its own thread locals.
  Disable delivery if startup fails. Never retry construction on a
  request. Retire the channel on failed registration and during
  [shutdown](task-group-lifecycle.md#runtime-quiescence).
- Diagnostics for task handoff, cancellation, result and observation
  publication, cleanup and shutdown MUST preserve each exception intact.
  The framework MUST use only the exception's class name as failure
  information and pass only that name and operation details to the logger.
  The application owns the exception, including all reads and writes of its
  suppressed list. Reading that list or printing a stack trace can acquire
  the exception's monitor while its owner waits for the operation to finish.
  Capture messages and stack traces in application code when needed.
- For task futures (including reports and derived tasks), read-only values
  and observation views, and internal join, race, combine and alarm release
  listeners, the library MUST handle each `Exception` escaping synchronous
  dispatch at the executor boundary. Report the operation and class there. Guava's
  default listener diagnostics can render the original throwable before
  returning to the caller. Keep `Error` propagation and the winning
  cancellation's interrupt refusal under the [existing precedence
  rules](interruption-contract.md#cancel-interrupt-delivery). An application
  signal and an asynchronous executor own their own exception handling.
  A listener or executor that consumes its thread's interrupt owns restoration.
  A callback can also relay an exception from a different thread.
- For inline cancellation, recovery, publication and submission diagnostics,
  the library MUST preserve an interrupt present on entry. Keep it on the stack while
  invoking the provider and restore it in a finally block. This also
  preserves a later interrupt. A custom thread controls whether it accepts
  restoration. The asynchronous warning handoff retains its separate rules.
- The runtime sets the uncaught exception handler on its own timer,
  action and fallback threads. A worker that exits abruptly reports
  only the operation and failure class. A pooled deadline action MUST
  report a checked refusal before returning control to the pool.
  Java 8 pool workers can render a checked exception while wrapping it.
  A direct caller of the deadline retains the original failure.
  The JVM default handler can lock
  the error stream while waiting for the exception's monitor. Application
  executors retain their own handlers.
- On failed runtime construction, attempt shutdown of both deadline
  services before reporting either shutdown failure. The builder MUST
  offer their failure types together through the diagnostic channel
  before retirement. Calling a handler inline can hold up rollback
  and prevent the original startup failure from reaching the caller.
- Log late failures, hook failures, handoff errors and other secondary
  cleanup failures on the catching thread. Settle affected elements before logging a
  handoff `Error`. Use `{}` arguments and guard expensive construction by log
  level. Isolate backend exceptions. A blocking provider can still delay
  the logging thread. Request a diagnostic for each secondary failure that
  reaches a cancellation or cleanup handler, including repeated throws of
  the same object. The [sliding window](sliding-window-refill.md) settles
  a rejected suffix as one handoff and reports the first listener failure for
  that suffix after settlement. Delivery is best effort.
- The application selects, configures and aligns the provider. A missing or
  incompatible provider can discard logs. Provider initialization failure can
  prevent class initialization. Core MUST NOT configure a backend or switch to a
  fallback based on lookup order. The JUL bridge used by core tests stays test-only,
  so existing capture tests can assert mapped levels without maintaining a provider.

SLF4J adds a transitive dependency but lets applications route records without a
JUL bridge. Bundling a provider would choose for the whole application. A custom
facade duplicates provider discovery and `System.Logger` requires Java 9.
Reopen for a supported deployment blocked by the dependency, a newer Java baseline
with a standard alternative, or structured events the reports and facade cannot
express. Check provider absence, API versions, class loaders and delivery isolation.

### 3.3 Result types

Use the [public result contract](synchronous-scope-exit.md#public-results) for
`TaskGroupResult<R>` accessors, nullable success, non-success throwables, normalization,
aggregate failure priority and throwing reads. Group results have these additional
constraints.

- Return `TaskGroupResult` normally even on non-success. Store each
  [task outcome](task-termination-and-scope.md#logical-termination) and the
  [primary cause](task-termination-and-scope.md#scope-termination). Never infer the
  cause from `Future.isCancelled()` alone.
- Declare result maps as `ImmutableMap` and preserve declaration order.
- Keep [member snapshots](task-group-observability-and-verification.md#member-snapshots)
  free of engine objects such as `MultiTaskContext`. After taking the snapshot, the
  runtime MUST NOT reinstall that `TaskExecutionContext` as current.
- Internal member futures retain Guava semantics. Success returns the value, failure
  throws `ExecutionException` and cancellation appears as cancelled. Only frozen
  results and exit observations reach public callers.
