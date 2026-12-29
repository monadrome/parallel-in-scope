# Guava ListenableFuture Cancellation Propagation Mechanics

> The correctness of `CancellationToken.bindOutcome` depends on a set of Guava cancellation-propagation
> semantics that are not intuitive. This document records those mechanics and their correct use.
> Every conclusion has been verified line by line against the `guava-33.7.2-jre` source (the
> version the parent POM pins), with source locations appended per section.
> For how the cancellation mechanism's layers connect and which contract owns each question, see
> the [cancellation model overview](cancellation-model.md).

## 1. The bind protocol <a id="bind-protocol" data-invariant></a>

`ScopeJoin.bind` selects the ordinary join rule. `QuorumRace.bindRace`
owns the quorum decision. Both give `CancellationToken.bindOutcome` an aggregate
that tracks all work and a way to connect their outcome. The token arms the
deadline and provides a single commit operation. A strategy, the deadline
and a cancellation request compete at the same transition. A second flag
for the winning strategy could disagree with the reason visible to children.

Cancellation is a signal to stop work. The caller derives the scope result
from the policy and the committed facts. A quorum win can cancel losers
while the scope succeeds. Under `AWAIT_ALL`, an individual failure can
coexist with a completed token. A dispatched deadline that loses the commit
can still stop ordinary submission. In a race it defers to the deciding
thread to preserve [child cancellation order](batch-race.md#race-decision).

The protocol assembles four roles.

- **Private outcome signals**: the token, combine gate and admission tracker MUST NOT
  give an aggregate a task failure to render. Guava can log Errors and secondary failures
  while delivering listeners. A throwing renderer can stop cancellation or kill a worker.
  Each signal forwards success and turns a failure or cancellation into a cancelled
  signal. For prepared tasks and adopted mirrors, a direct Guava transform reads
  the [stored outcome](batch-settle-attribution.md#settle-attribution) and signals
  success without copying the user value into the aggregate. Other futures still
  need exception handling. Keep a separate signal for each aggregate so cancellation
  of one signal cannot settle another ahead of the original task.
  Cancelling a pending signal still cancels the task. A completion action via
  `whenAllComplete` would introduce an
  interruptible runner on the thread delivering the last input.
- **Unified cancel handle**: a still-pending aggregate built as
  `allSettled(allSettled(futures), submitCanceller)` over signals. `successfulAsList` stays
  pending until every input completes, so at the moment "one member has failed" it is still
  pending, and cancelling it cascades to all inputs, including the submit canceller (§3).
  [Commit and cascade](#token-commit) determines when to cancel it.
- **Business outcome**: chosen by the scope's join policy (§1.1) and observed through a
  direct-executor `addCallback`. Under `FAIL_FAST` it is `allAsList` over those signals: `onSuccess`
  attempts `COMPLETED` and `onFailure` attempts `FAIL_FAST` and cascades. Under
  `AWAIT_ALL` it is `successfulAsList` over the signals, which never fails: `onSuccess` commits
  `COMPLETED` once every future settled, and `onFailure` is reached only when the aggregate is
  cancelled through the futureToken bridge after another transition already committed.
- **Deadline timer**: [deadline enforcement](#deadline-clock-domain) handles immediate expiry,
  scheduler selection, rejection and revocation. The timer uses the same handle as fail-fast.
- **futureToken bridge**: the token's own completion future is connected to the business outcome
  with `setFuture`, so cancel-before-bind still reaches the chain and a second bind does no
  collateral damage (§4).

Bind before submission. An executor can run the task inline. The armed deadline
is then the only built-in time limit that can request cancellation while the submitter is occupied.

The Guava mechanics below explain why [the callback and handle](#own-rules) must work in
both directions. Wrapping `allAsList` in `withTimeout` and matching `TimeoutException`
mistook a business exception for deadline expiry. `Task.withTimeout` still uses the wrapper
for derived views, outside [result attribution](task-group-cancellation.md#outcome-attribution-mapping).

### 1.1 Join policy <a id="join-policy" data-invariant></a>

A batch selects `joinPolicy` on `BatchOptions` or `BatchStart` before `map`. A group
selects it on `GroupStart` before the first member. The default is `FAIL_FAST` and there
is no runtime-level default. A [race](batch-race.md#race-decision) has its own decision
rule. For `runAll`, the policy chooses only when the scope's outcome is decided.
Both policies share the commit, cascade, interruption, attribution and freeze steps.

- MUST: under `FAIL_FAST`, the first member failure or cancellation cancels every unfinished
  member. A failure attempts `FAIL_FAST`. A directly cancelled group member instead triggers
  [group cancellation](task-group-cancellation.md#direct-member-cancellation) before the
  aggregate callback can decide. A directly cancelled batch element can itself trigger
  `FAIL_FAST` through the aggregate.
- MUST: under `AWAIT_ALL`, an individual failure or cancellation does not decide the scope
  or cancel siblings; the scope token commits `COMPLETED` when every bound future has settled, and a
  batch's sliding window keeps refilling.
- MUST: the deadline, a member deadline escalating to its group, `cancelOn`, parent propagation,
  and the internal scope `close()` can cancel the scope under either policy.
- MUST: a terminal combine runs only when every member succeeded. Under `AWAIT_ALL`, once every
  member has settled and any did not succeed, the settling thread commits `FAIL_FAST` on the
  scope token (`failFastCancel`), which cancels the only still-bound future, the never-submitted
  combine; it reads `ABORTED_BY_FAIL_FAST`. A group calls this after the settling member's
  success count is published, before that member is counted by the convergence barrier, so
  convergence never waits for a combine nothing would settle.
- MUST NOT: a nested scope inherit its parent's policy; each scope declares its own.

Scope termination is the same function of frozen results under both policies
([task-termination-and-scope.md](task-termination-and-scope.md#scope-termination)): `AWAIT_ALL` adds no
termination kind, and a scope with one failure among successes is `FAILED`, its per-member
outcomes in `results()`.

Rejected alternatives (2026-11-28):

- **An open cancellation-strategy interface or user predicate.** It would expose the
  package-private token (§5.3) or mirror its state machine publicly, and put user code on the
  convergence thread (the direct-executor callbacks of bind and group member completion).
  `AWAIT_ALL` plus `cancelOn(signal)` already expresses "cancel when my rule says so", attributed
  `CANCELLED_BY_CALLER`.
- **`IGNORE`/`COLLECT` policies and a `PARTIAL` scope termination.** Partial outcomes already have
  a vocabulary: per-member `TaskTermination` in `results()`. A third scope kind would duplicate
  it and weaken the `orThrow()` gate.
- **First-k-successes as a third policy.** It returns k winners, not input-aligned results, and
  `orThrow()` means "every element succeeded"; that shape belongs to its own entry point,
  [`MappedBatch.raceK`](batch-race.md).
- **A per-member "optional" flag.** It collides with null-as-success in `GroupValues`; a member
  that may degrade returns a fallback value itself.
- **A runtime-wide default policy.** It would silently change the meaning of every existing
  `runAll` call site.
- **Committing the combine skip on the combine's own token.** A batch combine's view is bound to
  the batch token so that fail-fast reads `ABORTED_BY_FAIL_FAST`; a child token would read
  `CANCELLED_BY_PARENT_SCOPE` under fail-fast. Committing on the scope token after every member
  settled reaches only the combine, under one rule for batches and groups.
- **Renaming `ABORTED_BY_FAIL_FAST` to `ABORTED_BY_SIBLING`** (maintainer, 2026-11-28). The name
  reads oddly only for the skipped combine under `AWAIT_ALL`, where the scope token does commit
  `FAIL_FAST`; the rename would break every caller's `switch` and the published documentation for
  that one case. The kind's Javadoc states both uses instead.

## 2. Mechanic one: cancellation and failure travel on two different paths

Failure propagates **downstream** along the chain (toward the output): input fails → output
fails (transform skips, catching enters the fallback).
Cancellation propagates **upstream** along the chain (toward the input): output is cancelled →
`afterDone()` → `maybePropagateCancellationTo(input)` → input is cancelled → all the way to the
chain base. The opposite directions are the source of all the confusion.

One generic combination chain illustrates both directions (not bind's actual shape — bind has no
catchingAsync):

```text
output.cancel(true)                     member.future.cancel(true)
        │                                        │
        ▼ (upstream)                             ▼ (from the chain base upward)
catchingAsync → transform → withTimeout → allAsList → withTimeout → transform → catchingAsync
        │                                        │
        ▼ fallback does not run                  ▼ fallback runs (see below)
```

### 2.1 The catching family: cancellation does not enter the fallback

The top of `AbstractCatchingFuture.run()`:

```java
if ((localInputFuture == null | ...) 
        || isCancelled()) {    // volatile read, checking the output (self)
    return;
}
```

Top-down cancellation cancels the catchingAsync's **output** first; when the input later
completes and triggers `run()`, `isCancelled()` hits and returns immediately. Any logic in the
fallback is dead code on this path.

### 2.2 Bottom-up: cancellation enters the fallback as CancellationException

When a member future is cancelled directly, cancellation travels from the chain base upward:
input cancelled → `transform`'s `run()` completes the output as cancelled for a cancelled input
(`AbstractTransformFuture.run()` mirrors the cancelled input through `setFuture`, which
preserves the cancellation while clearing the interrupt bit)
→ by the time it reaches catchingAsync the input is cancelled but the output is not →
`getDone(input)` throws `CancellationException` → caught by `catch (Throwable t)` (the source
comment says *"this includes CancellationException"*) → `exceptionType` is `Throwable.class` →
matches → **the fallback is invoked with a CancellationException**.

The same fallback: does not run top-down, runs bottom-up. Direction decides behavior.

### 2.3 addCallback: cancellation enters onFailure too

`Futures.CallbackListener.run()` reads the future uninterruptibly through `getDone`; a
cancelled future throws `CancellationException` (a RuntimeException), which lands in the
catch-all `Throwable` branch → `onFailure(e)` is invoked. **Both directions enter
onFailure** — this is the essential difference between addCallback and the catching family.

## 3. Mechanic two: the aggregate future's cancellation cascade (allAsList ≠ successfulAsList)

`AggregateFuture.afterDone()`: when an aggregate future is cancelled, it iterates and cancels
all inputs (`future.cancel(wasInterrupted())`). **Precondition: the aggregate future is still
pending and its `futures` field has not been cleared.**

| | `allAsList` (allMustSucceed=true) | `successfulAsList` (allMustSucceed=false) |
|---|---|---|
| An input fails | The aggregate future **fails immediately** (terminal) → cancelling it afterwards is a no-op, no cascade to any input | The failure is recorded as null; terminal only when **all** inputs complete → still pending at this moment |
| An input is cancelled | `processAllMustSucceedDoneFuture`: `futures = null; cancel(false)` → the aggregate completes as **cancelled**, **no** cascade to other inputs | Stays pending as above |
| Cancel the aggregate (while pending) | Cascades to all inputs | Cascades to all inputs |
| Suitable role | The "all must succeed" arbiter | **The unified cancel handle** |

Conclusion: **only a still-pending aggregate future is safe to use as a cancel handle.**
`allAsList` is terminal at the first failure/cancellation and naturally misses the cancellation
window. Nesting one layer of `successfulAsList(futures, submitCanceller)` pulls the task futures
and the submitter into the same cancellable handle.

## 4. The two-way bridge of setFuture and cancel <a id="setfuture-cancel-bridge"></a>

- **Why cancel-before-bind works**: calling `setFuture(x)` on an already-cancelled future
  returns false and **cancels x** (the `localValue instanceof Cancellation` branch at the tail
  of `AbstractFuture.setFuture`). So if `futureToken` is cancelled first and bound afterwards,
  the chain still gets cancelled.
- **A second bind does no collateral damage**: calling `setFuture(x)` on an already-**successful**
  future only returns false; x is unaffected.
- **cancel propagates to the delegate**: `futureToken.cancel` continues cancelling the chain
  brought in by `setFuture` (a DelegatingToFuture) — the Trusted loop of `AbstractFuture.cancel`
  — and propagates upstream through `afterDone` all the way.
- **TimeoutFuture**: output cancelled → cancels the delegate + cancels the scheduled timer task
  (leak prevention).

## 5. Propagation of the interrupt bit <a id="interrupt-bit-propagation"></a>

`cancel(mayInterruptIfRunning)` stores the interrupt bit into the `Cancellation` value, and it
is preserved along the chain via `wasInterrupted()`:

- `maybePropagateCancellationTo`: `related.cancel(wasInterrupted())` — chained propagation does
  not drop the interrupt bit
- `AggregateFuture.afterDone` cascades to inputs with `wasInterrupted()`
- `allAsList`'s self-cancellation for a cancelled input uses `cancel(false)` — that is the
  semantics of "completing as cancelled", not "requesting cancellation", and should not carry
  interruption
- The `cancel(false)` contract: the cascade proceeds as usual, but running tasks are not
  interrupted. This library's cancellation paths do not use it on work futures (§5.1); inside
  Guava it appears only in the "completing as cancelled" mirror, in combiners, and to revoke
  scheduled timer tasks

## 5.1 Every framework cancellation interrupts <a id="every-framework-cancellation-interrupts"></a>

MUST: every framework cancellation of bound work requests interruption with `cancel(true)`.
This includes deadlines, fail-fast, quorum, explicit and request-source cancellation, and
ancestor propagation. `cancelBoundWork` applies this to `allFutures`. The token records no
interruption intent. There MUST NOT be a non-interrupting entry or a flag on `cancelOn`.
[Runner delivery](interruption-contract.md#cancel-interrupt-delivery) governs the handoff.

Rationale: whether an execution can tolerate interruption is a property of the execution, which
the cancellation source does not know; the liveness of deadlines and fail-fast depends on
interruption, so turning interruption off for only one source is half a cover — an
interruption-averse execution would still be interrupted by the other three sources. At
cancellation time the result is already settled; not interrupting only keeps the thread
occupied a while longer, and a late value has no reader.

Rejected: keeping `cancelOn(signal, boolean interrupt)` and an interruption intent in the token
(a `Decision` publishing state and intent together, intent propagating down the parent chain,
losers forbidden from upgrading intent) — it would give one source half-cover protection while
requiring the kernel to maintain a whole set of intent invariants; a scope- or member-level
"no interruption" policy — it would have to take effect on all four sources at once and weaken
deadline liveness, and is not introduced before a real need exists. Re-entry condition: a real
need appears, and the new design takes effect consistently across all cancellation sources.

## 5.2 The deadline clock domain (an internal time seam) <a id="deadline-clock-domain" data-invariant></a>

At construction `CancellationToken` takes the earlier of the requested and parent deadlines.
Bind accepts no duration. An explicit timeout (`Par.batch`, `BatchOptions.timeout`,
`TaskOptions.timeout`, `ParRuntime.group`) MUST resolve to a finite deadline. Clamp the
sum at `Long.MAX_VALUE - 1` even on overflow. Reaching the `Long.MAX_VALUE` no-deadline
sentinel would drop the timer and reduce default cleanup to zero for a larger timeout.
Only inheritance can supply that sentinel.
Public entries always have a deadline. At the clamp point the deadline has already expired,
a case reachable with a manual clock.

For a given reading of the token's clock, bind and checkpoints MUST treat the deadline
as expired exactly when `Deadlines.remaining` returns zero. Equality expires a finite
deadline. A raw comparison would also expire an unbounded token when the clock
reads `Long.MAX_VALUE`, even though its remaining budget stays at `Long.MAX_VALUE`.

Bind checks expiry synchronously. If already expired it attempts `TIMEOUT`, cancels bound
work before returning and arms no timer. Otherwise only a running token with a finite
deadline needs a timer. Its action attempts `TIMEOUT` under [commit and cascade](#token-commit).
Completion of `futureToken` revokes the timer so the scheduler cannot retain the token
until expiry. [Checkpoints and blocking waits](interruption-contract.md#checkpoint-waits)
can enforce expiry independently, even on an unbound token.

The runtime MUST dispatch timeout actions off the timer thread. A blocked
callback or [diagnostic handler](task-group-api-and-options.md#logging) MUST NOT
exhaust the workers available to cancel unrelated scopes. A fixed pool shared
by these actions could stall every later timeout. The runtime accepts the cost
of additional workers when actions block. Only deadline actions and releases
use this pool. [Runtime announcements](task-group-api-and-options.md#logging)
have their own nonblocking limit and never run on its workers.

- MUST: a child token inherits its parent's clock (enforced by the constructor); one token tree
  shares one clock domain; only a root token accepts an explicit `Ticker`.
  Production uses the system clock and tests may inject a manual clock.
- MUST: deadline reads (`remaining()`, bind's expiry check and scheduling delay, `Checkpoints`'
  expiry backstop) always read the token's own clock; never mix reads across two clock domains.
- MUST: the clock and the scheduler that fires on it propagate down the token tree as a pair. A
  root token takes both from the `ParRuntime`'s root clock and `timeoutScheduler()` (two halves
  of the same test seam — package-private Builder hooks, not a public SPI — and must be replaced
  as a pair); child tokens inherit the same scheduler from their parent. bind prefers the
  domain scheduler carried by the token tree; the scheduler parameter is only a backstop for
  tokens with no runtime seam — otherwise a nested unit's deadline would carry a virtual
  domain's delay value onto a child runtime's real scheduler and never fire under controlled
  time.  Exceptional pairing: the ancestor runtime owning the domain scheduler may already be
  closed (a cancelled execution still running and nesting submissions into another runtime),
  and its scheduler rejects new tasks; bind then falls back to the caller's live scheduler to
  arm the deadline — when the ancestor retired on the real clock the delay value is still
  valid, and a retired manual clock would never advance again, so the fallback cannot fire
  later.
- MUST: a terminal token's bind does not arm a timer. After a terminal state no transition can
  win, and the deadline is meaningless; cancellation arrives at the bound work intact through
  the futureToken/setFuture bridge and the onFailure callback. Skipping the arming also keeps a
  terminal token's bind from touching a scheduler that may have closed with its owning runtime
  (a group start can hit cancellation and closure after admission).
  MUST: the liveness check and the schedule between arming are check-then-act: cancellation can
  land in between and retire the scheduler with the runtime closing. When both schedulers
  reject, if the token concurrently went terminal, bind absorbs the rejection (terminal already
  implies cancellation; the timer has nothing to do); if the token is still RUNNING, the
  deadline cannot be enforced and the rejection must propagate as usual — silently dropping a
  deadline violates the timeout contract.
- MUST: a cleanup budget derived from a deadline (the closeGrace default) derives its relative
  budget inside the token's own clock domain, then spends that budget as a real bounded wait.
  Never cross-subtract the token's deadline with `System.nanoTime()`: inside a manual clock
  domain that reads 0 and would silently shrink the cleanup wait into a single check.
- Nested ParRuntimes: `MultiTaskContext.resolve` inherits the parent token's clock and
  scheduler when a cancellation parent exists; only a root submission takes the local runtime's
  pair — cross-runtime nesting does not mix domains. An empty nested group's token has no
  parent link (avoiding a lingering parent listener), but its clock and scheduler still come
  from the parent domain — that token never binds and never schedules a timer; taking the
  parent domain only keeps the pairing rule exception-free.
- Bounded cleanup waits and observation timestamps (submitTime/start/end, report times) MUST
  stay on the real clock: they are cross-thread real-time observations; the virtual clock only
  governs deadline judgment and scheduling and must not fake the passage of a wait.
- Virtual time runs no real workers: executions, runner interrupt delivery, and races still
  happen on real threads; deterministic interleaving tests (gates/latches) are unchanged and
  are not replaced by the time seam.

A public clock replacement would have to control the scheduler as well. Advancing
one without the other can strand a synchronous waiter. Test application timeouts
with injected budgets and interruptible stubs. Revisit only for a concrete gap
and a design covering paired replacement, nested runtimes, fallback and firing
threads. Keep explicit or inherited deadlines unless every finite bound harms a
real use case and a deadline-free design preserves liveness.

## 5.3 The token is a package-private kernel type <a id="token-kernel-type"></a>

`CancellationToken` and `CancellationToken.State` MUST stay package-private: no public member
accepts or returns a token; a user-built token connects to no execution (no scheduler, the
deadline never fires, `cancel()` has no object to act on), and making it public would only
create the illusion of "holding a cancellation handle". The public attribution vocabulary MUST
be `TaskTermination` alone; public Javadoc and user documentation MUST NOT link to or teach the
token. Cancelling a run from outside MUST go through the explicit cancellation inputs of §5.4
into the existing execution token; the token MUST NOT be re-exposed. Rejected: keeping it
public with an "internal" Javadoc note (Java 8 has no module boundary — the root package's
package-private boundary is the encapsulation boundary); only removing the public constructors
(still a public type users cannot obtain instances of); adding a `map(..., token)` entry
(equivalent to restoring a public run handle and exposing the parent chain, deadline, bind, and
the attribution state machine). Historical source: `proposal:P0025`
(internal-cancellation-token).

## 5.4 Explicit request-cancellation inputs <a id="explicit-request-cancellation-inputs"></a>

`cancelOn(ListenableFuture<?> signal)` on `BatchStart`, `BatchOptions` and
`GroupStart` wires external events such as request disconnects into the existing execution
token. This expresses only scope-level cancellation. `TaskOptions` MUST NOT grow a
same-named capability, to avoid creating a second policy and
attribution surface on members. A declaration only stores the source and MUST NOT create
runtime state or register listeners.

- When the source completes in any way — success, failure, or cancellation — it MUST invoke the
  existing execution token's `CANCELLED` path, interrupting running executions like every other
  cancellation source (§5.1). It MUST NOT complete or reversely cancel the user-owned source.
  No new parent tree, request scope, or public cancellation handle is added.
- Registration MUST complete after all preparation succeeds and before the token bind and any
  submission; the group path passes through the empty-group shortcut first. Install the
  severable holder first, then call `signal.addListener(..., directExecutor())`, so an
  already-completed source's synchronous callback takes effect before any inline execution. A
  preparation failure MUST NOT leave a listener behind; an admission failure after registration
  MUST sever the holder and preserve the original exception behavior.
- Any terminal state of the execution token MUST deterministically sever the source's reference
  to the execution. The source listener only reaches the holder of an indirect cancellation
  action; once a terminal state clears that action, it must no longer directly retain the
  execution token, running futures, or results. MUST NOT use `WeakReference` in place of
  explicit severing. When one source is reused across multiple executions, each admission has
  its own holder and lifecycle.
- When source cancellation determines the primary scope outcome, the scope reports `CANCELLED_BY_CALLER`.
  Tasks cancelled by the scope see `CANCELLED_BY_PARENT_SCOPE`. The existing
  [scope termination rules](task-termination-and-scope.md) still determine the primary outcome.
  Races with ancestors, deadlines and fail-fast remain first-wins.
- Empty plain batches and empty groups register no source and return `SUCCESS`.
  Combined batches and races reject empty input before registration. The synchronous exit,
  bounded cleanup and execution-exit confirmation are unchanged. Interruption is a
  cooperative signal and MUST NOT be claimed to have stopped arbitrary HTTP/JDBC I/O or user code.

Rejected alternative directions: re-exposing the token or adding a public `CancellationSource`
(a duplicated concept exposing the internal state machine); accepting a `CompletionStage`
(forming a second future system); an ambient `RequestScope` or a second parent tree (adding
attribution and sealing protocols); requiring immutable options to clear the source
automatically (the source field is held for the request's lifetime anyway).
Historical source: `proposal:P0001`; the removal of the interruption parameter is in §5.1.

Claims rejected in review: counting the second cancellation from a terminal-race loser was
requested — the loser only calls `futureToken.cancel(true)` once more; that future's value is
never read, its listeners (parent propagation, timer revocation) all re-read state, and with
COMPLETED already committed parent propagation is a no-op, equivalent to not calling. Supporting
`cancel(false)` for adopted members was requested — the public surface has no member handle and
adopted members are not handed to executors, so there is no selectable interruption intent.
Upgrading every ordinary bound direct-cancel or parent-propagated `cancel(false)` to `true` was
rejected — Guava first cancels the inputs with `wasInterrupted()=false` along the
futureToken→allAsList chain, and the aggregate callback's `cancel(true)` landing on an
already-terminal future is a no-op; that distinction lost its object with §5.1's intent removal
and is not reopened. The combine timeout regression need not assert attribution for a
fault injection that wrote `TIMEOUT` directly. A business exception cannot commit that state
([settlement rules](task-group-cancellation.md#outcome-attribution-mapping)).

## 6. Cheat sheet

| API | Input cancelled | Output cancelled |
|---|---|---|
| `transform` | Output completes as cancelled in `run()` (mirrors the cancelled input, no interruption) | `afterDone` propagates to the input |
| `catching` / `catchingAsync` | Output not cancelled: fallback runs with `CancellationException`; output cancelled: early return | Propagates to the input; fallback does not run |
| `withTimeout` | `Fire` mirrors the cancelled delegate into the output (no interruption) | Cancels the delegate + the timer task |
| `addCallback` | `onFailure(CancellationException)` | `onFailure(CancellationException)` |
| `allAsList` | Itself becomes cancelled-terminal, no cascade | Cascades to all while pending; no-op once failed |
| `successfulAsList` | Stays pending | Cascades to all |

## 7. Rules for ourselves <a id="own-rules"></a>

Use `addCallback` when cancellation must trigger handling. A `catchingAsync` fallback
only handles failures coming from below (§2). The unified handle must remain pending
through the first failure (§3). Check each combiner's direction in §6 before changing the chain.

### Commit and cascade <a id="token-commit" data-invariant></a>

Each token decides independently. The winner of `transitionTo`'s
`compareAndSet(RUNNING, terminal)` MUST release the
[parent](#parent-listener-release) and [request](#explicit-request-cancellation-inputs)
links and synchronously notify state listeners, in that order. The winning source performs
its cancellation actions after notification. Listeners can themselves trigger cancellation,
including [group timeout escalation](task-group-cancellation.md#group-deadline).
`isCancelled()` cannot identify the winner. Classification reads the
[committed state](task-group-cancellation.md#outcome-attribution-mapping).

- Explicit cancellation and parent propagation cancel `futureToken` with `cancel(true)` on
  winning. A cancelling parent attempts `PROPAGATED_CANCELLED` in each linked child.
  A terminal child keeps its decision. A `COMPLETED` parent never propagates
  cancellation (`shouldInterruptCurrentThread()` is false).
- The ordinary fail-fast aggregate's `onFailure` MUST cascade even when its `FAIL_FAST`
  transition loses. It may be the only path to the submit canceller after explicit
  cancellation. A repeated cancellation of a terminal future is harmless. The ordinary
  timer also cascades on losing. Neither loser can overwrite state or repeat notification.
- [Race binding](batch-race.md#mechanism) has its own order. A losing scheduled timer
  MUST NOT cascade ahead of the deciding thread.

## 8. Terminal release of the parent listener's child reference (the result-retention contract) <a id="parent-listener-release"></a>

The implementation shape of parent→child cancellation propagation: at child-token construction
a listener is registered on `parent.futureToken`; that listener **does not capture the child
token directly** but reaches it through the private holder `ParentCancellationLink` (holding the
parent and a nullable child), whose child reference can be explicitly released. When the parent
future dispatches its terminal state, propagation runs only while the child reference is non-null.

- MUST: when the child token wins any terminal transition in `transitionTo`, it releases the
  holder's child reference by setting it to null. The running parent's listener list can no
  longer retain that token.
- MUST NOT: the parent-side listener must not strongly reference the child token through a
  lambda capture or method reference. Otherwise a still-running parent token would retain every
  completed child's token through its own non-terminal listener list, and with it the success
  result list on the child's `futureToken` (historical successful child calls' results would
  then be retained in proportion to call count instead of active child scope count).
- MUST NOT: do not use `WeakReference` in place of explicit child-reference release. Propagation
  must remain effective for a still-RUNNING child even after user code has dropped the child
  handle; a weak reference would silently lose propagation at exactly that moment.
- MUST: at construction, install the holder first, then register the parent listener. The
  parent may already be cancelled, in which case the listener runs synchronously inside
  `addListener` and makes the child commit `PROPAGATED_CANCELLED`; the holder must already be
  visible for that synchronous terminal transition to release its child reference, otherwise the
  reference survives construction.
- Residue (accepted): while the parent runs, its listener stack still accumulates one
  `ParentCancellationLink` node per historical (terminal) child batch. The business results are
  released; a node is a small constant per child; the release boundary remains the parent future's
  terminal state.
- Race: the parent's terminal dispatch and the child's terminal reference release can be
  concurrent. Releasing the child reference is GC hygiene, not a synchronization protocol: the
  decision point is still the child's terminal CAS — while the child is RUNNING the holder's child
  reference is non-null and propagation proceeds; once the child is terminal, propagation was
  already a no-op (the CAS fails, or cancelling an already-terminal future is a no-op). Reference
  release changes no observable behavior.
- bind-before-submit, first-wins attribution, and deadline-min propagation do not pass through
  the holder and are unaffected by child-reference release.

## Source index (guava-33.7.2-jre)

| Conclusion | Location |
|---|---|
| Cancellation propagates to the input | `AbstractFuture#maybePropagateCancellationTo` |
| setFuture cancels its argument on an already-cancelled future | `AbstractFuture#setFuture` |
| cancel propagates into DelegatingToFuture | `AbstractFuture#cancel` |
| catching's isCancelled early return / catch Throwable includes cancellation | `AbstractCatchingFuture#run` |
| transform's setFuture mirror of a cancelled input | `AbstractTransformFuture#run` |
| Timer cleared when the timeout output is cancelled | `TimeoutFuture#afterDone`, `TimeoutFuture.Fire#run` |
| Aggregate future cancellation cascade | `AggregateFuture#afterDone` |
| allAsList's self-cancellation for a cancelled input | `AggregateFuture#processAllMustSucceedDoneFuture` |
| Cancellation enters onFailure too | `Futures.CallbackListener#run` |
