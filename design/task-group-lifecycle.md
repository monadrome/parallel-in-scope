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

The draft has already checked name uniqueness. Preparation appends each ready
member to a list in declaration order. That prefix is enough for rollback
and tracking attached sources. Only the frozen index needs lookup by name.
Positions, names and original keys address the same member.
The terminal combine stays outside that index. The combine input and aggregate
values share detached names and keys. A view backed by the live registry could
retain member futures after return. The frozen result reads positions from its
ordered member result map, so a missing observation cannot shift a position.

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

### 4.8 Application inputs <a id="scope-inputs" data-invariant></a>

**Keys and reads.** `ScopeLocal.named(name)` MUST create a fresh identity key for a
non-null value. Require a nonblank name for diagnostics. Equal names MUST NOT alias,
and lookup errors MUST NOT render application values. Read once with `get()` for a
required value or `find()` for an `Optional<T>`. Separate presence and value checks
could straddle revocation.

| Current task's binding | `get()` | `find()` |
|---|---|---|
| Live | Value | `Optional.of(value)` |
| Missing, including outside a task | `NoSuchElementException` | `Optional.empty()` |
| Revoked | `IllegalStateException` | `IllegalStateException` |

Revoked reads MUST fail even when the caller supplies an optional fallback. Treating
revocation as absence would silently switch a running task to its default or reveal a
shadowed parent value.

**Declarations.** A `ScopeStart`, `BatchOptions` or `TaskOptions` stores one choice
of input source and independent explicit bindings in a `BindingSpec`. Resolving the
specification produces `ResolvedBindings`, which carries the values and their
access restrictions into the task. The last source choice wins.
`binding(key, value)` replaces only that key's explicit value. Resolve the source
first, then overlay every explicit binding, regardless of call order.

| Source choice | Inputs before explicit bindings |
|---|---|
| `inheritAll()` (default) | All immediate parent bindings |
| `inheritNone()` | None |
| `inheritOnly(keys...)` | Listed parent bindings only, none for no keys |
| `inheritExcept(keys...)` | All other parent bindings, all for no keys |
| `baseContext(snapshot)` | Only the supplied snapshot's entries |

Validate and copy key arrays at declaration. Ignore duplicates and absent keys.
Reject null arrays, keys, values and snapshots. Replacing a choice or binding MUST
release superseded references from the new declaration and preserve the original
immutable options. A cumulative filter could silently erase a request's explicit
tenant when a helper changes inheritance. With one choice, callers must combine
key lists themselves. To filter a saved snapshot, use `select` or `without` on the
snapshot before supplying it. The resolver MUST NOT invoke application code,
including equality or hashing on values, before cancellation is bound.

**Admission.** Resolve from the task enclosing admission, empty at the root, even
when the timeout is explicit. Only the immediate parent's resolved bindings are
eligible. Never search farther up the stack for an omitted, shadowed or revoked
key. Inheriting a binding MUST preserve its original owner and revocation state.
Taking a public snapshot during inheritance would lose both.

