# TaskGroup Design Contract: Lifecycle and State Machine

> This document constrains TaskGroup object and context lifecycles, the decoupling of the three
> parents, the state machine and completion reasons, and ParRuntime shutdown and resource
> ownership.

## 4. Object and context lifecycles

### 4.1 Overview

```text
Application lifecycle
ParRuntime ────────────────────────────────────────────────────────────
    │
    └─ group(...)/groupInheriting(...) ── declaration lifecycle (one-shot chained draft on the creating thread)
        GroupStart ── par(...) ── GroupStep ── combine(...)? ── CombinedGroupStep
            ── draft (single use, bound to the creating thread: structure + this run's Callable + options)

Request/explicit coordination lifecycle (one submission)
runAll() ── freeze/validate/uniform admission ── TaskGroup (package-private run object)
    ── running ── all terminal ── finish() (bounded cleanup) ── TaskGroupResult (frozen data)

Per-member object lifecycle
Declaration (name/order/options/taskCode) ── frozen into the run object ─┐
MemberState ─────────────────────────────────────── prepared/submitted/running ── terminal
MultiTaskContext ─────────────────────────────────────────────────
TaskExecutionContext ─ created ─ queued ─ run ─ completed/event ─────

Dynamic thread bindings
TaskExecutionContext.current()                 └─ user callable ─┘

Runtime-level observation (always on)
ExecutorDependencyGraph ──────────────────────────────────────────── ParRuntime lifecycle
```

### 4.2 TaskGroup

The declaration draft (`GroupDraft`) collects the group structure and this run's payload: group
name, timeout/closeGrace, request sources, the declaration order, names, resolved owner-bound
`Par`s, immutable `TaskOptions`, and this run's `Callable`s of members and the optional combine;
at submission the structural part freezes into the package-private `TaskGroupDefinition` (no
execution), and execution transfers into the internal `RunBindings`. A draft is single-use,
bound to its creating thread, and cannot be submitted after its owner closes. The outer context
and deadline attribution are resolved on the submitting thread during the submission's
preparation phase. The public application inputs expose no member runtime state.

`TaskGroup` is itself the group-level run state; no `TaskGroupContext` or `CurrentTaskGroupTl`
MUST be added.

It is produced in the submission's runtime creation phase and is the single owner of the
group's run state; the members registry, convergence counting, and completion publication it
holds are specified normatively in §6. Its internal `CancellationToken` and its internal
completion future are kernel-internal and are not public control entries.

The run builds its plain-member index in declaration order. Positions, names and original
keys address the same future view. The terminal combine stays outside that index. Frozen
results retain detached lists of names and keys because a view backed by the live registry
could keep the member futures reachable after return.

