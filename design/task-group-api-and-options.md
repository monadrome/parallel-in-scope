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

List processing continues to use `Par.map()`. A Group member always represents one `Callable`
execution; if that callable explicitly calls `Par.map()` inside, that map is a nested Batch the
member created, not a member the Group automatically expands.

## 2. The Group/Batch semantic boundary

| Dimension | Batch (`Par.map`) | Group (`TaskGroup`) |
|---|---|---|
| Business meaning | One function mapping homogeneous inputs | Multiple heterogeneous operations sharing a coordination scope |
| Set formation | Fixed at the `map()` call | Fixed item by item through chained declaration; `runAll()` freezes and submits uniformly |
| Member identity | `taskIndex` | Unique `memberName` |
| Return type | All the same `R` | Each member may have a different `T` |
| Executor | One `Par` for the whole Batch | Each member chooses its own `Par` |
| Scheduling | `SlidingWindowSubmitter` sliding window | At submit, all members are prepared and then submitted independently one by one |
| Completion | All fixed futures terminal | All members frozen at submit terminal |
| Relationships | Nested Batches can add executor dependencies | Membership alone adds no dependency |

Group MUST NOT be implemented through `Par.map(singletonList, ...)`, and MUST NOT expose
`TaskBatchResult<Object>` externally.

## 3. Public API

Public types live uniformly in `io.github.monadrome.parallelinscope`; the execution kernel shares
the package and stays package-private.

The declaration chain (`GroupStart`/`GroupStep`/`CombinedGroupStep`), the value view
(`GroupValues`), and the submission shape are governed by
[group-one-shot-api-refactor-codex.md](group-one-shot-api-refactor-codex.md); this section
constrains only option types and result types.

### 3.2 Options: one type per scope <a id="scope-options"></a>

Options appear in exactly two kinds of positions: **scopes** (Batch, Group) and **single task
executions** (member, combine). The three roles' field sets are mutually distinct, so each has
its own type; one superset type MUST NOT serve multiple roles.

The reason is not naming aesthetics but the error class this library eliminates: a superset
type lets `parallelism` be written in a member position — a field "parsed but read by nobody";
the user believes a concurrency cap was set, and the runtime silently ignores it. Fields must
be inexpressible at the type level, not warned against in documentation.

`BatchOptions` is accepted only by `Par.map` / `Par.mapAndCombine` / `Par.raceK`, and `TaskOptions` only by the
`par(...)` and `combine(...)` declarations. The rule that decides each type's fields is "Fields
equal the consumption set" below.

Group-level configuration is no longer an option type: the group name and timeout (or the
inherit choice) are carried by the `ParRuntime.group(name, timeout)`/
`ParRuntime.groupInheriting(name)` entries; close grace and request cancellation are carried by
`GroupStart.closeGrace(Duration)` and `GroupStart.cancelOn(ListenableFuture<?>)` respectively,
and both must be declared before the first member. Application inputs are also set on
`GroupStart`. Both option types accept immutable `where` and `context` declarations.
[Input resolution](task-group-lifecycle.md#scope-inputs) determines what each task sees.

**Fields equal the consumption set.** The field set an option type exposes must equal the set
its consumers read: member and combine identities come from declaration names, and a single
task is one execution with no fan-out, so `TaskOptions` MUST NOT contain name, parallelism, or
listeners; a group is not a single task execution, so group-level configuration MUST NOT
contain parallelism.

**The discriminator is statically decided by the call site.** As far as "one unit's options" is
concerned, this replaces the former single product type with role-divided products: `Par.map`
accepts only `BatchOptions`, and `par`/`combine` accept only `TaskOptions` — the compiler
excludes the other branches' fields while selecting one, and no tag is needed or exists at
runtime. Therefore no public supertype, role enum, or runtime discriminator field MUST be
introduced: the moment a public supertype exists, "passing group options to a member position"
becomes compilable again, and this section's compile-time guarantee is void.

**The explicit timeout choice is promoted to an entry/type invariant.** The group-level
one-of-two is carried by two factory entries: explicit `group(name, timeout)` and nested
inheritance `groupInheriting(name)`; there is no implicit unbounded default. The member-level
`inheritTimeout()` and `timeout(Duration)` are the only two factories: there is no "undeclared"
state (omitting the declaration is a compile error), and the two declarations cannot coexist
(both factories return terminal instances). This is stronger than the former "validate exactly
one of the two at `build()`"; the constraint's semantics are unchanged.

**Immutable withers, no mutable intermediate state.** `parallelism(...)`/`joinPolicy(...)`/
`closeGrace(...)`/`cancelOn(...)` return new instances, leaving the original unchanged; no Builder and no intermediate mutable state. No-arg factories (such as
`TaskOptions.inheritTimeout()`) MAY return a shared immutable instance.

Request cancellation belongs only to Batch/Group scopes: `TaskOptions` MUST NOT grow
`cancelOn`, or the same request would form a second interruption policy and attribution surface
at member level. `GroupStart`'s stage guard and creating-thread constraint apply to `cancelOn`
equally; the declaration phase only stores the value — the admission protocol is in the
[cancellation propagation contract](cancellation-propagation.md#explicit-request-cancellation-inputs). Historical source:
`proposal:P0001`.

Semantics are unchanged item by item (the split only changes the types carrying the values, not
any resolution result or execution behavior):

- name non-empty; timeout positive — negative or zero is rejected at the factory;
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
  nested submissions (`Par.map`, nested groups) read the nested submission's own options;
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
  the record. Strict ordering would require a serial queue.
- Log failure paths such as late failures, hook failures and handoff errors on
  the catching thread. Settle affected elements before logging a handoff
  `Error`. Use `{}` arguments and guard expensive construction by log level.
  Isolate backend exceptions. A blocking provider can still delay the logging thread.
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
