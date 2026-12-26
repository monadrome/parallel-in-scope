# One-Shot TaskGroup Declaration and Typed Result Contract

> This document is the live contract of group declaration: the one-shot chained draft
> `group(name, timeout).par(key, par, taskCode)…runAll()`, its three stages and submission
> boundary, compile-time type safety through reference-identity `TaskKey<T>`, value views without
> runtime type tokens, uniform admission, and error timing.

## 1. Decision summary

A Group is a heterogeneous coordination scope. Each run is declared and executed through
`runtime.group(name, timeout).par(key, par, taskCode)…runAll()`.
`TaskKey<T>` is a reusable typed slot address; `TaskId` is the per-run execution identity, and
the two are not interchangeable. Type safety is guaranteed by the generic parameter shared
between declaration and read; results neither store nor check runtime type tokens.
This decision reuses the existing execution pipeline per [first principles](first-principles.md)
and eliminates the drift caused by specifying the same type twice.

## 2. Before, after, and migration

The best named read on 0.3:

```java
runtime.group("user", timeout).par("user", par, User.class, this::loadUser)
        .runAll().resultOf("user", User.class);
```

0.4:

```java
TaskKey<User> user = TaskKey.named("user");
runtime.group("user", timeout).par(user, par, this::loadUser).runAll().resultOf(user);
TaskKey<List<Order>> orders = TaskKey.named("orders");
```

A mismatch of the declared body type, a generic container's element type, or the read's
assignment MUST fail compilation in ordinary generic calls.
When migrating, keep one key per member and terminal; remove the Class/TypeToken parameters
from declarations and queries, and turn typed named queries into reads of the original key.
Dynamic positional/name queries keep their untyped return values; `typeAt/typeOf` and the
Class/TypeToken-carrying overloads are removed. `TaskKey.of(name, type)` becomes
`TaskKey.named(name)`, with the type written in the variable declaration or as an explicit
factory type argument.

## 3. Stages and the submission boundary

