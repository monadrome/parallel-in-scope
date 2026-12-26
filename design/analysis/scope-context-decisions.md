# Why a saved scope input can outlive its owner

The maintainer requested this decision record on 2026-12-26 so future work on
[PR #188](https://github.com/monadrome/parallel-in-scope/pull/188) can start
from the latest decisions. This analysis is not a contract. The linked
contracts own the rules. **Maintainer** identifies an explicit choice. **Implementation**
identifies how the author resolved a design problem. **Research** marks an
idea from the TTL3 prototype with no API commitment here.

## Read this first

**Maintainer.** A successful `ScopeContext.capture()` saves the readable inputs
at one instant. A later close can cut off access through the original bindings.
It cannot take back that snapshot. This decision was reaffirmed after review.
The other two settled review questions were whether to keep structural checks
alongside collection checks (yes) and whether to accept breaking API changes
(yes). Mutation investigation continues. Neither migration approval nor a
successful focused check gives the change clearance to merge.

Suppose a group binds `TENANT` to `"shop"`, requests `revokeBindingsOnClose()`
and starts a worker. The worker saves `before = ScopeContext.capture()` and
ignores cancellation long enough to outlive the cleanup budget.

| When the worker reads | `TENANT.get()` | `TENANT.find()` | `before.get(TENANT)` | A fresh capture contains the key |
| --- | --- | --- | --- | --- |
| During cleanup, before revocation | `"shop"` | Present | `"shop"` | Yes |
| After the owner's terminal call has returned | Throws | Throws | `"shop"` | No |

Both throws are `IllegalStateException`. With the default policy the second row
looks like the first while the worker is still inside its task. Outside any
task a required read throws `NoSuchElementException`, an optional read is empty
and a capture is empty. A caller that saves an object or a snapshot is responsible
for its subsequent use. Neither a revoked lookup nor a cancelled future proves
that side effects have stopped.

## From a callback to a scope

**Maintainer.** The motivating case was a `CompletableFuture` continuation that
can run immediately on the registering thread. Choosing a thread pool cannot
identify whose request that callback serves. The scope should pass application
inputs implicitly without adding a context parameter to every task signature.
The model should work on the Java 8 baseline and support inline calls.

**Implementation.** Separate three questions, in this order.

| Question | Answer in this library | Why it matters |
| --- | --- | --- |
| What am I asking for? | A `ScopeLocal<T>` is a typed identity key. | Two libraries may both name a key `"tenant"`. Only the same key instance shares a value. |
| What values do I want to keep? | A `ScopeContext` is an immutable, shallow map of inputs. | A caller can project a smaller map before passing data across a boundary. Mutable payloads still require coordination. |
| Who may look up a live binding, and when? | A task looks up the bindings selected for its invocation. The invocation that introduced each binding controls its lifetime. | A child may keep its own inputs after it loses an inherited one. |

A key has no public `set` or `remove`. A write derives a declaration or a
snapshot. A read uses the current task. This borrows the read discipline of
scoped values while letting the library define the close boundary. Scope inputs
carry no authority to fork, cancel, change a deadline or retrieve a group.
See [application inputs](../task-group-lifecycle.md#scope-inputs).

## What starts work?

**Maintainer.** Use explicit terminals for both groups and batches. Accept the
source and binary migration. Keeping the eager calls would give two visually
similar mappings different start times.

```java
ScopeLocal<String> tenant = ScopeLocal.named("tenant");
MappedBatch<String> reads = par.batch("read", timeout)
        .binding(tenant, "shop")
        .map(ids, id -> tenant.get() + "/" + id);
TaskBatchResult<String> result = reads.runAll();
```

**Implementation.** Follow the declaration from left to right.

1. The start records settings. A start belongs to its creating thread. A
   successful transition invalidates aliases of the old stage. Check the stage
   before arguments so a stale caller cannot interact with user objects.
2. `map` stores a collection reference and a function. It does not inspect the
   collection, capture the parent or TTL, start timing or enqueue anything.
   Edits to the collection before the terminal are visible. Discarding a draft
   starts nothing, although a live draft can retain its inputs.
3. A mapped batch offers `runAll()`, `raceK(k)` or one all-success `combine`
   followed by `runAll()`. A combine requires the same runtime. An invalid
   declaration, a nonpositive quorum or an incompatible `AWAIT_ALL` race leaves
   the stage usable. The first valid terminal attempt consumes it even if
   admission then fails. Reuse options to start another run.
4. Admission selects the enclosing task, even with an explicit timeout. An
   inherited deadline still needs a parent on an empty batch. Plain execution
   accepts empty input. A race and a combine require work. Check the actual copy
   too, since a collection can change after the initial check. Copying counts
   against the local timeout. The copy determines positions, window and quorum.
5. Prepare, bind cancellation and arm the deadline before the first handoff.
   An executor can finish the first task inside `execute`. Keep stable task
   identities through queuing, refill and cancellation. Read inputs from the
   admission decision even when another task triggers the refill or combine.

See [batch stages](../task-group-api-and-options.md#batch-declaration),
[shared kernel](../task-group-submission.md#lifecycle-ownership) and
[the input copy](../synchronous-scope-exit.md#batch-observation-barrier).

## How is a task's environment computed?

**Maintainer.** Use `binding(key, value)` for an explicit value and
`baseContext(saved)` for importing a snapshot. Use `capture()` for the operation
that fixes values in time. The provisional names `where`, `inheritFrom` and
`current` obscure whether data is explicit, inherited live or saved.

**Implementation.** Resolve exactly one source, then overlay explicit bindings.
The last source wins. The last explicit value for each identity key wins,
independently of the position of the source call. This lets a helper narrow
inheritance without deleting a value its caller explicitly supplied.

| Last choice | Starting data | Owner of those entries |
| --- | --- | --- |
| Default or `inheritAll()` | All immediate parent bindings | Original owners |
| `inheritNone()` | Empty | None |
| `inheritOnly(keys)` | Listed parent keys, none for an empty list | Original owners |
| `inheritExcept(keys)` | Other parent keys, all for an empty list | Original owners |
| `baseContext(saved)` | Entries in that snapshot alone | New invocation |

For example, `binding(TENANT, "shop").inheritNone()` still supplies `"shop"`.
To limit a saved snapshot, use `baseContext(saved.select(TRACE))`. Calling
`inheritOnly(TRACE)` after `baseContext(saved)` would instead select from the
live parent. Key arrays are copied at declaration. Missing and repeated keys
have no effect. Reject nulls and blank diagnostic names. Never render input
values in lookup errors or call their equality or hashing code during projection.

A batch resolves once for all positions and its combine. In a group each member
and the combine independently apply their own `TaskOptions` to the resolved
group inputs. A sibling's override cannot leak into the combine. An adopted
producer keeps its existing environment. An arbitrary listener, executor or
completion callback gains no capture guarantee. Ordinary TTL propagation
continues independently. See [execution wrapping](../extension-and-wrapping.md#scoped-task-snapshot)
and [adoption](../task-group-adopted-futures.md#adopted-exit).

## What closes, and who can still read?

**Maintainer.** Default to access throughout user execution, including cleanup.
Make revocation an explicit group or batch choice with
`revokeBindingsOnClose()`. The promise is about future lookups through the
closed owner's bindings. A caller can deliberately save values in advance.
Cancelling the future is too early to cut off cleanup. Waiting for arbitrary
worker code to stop could delay revocation forever.

**Implementation.** Keep the following distinctions when changing the code.

- **Inherit or introduce.** Inheritance carries the original ownership. A new
  binding, even to the identical object, or a snapshot import gives the new
  invocation its own entry. Group-level, member and combine overrides share
  the group's close boundary. Reusable options carry no live revocation flag.
  Standalone submissions have no independent close policy.
- **Shadow or omit.** A child cannot recover a filtered key by climbing to a
  grandparent. A revoked shadow never exposes the value beneath it. Both
  `get()` and `find()` fail after revocation. Returning an empty optional would
  silently switch tenants in code using a fallback. Avoid a separate check
  followed by a second read.
- **Overlap or follow.** A read racing revocation can see either side. A later
  read sees revocation. A capture excludes revoked entries and represents
  one instant across owners. Each retry excludes at least one more key.
  If an owner closes between checks of two of its keys, they can drop out
  on different scans. The number of keys bounds retries. The start of the
  first scan that drops no keys supplies a consistent instant.
- **Save or propagate.** Snapshots carry references without owners, tokens,
  deadlines or runtime identity. Their `get`, `contains` and `orElse` consult
  only the snapshot. `with`, `select` and `without` derive another immutable
  snapshot. Automatic propagation cannot use `capture()` internally because
  that would silently grant fresh access to inherited data.
- **Restore or retain.** Keep live inputs on the releasable task callable. Use
  the existing execution stack to restore an enclosing task on every exit,
  including an inline exception. A new thread local or a reference from a
  structural ancestor could keep excluded values alive. Release shadowed
  source entries, spent declarations and request closures. Payloads may still
  refer to one another. The library promises no collection deadline.

Consider a child that inherits `TENANT` and binds `TRACE` itself. At parent
revocation the child loses `TENANT` and keeps `TRACE`. The parent can still
be inside its terminal call at that point. A capture after revocation already
omits `TENANT`. A child that imports a snapshot containing `TENANT` saved
before revocation gets a new binding for it. Neither route changes structural
parentage, deadline ceilings or cancellation. The early proposal to invalidate the entire descendant
environment would have made the child's own `TRACE` disappear too.

## What if admission or cleanup fails?

**Implementation.** One bounded cleanup interval covers execution exit and
publication of observations. Settlement, cancellation, execution exit and
publication are distinct. Freeze what was observed without starting another
wait. An exhausted wait can coexist with zero remaining executions. Use
`executionExitConfirmed()` for the direct executions covered by a result.
A nested run needs its own exit check before releasing shared resources.

| Situation | Responsibility and reason |
| --- | --- |
| Close wins during admission | Roll back the reservation before rejecting the call. A leaked admission prevents quiescence. |
| Ordinary executor rejection | Use the task outcome and selected join policy. Keep the prepared task visible. |
| An exception escapes startup | Cancel each prepared task independently, retire deadline handles and abandon unconnected adopted sources before waiting. A throwing listener can interrupt a cascade. |
| An adopted source refuses observation | Recheck completion and retry exit observation. A callback registered before a throw may still arrive. Release each exit slot once. |
| The run finishes but service shutdown prevents delivery | Admission owns cleanup. Retain the first failure and suppress each distinct secondary failure once. |
| Cleanup ends or its budget expires | Revoke the opted-in owner's entries before returning, throwing or handing an exceptional cleanup warning to application code. Warn on an exhausted wait, including when the last execution has since exited. Completed cleanup requires no such warning. |

See [prepared submission](../task-group-submission.md#prepared-submission),
[terminal close](../synchronous-scope-exit.md#decision-and-boundaries) and
[completion layers](../task-termination-and-scope.md#completion-layers).

## What carries over from TTL3?

**Research.** The prototype explored capture, replay and restore (CRR) for
existing mutable thread state. A callback can need an environment even on the
same thread. A reusable capture represents input. A backup belongs to one entry
on one thread and restores in reverse order, even if the old and incoming values
look equal. A future represents an outcome. Combining these roles would make a
second invocation reuse another invocation's restoration state.

The prototype made the following choices. Their scope matters when proposing a
future integration.

| Concern | Prototype decision | Lesson for scope inputs |
| --- | --- | --- |
| Empty captures and identity | Include the built-in provider from the first capture. Track slots by identity. Keep local bookkeeping separate from captured values. | An empty environment has meaning. A key's diagnostic name cannot be its identity. |
| Provider and callback lifetime | Freeze participants at their operation boundary. Pair entry with reverse restoration. Back up ordinary thread locals before installing any of them. Scope registrations to their owning component. | Initialization and extension callbacks can run application code. Do not invoke them while selecting scope data. |
| Wrappers and workers | Explicit wrapping fixes the capture point. Claim a single-use wrapper once. Each recurring execution gets a new backup. Isolate worker creation at the actual factory boundary. | Worker creation, registration and execution can all see different environments. |
| Instrumentation | Separate agent startup from verified coverage. Replay inside the future's failure protocol. Identify the actual fork/join action. Check first loading and module access. | A failed outer wrapper can leave a waiting future unfinished. Completion ownership matters. |
| Extension discovery and reporting | Discover by defining loader, publish per extension class and avoid strong loader retention. Report a failing component without formatting its payload. | Diagnostics and caches can outlive the request that triggered them. |

The prototype also **experimented** with an explicit `TtlContext`, selecting
keys before copying, deriving multiple views from one capture and publishing
a directly submitted async result after restoration. External cancellation
or completion can still win. None of these experiments requires a public
mutable local, a general suspension hook or automatic child-to-parent writeback
in this library.

Reader and local-environment abstractions suggested deriving inputs for a
computation. Fiber-local stores and mergeable child state would require a
separate policy for conflicts and failed children. The design here keeps data
flow one-way. A caller that needs a result uses the result API. The JDK scoped
value model informed the read interface. The invocation and its bounded cleanup
supply this library's lifetime boundary.

## What did we agree to ship and review?

**Maintainer.** Migrate the API as one change. Recompile clients, including
clients that only use group settings. The shared `ScopeStart<S>` changes erased
return types. Replace eager `Par.map`, `Par.raceK`, `Par.mapAndCombine` and
their method references. Migrate earlier draft spellings and check chains
where filters used to accumulate. See [migration notes](../../CHANGELOG.md).
Review Error Prone users of `TaskOptions` because a bound object may be mutable.

**Maintainer.** Keep both kinds of evidence where a spent stage could hold
request data. The structural check asks what the draft retains when a run has
returned. The weak-reference check keeps that stage reachable and asks whether
the values can be collected. Either check alone misses part of the question.

**Implementation.** Keep the existing shared execution kernel. Any proposed
cleanup extraction must preserve the original clock origin, the separate wait
outcomes and the nonblocking read of published observations. Any admission
extraction must preserve both input checks and validation order. Review
suggestions remain candidates until the corresponding change is made.

**Maintainer.** The exploration prioritized functional design over unrelated
Kotlin, dependency and CI work. Use the project's agent workflow for small
commits, isolated parallel work and independent reviews. Explain the reasoning
and migration in the documentation. Cover the full PR in refactoring review,
including the earlier batch changes. Keep investigation evidence with the
review. A timed-out mutation worker and a test that observed a defect answer
different questions. See [mutation verification](../../verification/pit.md).
