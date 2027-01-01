# Guava ListenableFuture Cancellation Propagation Mechanics

The [cancellation map](cancellation-model.md) connects the layers. A
[deadline](#deadline-clock-domain) records expiry once. Each [token](#token-commit)
decides locally whether to stop. Cancelling a Guava future delivers that decision
to work that can still settle.

## 1. The bind protocol <a id="bind-protocol" data-invariant></a>

`ScopeJoin.bind` selects the ordinary join rule. `QuorumRace.bindRace`
owns the quorum decision. Both give `CancellationToken.bindOutcome` an aggregate
that tracks all work and a way to connect their outcome. The scope registers
for expiry and provides a single commit operation. A strategy, the deadline
and a cancellation request compete at the same transition. A second flag
for the winning strategy could disagree with the reason visible to children.

Cancellation is a signal to stop work. The caller derives the scope result
from the policy and the committed facts. A quorum win can cancel losers
while the scope succeeds. Under `AWAIT_ALL`, an individual failure can
coexist with a completed token. A dispatched deadline that loses the commit
can still stop ordinary submission. In a race it defers to the deciding
thread to preserve [child cancellation order](batch-race.md#race-decision).

Binding connects the following roles before the first handoff.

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
- **Unified cancel handle.** `ScopeJoin.Work` observes settlement of every task
  signal and the submission signal through `successfulAsList`. It stays pending
  through a member failure while any work remains. Its own cancellation MUST
  attempt every input under either join policy and in races. A worker that
  throws during interruption cannot stop later members, submission or the
  aggregate's settlement listeners from receiving cancellation.
- **Business outcome.** For ordinary joins a direct-executor `addCallback` observes
  the task signals. Under `FAIL_FAST`, `allAsList` attempts `COMPLETED` on success
  and `FAIL_FAST` on failure. Under `AWAIT_ALL`, `successfulAsList` attempts
  `COMPLETED` once every task settles. Cancellation through `futureToken` can
  reach `onFailure` after another transition already committed. Neither join
  includes the submission signal in the business outcome.
- **Deadline registration.** [Deadline enforcement](#deadline-clock-domain) handles
  immediate expiry, shared scheduling, rejection and release.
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
  or cancel siblings. The scope token commits `COMPLETED` when every bound task has settled, and a
  batch's sliding window keeps refilling.
- MUST: the deadline, a member deadline escalating to its group, `cancelOn`, parent propagation,
  and the internal scope `close()` can cancel the scope under either policy.
- MUST: a terminal combine runs only when every member succeeded. Under `AWAIT_ALL`, once every
  member has settled and any did not succeed, the settling thread attempts
  `FAIL_FAST` on the scope token through `failFastCancel`. If it wins, it MUST
  cancel the never-submitted combine and any pending submission signal, even
  if a still-running descendant refuses interruption. The last mapper may have returned while the
  executor is still inside `execute`. Cancelling only the business outcome
  would strand the caller there. A winning skip attributes the combine to
  `ABORTED_BY_FAIL_FAST`. If a prior decision won, the skip leaves both
  delivery and attribution to that winner.
  A group calls this after the settling member's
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
  settled leaves the combine as the only unfinished task under one rule for batches and groups.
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

One generic combination chain illustrates both directions.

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
| Suitable role | The "all must succeed" arbiter | Observer for the unified work handle |

An `allAsList` that has failed is already terminal. Even a still-pending
Guava aggregate can stop its cancellation loop at the first escaping error.
Two refusing workers can defeat both a business aggregate and a second
aggregate over the same tasks. The work handle therefore observes settlement
through Guava and cancels the individual signals itself. It uses the same
[deferred failure rule](interruption-contract.md#cancel-interrupt-delivery)
as a task to finish notifying listeners before reporting a refusal.
A direct call to cancel the work handle receives the first refusal, including
a runtime exception. During a token broadcast, ordinary joins and races MUST
apply the listener policy separately to the primary failure from each input.
Record runtime exceptions for admission recovery and diagnose them by type.
The scope MUST preserve the first checked exception or `Error` for the
[delivering caller](#token-commit), including when an earlier worker
refused interruption with a runtime exception.

After visiting the children, the broadcaster cancels a bound race before
cancelling the bridge and remaining work. This gives the scope each
candidate's refusal for individual handling. The bridge alone would
report only the first refusal.

The [task notification rule](interruption-contract.md#cancel-interrupt-delivery)
selects one primary failure per task. A listener that throws after its own
worker refuses interruption produces a separate diagnostic. If the refusal
is a runtime exception, the signal caller can still return normally.
An application signal may itself catch exceptions after the callback throws.
For example, Guava logs checked exceptions from a direct listener.
For the library's own decision listeners, [the executor boundary](task-group-api-and-options.md#logging)
handles these exceptions by type once the decision has drained its work.
The same rule covers exceptions from listeners added to a task future and
refusals from their executors. A directly invoked cancellation still
rethrows the selected failure to its caller.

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
ancestor propagation. The token records no interruption intent. There MUST NOT be a
non-interrupting entry or a flag on `cancelOn`.
[Runner delivery](interruption-contract.md#cancel-interrupt-delivery) governs the handoff.

Rationale: whether an execution can tolerate interruption is a property of the execution, which
the cancellation source does not know; the liveness of deadlines and fail-fast depends on
interruption, so turning interruption off for only one source is half a cover — an
interruption-averse execution would still be interrupted by other sources. Once
future cancellation wins, a late value has no reader. Before it wins, the
[task's own outcome](task-group-cancellation.md#outcome-attribution-mapping)
can still settle.

Rejected: keeping `cancelOn(signal, boolean interrupt)` and an interruption intent in the token
(a `Decision` publishing state and intent together, intent propagating down the parent chain,
losers forbidden from upgrading intent) — it would give one source half-cover protection while
requiring the kernel to maintain a whole set of intent invariants; a scope- or member-level
"no interruption" policy — it would have to take effect on all four sources at once and weaken
deadline liveness, and is not introduced before a real need exists. Re-entry condition: a real
need appears, and the new design takes effect consistently across all cancellation sources.

## 5.2 The deadline clock domain (an internal time seam) <a id="deadline-clock-domain" data-invariant></a>

The package-private `Deadline` holds an absolute cutoff on a monotonic clock.
Inheritance and requests at or after the parent's cutoff MUST reuse the same
deadline. While that deadline remains active, a strictly earlier request gets
a separate deadline in the same clock domain. A nested scope with its own shorter budget can time out and return
control to its caller. [A group member](task-group-cancellation.md#group-deadline)
with a shorter budget can instead stop its group.

Bind accepts no duration. An explicit timeout (`Par.batch`, `BatchOptions.timeout`,
`TaskOptions.timeout`, `ParRuntime.group`) MUST resolve to a finite deadline. Clamp the
sum at `Long.MAX_VALUE - 1` even on overflow. Reaching the `Long.MAX_VALUE` no-deadline
sentinel would drop the timer and reduce default cleanup to zero for a larger timeout.
Only inheritance can supply that sentinel.
Public entries always have a deadline. At the clamp point the deadline has already expired,
a case reachable with a manual clock.

Until expiry is confirmed, bind and checkpoints MUST treat the deadline
as expired exactly when `Deadlines.remaining` returns zero. Equality expires a finite
deadline. A raw comparison would also expire an unbounded token when the clock
reads `Long.MAX_VALUE`, even though its remaining budget stays at `Long.MAX_VALUE`.

Reading the remaining budget MUST have no cancellation side effects. Passing the
cutoff allows the timer, bind, task entry, a checkpoint, a timed wait or an abort
registration to confirm expiry. They share one `ACTIVE` → `EXPIRED` transition.
A scope's completion, failure or cancellation MUST NOT expire or reset its deadline.
Expiry alone says nothing about which [local decisions](#token-commit) have committed.
The operational sample that bounds a blocking wait or arms an alarm MUST
preserve a zero result across signed wrap. A second clock read after the
external call can otherwise give an expired wait a new budget. Plain budget
queries still leave both the deadline and local decisions unchanged.

**Registration and release.** Each nonempty scope registers independently before
handoff if it still needs deadline notification. Bind checks expiry synchronously.
If expiry precedes registration, bind resolves the cancellation path and
cancels the bound work before returning, without arming a timer. Both the
thread installing the timer and any thread waiting for installation or
retirement MUST recheck the budget before admitting a ready result. If expiry
wins during installation, release the handle when notification duties finish.
Each scheduling attempt MUST sample the remaining budget on the shared
clock. A zero delay confirms expiry immediately. Waiting for a later sample
can lose that observation at signed wrap. A registration racing expiry MUST either
participate in the broadcast or observe expiry itself. The first registration for a
live finite deadline arms its timer. At most one timer per deadline may be effective
at a time. Independent timers would duplicate scheduling and let notification order
choose the origin of an inherited timeout.

A scope MUST keep its registration until its logical work has settled **and** it
has discharged its cancellation responsibilities, including descendant notification,
aborts and cancellation of bound work. Count queued and unsubmitted tasks, any
declared combine (even if skipped) and the batch submission signal. A completed
business outcome can still leave a refill blocked in `execute()`. The timeout must
be able to [cancel that signal](sliding-window-refill.md) without waiting for the
handoff to return. [Execution exit and observation publication](task-termination-and-scope.md#completion-layers)
are separate and do not hold the registration open. On [failed admission](#token-commit),
rollback takes responsibility for cancelling each prepared future and the submission
signal. It can retire the timer once it has reached the live aborts.

Only the last release can disarm a shared timer. A nested scope still running
after its parent completed keeps its own registration. A task that outlives its
future can also start a nested scope later. On a cancelled path the child accepts
the cancellation before entering user code. On a completed path without
cancellation, it registers against the original cutoff, rearming for the remaining
budget if necessary. After expiry it can commit `TIMEOUT` itself. A completed
parent stays completed. A confirmed expiry still applies if the ticker crosses
the signed boundary and a new explicit timeout produces a numerically earlier
cutoff. A shorter deadline created before confirmation MUST also observe a
later confirmation of its enclosing cutoff. Its independent timer and local
decision remain separate. Checking only at creation misses a wrap while
the child waits to bind. A remaining-time read MUST also honor expiry confirmed during its
clock sample. Checking only before the sample can restore a positive budget
when the clock wraps during the read. Transferring the parent's timer to one child would miss
other branches and children created after release.

**Timer startup.** A runtime MUST start its own deadline timer before
returning from construction, using TTL's inheritance-disabled factory. The timer MUST
start one worker in the real action pool before admitting requests.
A lazy start could copy the first request into later timeout workers or
fail after the queue accepts an alarm but before the caller gets a handle.
Starting just the timer misses an inherited value that refuses a second
copy. Retrying that copy indefinitely would leave every timeout pending.

Build outside requests. Ordinary inheritable values must be safe to copy
on the builder and timer threads without waiting for the builder to return.
Java 8 has no public switch to suppress every such value. Reject construction
in a daemon thread group before reserving a thread. A failed constructor
could otherwise prevent automatic group destruction on older JDKs.
Moving the thread to an ancestor would escape application ownership.

The timer stays alive while idle. The initial action worker can service
later alarms and ages out with the cached pool. The builder MUST preserve
interruption across thread creation and the worker wait. Use one record
for diagnostic and deadline startup. Sample the flag again before each
factory can copy context, both before TTL clearing and inside the
delegate before and after ordinary inheritance. Even a failed copy can
leave a signal pending for the TTL restore callback. Only the initial timer creation
consults the builder's record. Registration checks between the two copies can
receive an interrupt that the next copy clears. Restoring between copies
lets the second copy consume the same flag and demand another restoration.
Before each startup shutdown attempt, save and clear any pending flag.
Observe the flag after diagnostic startup too, since the last TTL restore
can receive a signal before executor inspection consumes it. Record checked
interruption from either shutdown callback even when only its type is
reported. A contended JDK queue lock can restore it after acquisition but before
entering its unlock guard. A throwing override there could strand the lock.
No flag snapshot can detect a signal that arrives and is consumed entirely
inside an application callback. Thread overrides must still support the
JDK's own locking protocol for concurrent interrupts. Record interruptions
consumed by the wait and restore the flag once on exit, including when a
context copy consumed the entry flag. If a custom thread refuses restoration,
the flag can stay clear. The refusal MUST NOT replace success, a startup
failure or a timeout. Guava's uninterruptible wait calls `interrupt()`
before returning its result, so a refusal there would hide that result.

Start one ten-second budget after constructing the timer thread and before
starting it. The builder requests only the remaining duration from the
timed wait on every retry. An interrupt that wins even the final zero-time
wait ends the wait with a timeout. The timer also checks the budget after
starting the worker.
A delayed builder can otherwise accept a late success. Thread scheduling
can delay timeout reporting, including a pause between sampling the
remaining time and entering the relative wait. Polling more often would
add wakeups without guaranteeing a return time.
That bound keeps an inheritance hook waiting on the builder from holding
the caller forever. It does not cover synchronous thread construction on
the caller. On startup failure, request shutdown of all owned services
and fail construction. Borrowed executors remain with their owners.
Successful startup cannot guarantee future thread creation. Per-task
TTL capture and the retry policy for accepted alarms stay independent.

Bind the factory to the checked thread group. On older JDKs a security
manager can select a different group for the default factory. Check
`modifyThread` before starting any owned service. Denial at rollback can
otherwise leave the idle timer running with no runtime to close it.
Applications must keep shutdown permissions available throughout the
runtime's lifetime. A preflight cannot guarantee future permission.

The timer runs a private `FutureTask` once before entering its queue loop.
There is no queued startup probe. Submitting one from the builder allowed
a TTL agent to invoke the builder's hooks on both workers. Clearing TTL
around submission still let an application restore hook delay the start
of the timed wait until after a late handoff. Even submitting an empty
task from the timer can initialize registered thread locals through
agent instrumentation. Prestart a worker directly instead. A synchronous
queue, unbounded growth and sixty-second idle retirement still apply
to every worker, including the first. Keep the TTL isolation marker on
the outer timer factory. A second agent wrapper can otherwise restore
the builder's thread locals after timing starts.

The factory controls thread creation. Registered thread-local hooks
and [extra capture by an agent](extension-and-wrapping.md) remain
application responsibilities. Hooks must return promptly and change
only their own slot. In particular, a registered local's `remove()`
can repopulate a different TTL after the library cleared it. Even
without an agent that value can reach the timer and action workers.

An agent can wrap scheduled attempts and worker submissions. Replaying
a registered local on the timer can call its `initialValue()` before
the attempt starts. Blocking there stalls all alarms. A marker alone
cannot exclude a runnable from TTL 2.14.5 instrumentation. Its idempotent
wrapper expects a marked runnable to be a concrete `TtlRunnable`, whose
replay can itself invoke those hooks. Keep application initialization
out of thread-local hooks. The runtime does not alter the application's
agent configuration or global registrations.

Return any failure as the probe result. Exceptional completion formats the cause on the waiting
thread, where an application message hook could prevent rollback.

On timeout cancel the probe without interrupting the timer. Interrupting a thread blocked in a
channel read can run the application's blocking close on the builder.
An inheritance hook already running on the timer can outlive the failed
build until the application releases it.

**Timer queue access.** Installing the retry handle and removing it
are uninterruptible operations. Save and clear a pending interrupt before
entering either operation and attempt restoration on exit, including
failure. A prestarted timer can contend even with the first enqueue.
The JDK can try to restore interruption while holding the delayed queue
lock, before its unlock guard starts. A thread that refuses restoration
there can strand all subsequent users. Protect removal too, including
inline cancellation from a handoff that won before publication. A refusal
outside the locks leaves the queue outcome intact but may lose the flag.
Under the TTL agent, create the reusable `TtlRunnable` before the final
flag transfer. The agent's idempotent wrapping accepts that capture as is.
Leaving capture inside the instrumented scheduler allows a callback to
reintroduce the flag before enqueue. Without the agent, keep the plain
attempt and do not capture request context.
This handoff covers pending signals. It cannot repair a thread override
that breaks JDK locking when a new interrupt arrives during acquisition.

**Dispatch after expiry.** The runtime MUST dispatch timeout actions off the
timer thread. If submission or worker startup fails before handoff, the timer
MUST retry while the alarm is still needed. This includes a failure to copy
inherited context or create a native thread. The checkpoint confirms its
path only. A losing fail-fast join cannot safely interrupt siblings before
the abort pass, so neither can replace the missing handoff.

The runtime keeps one timer entry with a fixed delay of 100 ms between failed
attempts. Retry does not reset the deadline. Acceptance or cancellation of the
handle MUST stop retries. Acceptance ends the dispatcher's responsibility,
even when the worker blocks or the callback throws. The dispatcher MUST NOT
replay the callback. It offers one best-effort warning on the first failure.
Persistent inability to start a worker can delay delivery indefinitely.

Failed installation must leave the next binder free to install an alarm.
Allocate the alarm before publishing the change in progress. If the timer
has already returned a handle when setup fails, cancel that entry immediately.
Otherwise a failed admission can keep the timer alive until a distant cutoff.

The timer serializes attempts and keeps accepted entries eligible after
shutdown. Scheduling a fresh entry on failure could lose the retry after
the owner closed. Sleeping on the timer thread would delay unrelated alarms.
The handle reports one handoff and cancels the underlying entry even when a
zero-delay handoff finishes before the scheduling call returns.

A blocked callback or [diagnostic handler](task-group-api-and-options.md#logging) MUST NOT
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
  arm the deadline. Recompute the delay on the original clock after rejection.
  Reusing the first delay would add the rejection time to the inherited budget.
  At zero, confirm expiry without asking another scheduler to fire.
- Shutdown MUST preserve a timer already accepted for a scope on a different
  runtime. The clock owner's timer drains accepted entries, even after the
  owner's action pool stops accepting work. If that pool rejects an accepted
  alarm, dispatch it on a daemon worker from the same thread factory.
  A failed start on this path MUST retain the same retry obligation.
  Running it inline could block the remaining alarms. Keeping the owner's
  action pool open for a foreign deadline would couple shutdown to that deadline.
  This exception applies only to delivery. New schedules on the closed runtime
  still fail and use the fallback above.
- Binding an already terminal token MUST arm no timer. A cancellation committed before
  bind still reaches the new work via the [Guava bridge](#setfuture-cancel-bridge).
  The bridge covers the business outcome. If cancellation missed the work
  reference, the binder MUST also cancel the pending submission once the listener
  pass is over. Waiting for the canceller to mark delivery finished can strand
  an `AWAIT_ALL` submission when both sides have already made their last check.
  If attaching the already cancelled bridge throws, the binder MUST still
  drain the work and preserve that original failure.
  Skipping timer registration avoids touching a scheduler that may have closed
  with its owning runtime.
  Cancellation can race scheduling as the runtime closes. When both schedulers
  reject, absorb rejection if cancellation already covers the work. Otherwise
  bind MUST propagate the rejection for a running token. Silently dropping a
  deadline would strand waiters.
- MUST: a cleanup budget derived from a deadline (the closeGrace default) derives its relative
  budget inside the token's own clock domain, then spends that budget as a real bounded wait.
  Use the token's remaining time. Repeating the subtraction from the raw cutoff
  would revive a confirmed deadline across signed wrap.
  Never cross-subtract the token's deadline with `System.nanoTime()`: inside a manual clock
  domain that reads 0 and would silently shrink the cleanup wait into a single check.
- Nested ParRuntimes: `MultiTaskContext.resolve` inherits the parent token's clock and
  scheduler when a cancellation parent exists; only a root submission takes the local runtime's
  pair — cross-runtime nesting does not mix domains. An empty nested group's token has no
  parent link, but its clock and scheduler still come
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
- A cancelling transition MUST sever the source's reference to the execution immediately.
  On `COMPLETED` the link MUST be severed when the last bound work settles. An ordinary batch's
  final refill may still be inside `execute()` at business completion. Until submission settles,
  the source can still cancel the submission signal without changing any result. Earlier
  detachment would leave a disconnected caller waiting for the deadline.
  Once cleared, the indirect action MUST NOT retain the execution token,
  running futures or results. MUST NOT use `WeakReference` in place of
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
The request input came from `proposal:P0001`. The [interruption rule](#every-framework-cancellation-interrupts)
also applies to adopted members. There is no public member handle to select a different
interruption policy.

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

Each token MUST keep its first transition out of `RUNNING`. A parent's decision
takes effect in a child when the child commits `PROPAGATED_CANCELLED`. Until
then the child can complete, reach quorum or independently commit `FAIL_FAST`.
After acceptance, later events cannot displace the recorded origin. The
[request link](#explicit-request-cancellation-inputs) follows the lifetime of
the work it can still cancel. `COMPLETED` propagates no cancellation.

**Path confirmation.** A thread observing expiry or pending cancellation MUST
confirm the current path before the framework lets task code respond. Apply
existing decisions in parent-to-child order. For shared expiry, begin with the
outermost still-running scope on that path sharing the deadline, then propagate
to the descendants. Even if a nested registration receives the timer first, it
cannot claim an independent timeout ahead of that scope. A [shorter member
deadline](task-group-cancellation.md#group-deadline) also requires confirmation
by the group. The order lets the enclosing scope recognize a cancellation
acknowledgement before it can trigger fail-fast.

A [checkpoint](interruption-contract.md#checkpoint-waits) can fill in missing
decisions on its path without waiting for another thread. It MUST NOT run
existing aborts, walk sibling branches or submit a broadcast. The timer remains
responsible for expiry delivery even when a checkpoint observed expiry first.
Other cancellation sources retain their own delivery responsibility.

**Structured close.** A checkpoint can leave a local timeout or a propagated
cancellation pending while the alarm is delayed. The internal group or batch
closing that scope MUST attempt delivery on its own branch before applying
the execution-exit budget, even when the budget is zero. This preserves the
committed reason and lets the remaining branches receive the alarm later.
The [group close rules](task-group-cancellation.md#close-and-execution-exit)
also apply to the group's cancel-only entry. A losing member callback still
leaves delivery to the winner. Letting every losing cancellation attempt
take over could interrupt siblings from inside a settling callback.

**Admission failure.** Rollback can remove the final timer after a checkpoint
has committed a timeout. Before retiring the registration or cancelling prepared
futures individually, rollback MUST claim any still-pending delivery for that
path. This includes a shared timeout, a tighter member's own timeout and
a request that has committed without starting its listener pass. Handling only
propagated cancellation would skip the member's live aborts. A competing
publisher that resumes later cannot claim the same delivery again.

A broadcaster can already own delivery and pause inside one abort. Before
retiring timers or independently interrupting workers, rollback MUST visit the
cancelled branches and attempt still-armed aborts whose registration completed
before that pass. Otherwise a second worker can exit and disarm its resource
before the broadcaster reaches it.
Reuse the per-registration claim. Rollback MUST NOT repeat a claimed abort,
replay ordinary state listeners or send a wait-window interrupt on this pass.
The broadcaster keeps ownership of those notifications. Waiting for it to
return would hold startup cleanup behind an arbitrary callback and delay
retirement of a tighter member timer.

**Delivery.** Each propagating thread MUST first publish all decisions for
the branches it covers. Before notifying wait windows and other listeners it
MUST attempt the still-armed resource aborts whose registration completed
before its abort pass began. A [concurrent registration](interruption-contract.md#checkpoint-waits)
can observe the interrupt first and claim its hook on the registering thread.
A wait window can interrupt a worker shared with a nested inline task.
Only after notification may the broadcaster request
cancellation of the affected futures with interruption.
Include queued work that may never reach a checkpoint. A blocking abort can
delay another abort and future cancellation on that thread. It cannot delay
publication on another branch of the same traversal. Siblings have no fixed
order. A child that committed its own timeout or request MUST remain reachable
from a live enclosing cancellation through listener notification. Detaching at
publication or on claiming delivery could hide a resource while its publisher
is paused. An enclosing broadcaster may claim a pending child notification
without replacing the child's decision. The same rule governs claiming a
child and cancelling its binding. Both belong to the broadcaster for
`PROPAGATED_CANCELLED`, `TIMEOUT` and `CANCELLED`. A join deciding
`FAIL_FAST` or `QUORUM_REACHED` retains its own drain. The abort pass visits
all interrupting decisions, including those joins, without claiming notification.
When another thread owns notification, help only the individually claimed
aborts. Never repeat an ordinary listener or wait for a claimed callback to
return. Waiting could block cancellation behind an arbitrary callback.

When one cancellation handle throws an `Error` or checked exception, the
delivering thread MUST still attempt the other handle, a completed child's
pending submission, every remaining branch and the final check for releasing
a settled registration. A deciding join MUST drain its own work even after
a descendant refuses interruption. A deciding race MUST publish before
that drain, including on the error path.

The delivering thread MUST preserve the first escaping failure by identity
and rethrow it after these attempts, including pending submissions on expiry.
This rule spans a completed child's handoff and any deciding callback invoked
inline by cancellation of the business bridge. A competing decision on a
different thread MUST report its own failures. Independent branches can fail
for different reasons. Encounter order determines which failure escapes.

The broadcast MUST handle exceptions only by reference and type through
its final return or throw. Request [separate diagnostics](task-group-api-and-options.md#logging)
for later failures. The application retains exclusive control over reads
and writes of the suppressed list. This lets an application hold an
exception's monitor while waiting for cancellation to finish and keeps
each scope's failures independent when several scopes reuse one exception.

The [listener dispatch rules](task-group-api-and-options.md#logging) cover
alarm retirement, task reports and derived futures. A listener rejection
during cancellation of its task counts toward that cancellation's recovery.
A registration on an already settled task belongs to the registering caller,
even when that caller is cancelling a sibling.

A group and a member with a tighter deadline both bind the member's
future. If the group wins a competing cancellation after the member has
committed `TIMEOUT`, the group MUST include that member in its listener pass.
The member keeps its timeout and the group keeps its own cause. Its shorter
timer cannot start a competing delivery through the same future.

A concurrent [new registration](interruption-contract.md#checkpoint-waits)
can respond once its own path is confirmed.

The delivery path MUST check for unfinished work separately from the decision.
Seeing `EXPIRED` or `PROPAGATED_CANCELLED` does not prove that anyone notified
descendants or cancelled their futures. A broadcast must continue through
decisions already confirmed by checkpoints, without repeating a delivered
callback or overwriting a competing decision.

- For ordinary joins, fail-fast's `onFailure` still requests cancellation if
  it loses the transition. It MUST leave cancellation to the broadcaster until
  the listener pass finishes. Earlier interruption can let a task exit and
  disarm an abort before notification reaches it. The timer MUST reach a pending submission
  signal even if `COMPLETED` won, including under `AWAIT_ALL`. An explicit
  cancellation, a request signal and a cancelling parent MUST also reach that
  submission. A completed child remains linked for this purpose until the
  handoff settles. The parent cancels only the remaining submission after its
  listener pass. It MUST NOT notify the completed child again, replace its
  results or propagate through it to independently running descendants.
- [Race binding](batch-race.md#mechanism) leaves delivery to the deciding
  thread when the timer loses to quorum or a deciding miss. The timer MUST
  still deliver an expiry first confirmed on a checkpoint path.

## 8. Parent and child lifetime <a id="parent-listener-release"></a>

A parent registers its children directly. A child joining during cancellation
MUST either be covered by propagation or observe the decision during registration.
It keeps its cancellation parent for [origin lookup](task-group-cancellation.md#outcome-attribution-mapping)
and its [deadline](#deadline-clock-domain) for late nesting.

The parent MUST retain children strongly while it owes them delivery and release
them once that responsibility ends. A weak reference could drop active work.
Attaching a listener per child to the parent's `futureToken` would accumulate
entries for completed calls and tie propagation to Guava listener order. Direct
registration lets the parent release completed children and separate state
publication from actions. The [Guava bridge](#setfuture-cancel-bridge) still
connects cancellation to each token's own business outcome.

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