- `GroupStart` supports closeGrace, cancelOn, joinPolicy, where, without, context, selectInputs, the first par or adopt,
  and an empty-group runAll. The [application inputs](task-group-lifecycle.md#scope-inputs)
  follow the same stage and thread checks as closeGrace.
- `GroupStep` supports further par, adopt, combine, combineValues, and runAll.
- `CombinedGroupStep<R>` supports only runAll.

At most one terminal is a structural property of the declaration: the run object holds the
terminal in its own parameter, apart from member slots, rather than enforcing the limit over a
tagged flat slot list. The rejected flat-list shape sorted slots in its constructor and silently
let a second combine replace the first without an error.

Member values are no longer encoded as a V that grows recursively with member count; adopted
members occupy the same positions, names, and keys as par members — their ownership,
cancellation, and value-closing rules are in the [adoption contract](task-group-adopted-futures.md).
Both combine and combineValues receive a `GroupValues` containing only successful ordinary
members. The two execute through the same prepared terminal and MUST share the success gating,
deadline, TTL, cancellation, rejection, and bounded-cleanup mechanisms. The terminal does not
appear in ordinary members' positions, name results, or GroupValues, but
TaskGroupResult.resultOf(key) MUST support the terminal's key.

Declarations MUST NOT create runtime cancellation tokens, futures, absolute deadlines, timers,
TTL snapshots, or invoke executors. runAll is the only public admission boundary; it
synchronously waits for result convergence and attempts bounded cleanup, preserving the
calling thread's interrupt flag. See the [synchronous exit](synchronous-scope-exit.md) and the
[submission contract](task-group-submission.md).

## 4. One-shot lifecycle and unified submission

### 4.1 Typed declaration keys <a id="typed-declaration-keys"></a>

- Keys MUST compare by object identity and MUST NOT have their identity recovered from names,
  types, or rendered content.
- Keys MUST hold only the diagnostic name and MUST NOT store a Class/TypeToken or perform
  runtime type checks on results.
- Names MUST be unique across ordinary members and terminals. A duplicate key is rejected for
  its duplicate name.
- A null key MUST throw NullPointerException; names are validated non-null, non-blank at the
  factory.
- A validation failure MUST NOT reserve the name or advance the stage: name reservation MUST
  come after every validation passes, or a rejected declaration eats the name and a retry
  falsely reports a duplicate. Overloads of the same kind MUST validate in the same order.
- The same key MUST be reusable across runs; results are isolated per run, and execution
  identities are minted per run.
- GroupValues.valueOf(key) MUST read only ordinary members and permits successful nulls; an
  unregistered key MUST throw IllegalArgumentException — including a fresh key with the same
  name, a terminal key, and a key in an empty group.
- TaskGroupResult.resultOf(key) MUST immediately return the success, failure, or cancellation
  result of a registered member or terminal; an unregistered key MUST throw
  IllegalArgumentException.
- Dynamic name/position value queries MUST return Object, and result-container queries return
  ImmediateResult<?>; there MUST NOT be a `<T> T valueOf(String)` letting the caller pick T
  arbitrarily.

Raw types or unchecked casts can break the generic constraints; that is the caller's
responsibility. The framework MUST NOT convert such violations into a `USER_CODE_FAILURE` through
additional raw-class checks; a JVM-inserted ClassCastException may still occur at later use
sites. A ClassCastException thrown by the user execution itself is, like any other exception,
`FAILED` with `USER_CODE_FAILURE`. Same-name keys not colliding does not mean duplicate diagnostic names are
allowed: identity addressing and in-group name uniqueness are independent constraints.

### 4.2 Draft lifecycle

A draft is confined to its creating thread; every call MUST validate the thread and the
current stage first, then the arguments. A successful par/combine advances the stage and
invalidates earlier stages; the first legal runAll call consumes the draft — even a failed
execution cannot be retried. closeGrace may only be set before the first member and does not
advance the stage. Execution/options/Par/key must not be null, and the Par must belong to the
runtime that created the draft. Omitted options equal TaskOptions.inheritTimeout().

group(name, timeout) requires an explicit positive budget; groupInheriting is valid only when
an outer scoped task exists at the submission site. The deadline counts from the unified
submission-preparation boundary. After preparation, execution is handed to the execution
pipeline; failure paths clear framework-held payloads. An unsubmitted draft may retain the
request closure — this is the price of the explicit draft lifecycle.

## 5. Value views and the terminal

combineValues' GroupValues input is built after all ordinary members succeed, ahead of the
terminal result; the public aggregate value view is readable only after the whole group
succeeds. Values, names, and keys align slot by slot in declaration order; completion order
does not affect positions. Snapshots are shallowly immutable, and value lists permit nulls.
combine and combineValues always receive a non-null view; an empty group exists only when no
terminal is declared, so a successful null member cannot be confused with an empty group.

A null terminalResult only means no combine was declared; a combine returning Void/null still
has a result container. A member failure skips the terminal, but the key results of members
and the terminal must remain readable. A terminal failure fails the aggregate value read,
while individually successful members' results remain readable.
Run, cancellation, rejection, observation, and cleanup semantics are in the
[terminal contract](task-group-terminal-combine.md).

## 6. Error timing

The factory validates names; the declaration phase validates ownership, arguments, and
duplicate names; the admission phase checks the runtime and the inherited deadline. Executor
rejections and execution exceptions are recorded as run results. Result queries do not wait,
do not consume the interrupt flag, and do not change their read-only behavior because the
current thread is interrupted.

## 7. Trade-offs

Reuse keys across runs. Keep task declarations local to one request. Saving
a chain prefix or an immutable definition can retain request data through
a `Callable`. A `Supplier<Callable<?>>` can capture the same objects. Neither
an explicit input bag nor inspecting a lambda reliably rules out other captures.
Resolving executor names on each run also delays configuration errors.

A future exposed during declaration would precede the token, deadline and
context. A placeholder would need rules for handoff, abandonment and invalid
declarations that never reach admission. Revisit reusable declarations only
for a concrete use case with a lifecycle that addresses both capture and
admission. The application still owns the resources its tasks capture.

A typed key keeps a result tied to its declaration. Untyped indexes can
compile with the wrong type and fail far from the declaration. A tuple
family requires new types for every arity and limits declarations in loops.
Revisit positional tuples only for repeated concrete uses and an agreed cap.

The reflection, storage, and comparison of Class/TypeToken are gone, along with the repeated
type argument at every declaration/query. Runtime schema type introspection is no longer
supported; dynamic callers handle Object themselves. Keys must keep the original object —
rebuilding one by name is rejected; generic safety does not cover raw/unchecked calls. No
global key registry, reflective type capture, Tuple3…TupleN, or second execution path is
introduced. Member values are uniformly addressed by key through `GroupValues`; dynamic
name/position reads return `Object` only where genuinely needed.