[Scope termination](task-termination-and-scope.md#scope-termination) selects the reason.
[Direct member cancellation](task-group-cancellation.md#direct-member-cancellation)
depends on the join policy.

The Group object stays alive while member completion callbacks or the internal completion
future still reference it; it belongs to no physical thread.

### 4.3 MemberState

Each frozen member needs an internal state record linking the member's identity, its
`TaskExecutionContext`, its package-private futures, and — once the member goes terminal — its
`TaskTermination` and failure. Keep it a private/package-visible inner class of `TaskGroup`, to
keep the execution lifecycle private.

Member data must survive from full registration through the lifetime of the Group result.
For a library task cancelled before execution, keep the result and
[skipped observation](task-termination-and-scope.md#completion-layers) without installing
a current task or fabricating execution times. Frozen results retain only member data.

### 4.4 MultiTaskContext

Each member creates a single-task `MultiTaskContext` resolved for exactly one task: the member
declaration name is the unit name, and the member `Par`'s binding is the executor identity and
label.

The member declaration name (a `String`) is the single source of truth for member identity: it
serves simultaneously as the unique key inside the Group, the group-level result key, and the
diagnostic name carried by `MultiTaskContext.name` for task execution, checkpoints, observation
snapshots, and graph labels. Member options `TaskOptions` carry no name; member identity can
only come from the name assigned at declaration.

A member is a single task with no fan-out: `TaskOptions` has no `parallelism`, and the kernel
resolves with `requestedParallelism = 1`, so there is no field "configured with a concurrency
cap that nobody reads" (see [API and options](task-group-api-and-options.md#scope-options)).

### 4.5 TaskExecutionContext

Each member creates one `TaskExecutionContext(batch, 0, submitTimeNanos)` in the submission's
preparation phase. All members' `submitTimeNanos` use the same submission baseline time, so the
submission loop's order cannot change in-group timing. The object exists from the preparation
phase, but is installed into an ordinary ThreadLocal only for `ScopedCallable.call()`, which
brackets timing, the entry checkpoint, and the user callable and then restores the previous
task. Inline or synchronous fallback therefore
nests as `outer current -> member current -> outer current`.

[Observation publication](task-termination-and-scope.md#completion-layers) reads the
context and token explicitly. Installing the completed task as current would misidentify
nested work in the observer as that task's structured child.

### 4.6 Recording executor dependencies

[Group dependencies](task-graph.md#admission-points) belong to the
owning runtime. Recording uses neither TTL nor a submitting-thread scope. No group TTL
MUST be added.

### 4.7 TTL boundaries

During group preparation, each library-executed member captures its own
`TransmittableThreadLocal` snapshot before executor handoff. An adopted future keeps its
external execution context. A prepared callable holds its snapshot until execution takes it
or the future releases the callable.
[The scoped wrapper](extension-and-wrapping.md#scoped-task-snapshot)
uses TTL to replay the snapshot and restore the worker's bindings. The framework does not
promise to propagate ordinary `ThreadLocal`s or to configure MDC automatically.

### 4.8 Application inputs <a id="scope-inputs"></a>

A `ScopeLocal<T>` is an identity key for a non-null input. Both `create()` and `named(label)`
MUST create fresh keys. A nonblank label identifies a missing read in its exception. It MUST
NOT participate in lookup or cause bound values to be rendered. A snapshot lookup, including
`orElse(key, fallback)`, MUST never consult the active task. `ScopeContext` stores immutable
bindings and shares the objects. A missing read throws `NoSuchElementException`. The fallback
read does not bind. Null keys, values, projection arrays and fallbacks are rejected. Projection
MUST select only existing bindings from the supplied context, ignore duplicates and absent keys,
and drop references to excluded entries. It cannot sever references inside values.

**A snapshot filters values now. A declaration filters inputs at admission.**
On a start stage, `TaskOptions` or `BatchOptions`, apply each operation in declaration
order to the inputs that would otherwise be visible at admission.

| Operation | Effect |
|---|---|
| `where(key, value)` | Bind or replace this key, including one previously removed. |
| `without(key)` | Remove the key exactly as `ScopeContext.without(key)` would. An overridden parent value MUST NOT reappear. Other keys, even ones unknown at declaration, keep their previous inheritance rules. |
| `selectInputs(keys)` | Keep only the listed inputs as with `ScopeContext.select(keys)`. No keys means no inputs. |
| `context(snapshot)` | Replace all previous bindings and inheritance rules with the supplied snapshot. |

Validate keys and copy the selection array at declaration. Neither filtering operation can
bring a key back. Each MUST drop excluded explicit values, leave other declarations intact
and preserve the original options. For a parent with tenant A, trace T and currency USD,
the following declarations give different results.

| Declarations in order | Visible inputs |
|---|---|
| `where(tenant, "B").without(tenant)` | Trace T and currency USD |
| `without(tenant).selectInputs(tenant, trace)` | Trace T |
| `selectInputs(trace).selectInputs(tenant, trace)` | Trace T |
| `without(tenant).where(tenant, "B")` | Tenant B, trace T and currency USD |
| `context(snapshot.select(trace))` | Snapshot trace only, even if the parent later overrides it |

A declaration stores explicit values and a set of exceptions to a default inheritance rule.
Initially every key is inherited, so omissions are exceptions. Once a selection limits
inheritance, only the remaining keys can come from the parent. This finite representation
avoids capturing the parent early or keeping a chain of superseded values. Resolve surviving
parent entries and explicit overrides into one immutable map. The resolver MUST NOT invoke
application code, including equality or hashing on input values. A predicate supplied by a
caller could run before cancellation is bound.

At batch `runAll` or `raceK`, resolve inputs once against the task enclosing admission,
or empty at the root. Apply `BatchOptions` and then any
[draft settings](task-group-api-and-options.md#batch-declaration) from left to right.
`where` overwrites a key. `context` replaces everything
declared or inherited so far. Mappers, race entrants and the optional terminal combine MUST
use that same resolved context, independent of refill and completion threads.

At `runAll`, resolve the group's inputs once from the task enclosing admission. Apply the
same left-to-right rules to each member's and combine's own options independently. A terminal
combine MUST start from the group inputs even when a member with overrides triggers it.
The consumed draft MUST release its group and slot input declarations. Adopted work MUST NOT
be rebound. Its result can feed a combine with the group's bindings.

Only the user callable carries resolved inputs into execution. They MUST remain available
through its own cleanup even after result cancellation. The current task stack restores the
caller on inline return or failure. Outside task code the lookup is empty unless a surrounding
task is still active. Never install a separate current-group thread local or put bindings
on structural parent links. Those links can outlive a projected child and retain omitted data.
Keep inputs with the releasable callable and clear the running reference on exit.

This avoids requiring callers to install and restore mutable thread state. Unlike a TTL copier,
these bindings never clone values. An application must coordinate concurrent mutation and keep
resources alive for actual users. An explicit snapshot contains no deadline, token or runtime
identity. Replacing it MUST NOT change structural parentage, cancellation, deadlines or TTL.
External executors and callback registrations have no automatic scope-local propagation.

## 5. Structural parent, cancellation parent, and deadline ceiling must be decoupled <a id="decoupled-parents"></a>

Resolution derives three things from an enclosing `MultiTaskContext`: the nested structural
parent (also the source of executor dependencies), the cancellation token parent, and the deadline
ceiling. Group members prove these three are not always the same object, so the single
package-private entry `MultiTaskContext.resolve(Resolution)` takes them as independent,
order-free parameters: a `Resolution` carries the package-private carrier `UnitSpec` (name,
requestedParallelism, timeout) plus the task count, and unset
parent-derived values default from the structural parent — the cancellation parent to its
token, the deadline ceiling to its deadline — while explicitly set values always win. A caller
nesting under an enclosing scoped task therefore sets only the parent; a group member overrides
the cancellation parent with the group token and the ceiling with the group deadline. The
resolution also fixes the resolution clock reading and, for a unit without a cancellation
parent, the root clock/scheduler pair (the pairing rules are in the
[deadline clock domain](cancellation-propagation.md#deadline-clock-domain)); the entry the unit is
submitted through supplies diagnostic and graph state only, never a submission target.

`resolve` MUST NOT accept public option types: each public type provides a package-private
adapter method folding its options into `UnitSpec`, so batches and members still go through the
same resolution path, with members passing `requestedParallelism = 1`.

The semantics cannot be merged back into a fake parent. Splitting the option types changes none
of this section's resolution results: `UnitSpec` only changes "where the values come from", not
"how the values are resolved" (a new child token, `min(own request, ceiling)`, overflow
saturation, single resolution with no caching).

### 5.1 A group created on an ordinary request thread

```text
group structural parent = null
group token parent       = null
group deadline           = submit time + group timeout

member structural parent = null
member token parent       = group token
member deadline           = min(member requested deadline, group deadline)
```

### 5.2 A group created inside an executing scoped task

The submission resolves the then-current `TaskExecutionContext.current()` on the submitting
thread as the structural parent task; the draft is bound to its creating thread and
single-used, so attribution is decided by the one and only submission site:

```text
outerBatch = currentTask.multiTaskContext()

group token parent        = outerBatch.cancellationToken (nonempty group)
group deadline            = min(requested group deadline, outerBatch.deadline)

member structural parent  = outerBatch
member token parent        = group token
member deadline            = min(requested member deadline, group deadline)
```

An [empty group](cancellation-propagation.md#deadline-clock-domain) keeps the clock domain
without retaining a parent listener. The structural parent supplies the waiter for [group waits](task-group-observability-and-verification.md#group-waits).
The [token hierarchy](task-group-cancellation.md#token-structure) propagates outer cancellation
through the parent listener wired at construction, without polling. Apply the
[committed reason mapping](task-group-cancellation.md#outcome-attribution-mapping)
even when the outer scope times out or the group already committed its own state.

## 6. State machine and completion conditions <a id="group-convergence" data-invariant></a>

The creating thread alone advances a draft in declaration order. Off-thread calls and
advanced stages are rejected. Submission consumes the draft and creates an independent
`RUNNING` group with a complete, immutable registry. Each member and the optional terminal
combine counts toward `totalTasks`. An empty run with no combine has no callback to fire
the barrier, so submission publishes `SUCCESS` immediately without a physical timer.

Each completion callback follows this order.

1. Win the member's `counted` CAS once. Record its classification and update the member
   success count without locks or external calls. Retain each task's identity for failure
   selection at convergence.
2. Trigger any combine submission or cancellation cascade under the
   [join policy](cancellation-propagation.md#join-policy). Atomic, idempotent updates
   allow reentrant completions without holding a lock during external calls.
3. In `finally`, increment `completedTasks` exactly once, even when classification or an
   external action throws an `Error`. Missing an increment would strand the barrier,
   which checks exact equality. The read-modify-write chain publishes classifications
   and timestamps to the sole thread that reaches `totalTasks`.

That thread alone fixes the [primary termination](task-termination-and-scope.md#scope-termination)
and publishes `CLOSED` once, without further mutual exclusion. Member callbacks can precede
the group bind callback, so the group token may still be `RUNNING`. Even if the deciding
event is already known, the internal completion must wait for every frozen task future
to settle. Publish the aggregate values future before the immutable convergence report.

### 6.1 The three terminal states and the execution-exit wait

`CLOSED` certifies internal convergence. The [completion layers](task-termination-and-scope.md#completion-layers)
can leave tasks unwinding or observations unavailable at that point. Distinguish
[private close](task-group-cancellation.md#close-and-execution-exit), the
[explicit wait](task-termination-and-scope.md#exit-wait) and
[public freezing in `finish()`](synchronous-scope-exit.md#decision-and-boundaries)
when choosing what a caller may rely on.

## 12. ParRuntime shutdown and resource ownership <a id="runtime-quiescence" data-invariant></a>

- A declaration draft is created by the owner `ParRuntime`'s
  `group(...)`/`groupInheriting(...)` and bound to that instance (decision D3): member `Par`s
  are validated to belong to the same owner at declaration time; creation does not check the
  ParRuntime's open/closed state and does not retain it long-term; after the owner closes, the
  draft is still an ordinary object, but new submissions fail;
- [Group admission](task-group-submission.md#group-admission) is all or nothing with
  respect to close;
- after a submit completes admission, even if the ParRuntime closes afterwards, the frozen
  members must still complete cancellation, timeout, observation publication, and result
  convergence;
- every frozen member counts into active runs through `retainUntilComplete()`; a group-aware
  retain helper may be added, but timer/submitter/maintenance services must not be closed
  early;
- a Group creates and closes no business executor;
- the Group deadline uses the ParRuntime-owned scheduler.

`ParRuntime.close()` is idempotent and nonblocking. It stops admission without cancelling
admitted work or closing registered executors. `awaitQuiescence(Duration)` succeeds only
after close, with no admission in progress, no retained incomplete futures, every admitted
[execution slot](task-termination-and-scope.md#execution-claim) released and framework
services shut down. Track exit independently by submission even after synchronous return.
Neither `inFlight()` nor independent snapshot counters prove this conjunction.

Keep the wait bounded. An execution can ignore interruption, and an
[adopted source](task-group-adopted-futures.md#adopted-exit) can remain
pending. An unbounded `awaitQuiescence()` overload or a blocking `close()`
could strand the shutdown caller indefinitely. Only the owner can decide
how long to wait before escalating.

Check for a null timeout (`NullPointerException`) before interruption, then check
quiescence. Interruption before or during the wait throws `InterruptedException` and
clears the flag. A nonpositive timeout checks once. Otherwise return false on timeout,
including when the runtime remains open.