- At batch `runAll` or `raceK`, the [draft](task-group-api-and-options.md#batch-declaration)
  starts with the supplied `BatchOptions`. Resolve once for all mappers, race entrants
  and the optional combine, independently of refill or completion threads.
- At group `runAll`, resolve the group once. Each library member and combine applies
  its own `TaskOptions` independently to the group bindings. The last finishing
  member cannot supply the combine's inputs. Release group and slot declarations
  from the consumed draft. Adopted producers keep their original environment.

**Ownership.** Each invocation owns the bindings it introduces through `binding` or
`baseContext`, including group member and combine declarations. Even rebinding the
same object creates a new binding. Reusing options MUST NOT share revocation state
across runs. By default a task may read these bindings throughout its user code,
including cleanup after cancellation or synchronous return.

`revokeBindingsOnClose()` on a group or batch opts that invocation into revoking
all and only its own bindings together at [terminal close](synchronous-scope-exit.md#decision-and-boundaries).
An inherited binding remains subject to its original owner's policy, even in a
descendant that outlives the owner. A read overlapping revocation may observe either
side. A later read MUST observe revocation. It MUST NOT uncover a previous binding.
A standalone submission has no close policy of its own. Revocation limits future
lookups. It cannot recall a reference already read or stop an execution. Applications
still coordinate concurrent mutation and resource release.

**Snapshots.** `ScopeContext.capture()` MUST return an immutable, detached, shallow
snapshot of the live bindings at one instant during the call. Omit revoked bindings.
A snapshot racing close MUST NOT mix entries from opposite sides of the same
revocation or combine states that never coexisted. Outside a task it is empty.
A snapshot captured before revocation stays readable afterward. It holds no owners,
deadlines, tokens or runtime identity. The verb `capture` marks the point at which
the bindings become fixed. A name like `current` could suggest that a saved context
tracks later changes to the active task.

`ScopeContext.empty()`, `with`, `without` and `select` build immutable snapshots.
Projection ignores duplicates and missing keys and drops excluded entries without
severing references inside values. Reject null keys, values, key arrays and fallbacks.
`get`, `orElse` and `contains` consult only the snapshot. Missing `get` throws
`NoSuchElementException`. A fallback creates no binding.

Keep resolved bindings with the [releasable callable](extension-and-wrapping.md#scoped-task-snapshot).
Using the current task stack restores the caller after inline execution. A separate
thread local or a link from a structural parent could retain omitted inputs. Input
choices MUST NOT change structural parentage, deadlines, cancellation or TTL.
External executors and callback registrations do not acquire scope inputs automatically.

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

The structural parent supplies the waiter when a group waits for its members.
The group [registers with its cancellation parent](cancellation-propagation.md#parent-listener-release)
and independently with its [effective deadline](cancellation-propagation.md#deadline-clock-domain).
An empty group keeps the clock domain and needs neither registration.
The ceiling for member preparation and the group's reported
deadline MUST use the effective cutoff selected by the token. This includes
empty groups. A timeout requested after signed clock wrap can look earlier
than an already confirmed inherited cutoff. Keeping a second copy of that
request would let the report disagree with the deadline the tasks observe.
A unit snapshot still keeps its structural ceiling separate from the
cancellation token's cutoff as described above. Outer
completion cannot grant a new budget to work still running after its future
settled. Apply the [local attribution rules](task-group-cancellation.md#outcome-attribution-mapping)
even when the outer scope has already timed out.

## 6. State machine and completion conditions <a id="group-convergence" data-invariant></a>

The creating thread alone advances a draft in declaration order. Off-thread calls and
advanced stages are rejected. Submission consumes the draft and creates an independent
`RUNNING` group with a complete, immutable registry. Each member and the optional terminal
combine counts toward `totalTasks`. An empty run with no combine has no callback to fire
the barrier, so submission publishes `SUCCESS` immediately without a physical timer.

Each completion callback follows this order.

1. Win the member's `counted` CAS once. Record its classification and retain the task's
   identity for failure selection at convergence. Before any join action,
   [retire the tighter deadline or report an earlier timeout](task-group-cancellation.md#group-deadline)
   for every outcome.
   The success count update itself takes no locks and makes no external calls.
   A timer cleanup failure cannot prevent the update.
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
If publishing values throws, cancel the values future if still pending.
The group MUST publish the report even when a cancellation listener also
throws. [Report each failure separately](task-group-api-and-options.md#logging).
Each member records its classification before incrementing the success count.
The callback observing all successes publishes those writes to the prepared
combine through executor submission. The convergence barrier separately makes
the same classifications visible to the aggregate publisher. Both readers use
the recorded success values, including nulls, without reading the futures again.

The group creates both completion signals at startup. Synchronous freezing reads
them directly. Each internal accessor builds its own view on first use and shares
it across readers. This keeps the report task and its observation listeners off
the synchronous path. Even after release, the summary takes its outcome and
timestamps from the original report.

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

`ParRuntime` decides when admissions and retained results permit shutdown.
`ParRuntimeDeadlines` owns timer startup, handoff and shutdown of both deadline
services. It borrows the diagnostic channel. Keeping that channel under runtime
control lets admission recovery report a deadline service failure before the
channel closes.

Only one thread can claim service shutdown. That thread defers pending
interruption before each pool shutdown and before entering the quiescence
monitor. Restore on exit after releasing locks. An idle prestarted timer
can contend with the closing thread for the JDK queue lock even before
the first request. Restoring inside lock acquisition can leak the lock
when a custom thread rejects self-interruption. A refusal at exit leaves
the shutdown result intact but can leave the flag clear.

The claim MUST NOT satisfy a
quiescence wait. Request shutdown of the timer, the action pool and the
[diagnostic channel](task-group-api-and-options.md#logging) outside the
monitor. Attempt each even if an earlier one throws. Publish success under
the quiescence monitor only after all shutdown calls return normally. This
confirms acceptance of shutdown. Waiting for worker termination would make a running
deadline action wait for itself. A stalled service must leave bounded
queries free to report false.

Quiescence requires successful shutdown of every service. If a shutdown
call throws, keep shutdown one-shot, preserve the first failure and
[diagnose later failures separately](task-group-api-and-options.md#logging).
A failure on the closing or admitting thread reaches that caller through
the [handoff rules](synchronous-scope-exit.md#decision-and-boundaries).
If the last admission encounters a deadline service failure, it MUST
finish the undelivered run and offer any cleanup warning before retiring
the diagnostic worker. Retiring first discarded every such warning even
on an idle channel. An unavailable or busy worker can still lose a record.
In a completion listener, isolate even an `Error` and request an asynchronous
diagnostic for a deadline service failure before retiring delivery. If
both services fail, the listener MUST offer both failure types together.
The worker attempts a separate log entry for each in shutdown order, even
when the first logging call throws. The worker starts the second record
with a clear interrupt flag. One offer lets both records share the last
available slot. Stop the action pool even if timer shutdown failed. Neither service controls
diagnostic admission. The action pool can mark itself shut down before
throwing, so using it to gate delivery could discard the failure report. Escaping the listener could prevent other listeners from
delivering the admitted results.

Keep the wait bounded. An execution can ignore interruption, and an
[adopted source](task-group-adopted-futures.md#adopted-exit) can remain
pending. An unbounded `awaitQuiescence()` overload or a blocking `close()`
could strand the shutdown caller indefinitely. Only the owner can decide
how long to wait before escalating.

Check for a null timeout (`NullPointerException`) before interruption, then check
quiescence. Interruption before or during the wait throws `InterruptedException` and
clears the flag. A nonpositive timeout checks once. Otherwise return false on timeout,
including when the runtime remains open.
