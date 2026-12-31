# Interruption Contract

> This document is the authoritative full text of the rules for handling the interrupt flag and
> `InterruptedException`: the general rule and P1–P4 (§1), the core design (§2), the per-role
> rules (§3). §5 is the JDK/Guava background the rules rely on,
> and §6 is the historical lessons. `core/AGENTS.md` holds only the summary; on conflict this
> document wins.

## 1. Principles

### 1.1 The general rule

**When a layer hands a thread back to the layer above, the interrupt flag must not be lower than
when it received the thread; an interruption it observed but did not consume must be handed back
up (propagate `InterruptedException` or restore the flag). Only a boundary that owns the
corresponding lifecycle may consume an interruption.**

This library deliberately violates the rule in exactly one place: borrowed-thread isolation in
the execution future (§2.3). That is an accepted lossy exception, not a pattern to generalize.

### 1.2 The three owners <a id="three-owners"></a>

Every interruption question can start with "whose decision is this":

| Decision | Owner | Basis |
|---|---|---|
| Whether to cancel and why (attribution) | The scope's `CancellationToken` | Only the token's first-wins commit can answer who won; the interrupt flag carries no source (§5.2) |
| How to respond to cancellation and interruption while running | The task code | The library only issues a cooperative request; it cannot force arbitrary code to stop (§5.1) |
| Policy for a thread's interrupt flag | The thread owner, and the execution boundaries it delegates through interface contracts | An ordinary library method must not decide the meaning of interruption on the caller's behalf (P2) |

**Task code** is the code the user gives `Par` or `TaskGroup` to run. It owns the response
to interruption during that execution. The [completion layers](task-termination-and-scope.md#completion-layers)
define what its exit establishes (`proposal:P0035`).

### 1.3 The four principles

**P1. Middle layers do not drop signals.** A middle layer with no consuming duty that catches
`InterruptedException` chooses one of: rethrow it; restore the flag
(`Thread.currentThread().interrupt()`); translate it into a domain exception carrying the
original cause **and** restore the flag. A wait that is explicitly uninterruptible may record the
interruption and restore at the end (§3.3); not every catch must restore immediately. An empty
`catch`, or logging and continuing ordinary business operations, loses the notification.

**P2. Policy belongs to the owner with the explicit duty.** The thread owner — and the execution
boundaries it delegates through interface contracts — decides how to respond; authority does not
follow from "who called the thread constructor" alone. An executor may manage task switching and
shutdown policy for its own workers; task code may respond to cancellation; an ordinary library
method must not decide the meaning of interruption on the caller's behalf. The library's
interruptible blocking methods propagate `InterruptedException`; they must not silently turn it
into a boolean answer. An uninterruptible interface must declare its policy and its restore
point.

**P3. Clearing the flag needs a contractual basis.** Clearing is only for explicit signal handoff
or consuming duties: handing over `InterruptedException` per a blocking interface's contract,
recording and later restoring per an uninterruptible interface's contract, or consumption by a
boundary that owns the corresponding lifecycle. In every other case, read without clearing — use
`isInterrupted()`, not `interrupted()`. The library's one accepted lossy task-boundary isolation
and its limits are listed separately in §2.3; it does not grant other wrappers permission to
clear arbitrary new interruptions.

**P4. Do not turn interruption into failure in "read-only" methods.** Methods that report state
(`termination()`, `failure()`, the various `isXxx`) must not change their answer or throw merely
because the calling thread happens to carry the interrupt flag. The reason is in §5.3: these
methods are called precisely, and often, from cleanup paths, where the flag is inevitably set.

## 2. Core design

### 2.1 Cancellation is the semantics; interruption is the mechanism <a id="cancellation-is-the-semantics"></a>

`Thread.interrupt()` is a cooperative request (§5.1). Delivery can wake blocked code, but
a [committed cancellation](cancellation-propagation.md#token-commit), future settlement,
interrupt delivery and [execution exit](task-termination-and-scope.md#completion-layers)
are distinct events. The flag cannot establish
[why a task terminated](task-group-cancellation.md#outcome-attribution-mapping).

### 2.2 Caller interruption is not a cancellation signal <a id="caller-interruption" data-invariant></a>

Synchronous batch and group calls wait uninterruptibly for results and during
[bounded cleanup](synchronous-scope-exit.md#decision-and-boundaries), then restore the flag.
An interruption present on entry or received while waiting MUST NOT cancel work, change
a result, or skip or reset the cleanup budget. Deadlines, fail-fast, ancestor cancellation,
`cancelOn`
request sources, and task-code rules remain in force. Reading completed results and
`ImmediateResult.asFuture()` does not consume the flag. `ParRuntime.awaitQuiescence` still
propagates `InterruptedException`.

**The library holds the calling thread's interrupt flag in custody; it does not interpret it.
Handling it is the caller's responsibility.** Obligations on the user side:

1. After return, the caller handles the flag under its own thread policy — for example, check
   `Thread.currentThread().isInterrupted()` and stop further work. The library guarantees the
   flag is still set at return; it does not guarantee any response on the caller's behalf.
2. To let an external event cancel executions, wire the canceller explicitly into a `cancelOn`
   request source (an outer `Future.cancel`, a request disconnect, a container timeout).
   Merely interrupting the calling thread does not end executions early; work continues to
   completion, fail-fast, or deadline.
3. When the calling thread already carries the interrupt flag, execution proceeds as usual; if
   that interruption means "stop", the caller should check for it before entering execution.

Rationale:

- **Interruption is not attributable.** The flag carries no source (§5.2). If it were treated as
  cancellation, a stale flag unrelated to this execution would cancel the whole scope, and the
  library could not distinguish it from a genuine cancellation request.
- **Cancellation already has an explicit entry.** `cancelOn` carries a named source, participates
  in first-wins attribution, and has definite registration and severing rules
  ([cancellation propagation contract](cancellation-propagation.md#explicit-request-cancellation-inputs)). Turning interruption
  into a second implicit source would create two entry points.
- **Thread policy belongs to the owner (P2).** A synchronous entry point executes on the caller's
  thread and does not own that thread; translating the owner's signal into the library's own
  cancellation semantics would decide the meaning of interruption on the owner's behalf.
- **Synchronous entry points declare no checked exception.** Callers use `runAll` and
  `raceK` in lambdas and nested executions. Declaring `InterruptedException` would force
  every call site to handle a signal this library does not intend to interpret.

Accepted cost: interrupting the calling thread cannot end executions early — unlike JDK 25
`StructuredTaskScope`, where `join()` exits when the owner is interrupted and `close()` then
cancels the scope. This library requires the caller to rewrite such external cancellation as
`cancelOn`.

Rejected alternative: **caller interruption cancels the scope** (commit the token as `CANCELLED`
when the flag is set on entry or the wait is interrupted, keep waiting uninterruptibly, and
restore the flag). Rejected for the reasons above: it makes an unattributable signal a second
implicit cancellation source, and a stale flag would silently turn an entire batch of work into
cancelled results.

### 2.3 Borrowed-thread isolation: the only lossy exception <a id="borrowed-thread-isolation"></a>

The direct executor, `CallerRunsPolicy`, and custom rejection handlers may borrow the caller's or
a completion-callback thread, so task cancellation shares one flag with the thread owner's
external interruptions. A single flag cannot satisfy all three goals at once:

1. Keep inline execution, letting the task use the borrowed thread;
2. Use thread interruption to rescue a blocked inline execution, and isolate the task
   cancellation flag it leaves behind;
3. Fully preserve new external interruptions delivered to the thread owner during the same
   period.

`ExecutionPhaseHintFuture.run()` saves and clears the flag on entry, and restores the entry
boolean state when the execution exits and the interrupt-delivery handshake has finished. This
covers caller threads, refill completion threads, and threads borrowed by rejection handlers, and
also applies on the pooled path. When the entry state is false, exit clears flags left during
the period, including new external interruptions. When the entry state is true, exit re-sets the
flag. The restore MUST happen after the body has exited, never mid-body, so a cancellation
interrupt still reaches the body it was meant for; the isolation lives only in the future's run
method and MUST NOT be reimplemented at submission sites, which would miss the thread a user's
rejection handler borrows. The user-visible limits are in the [user guide](../docs/en/user-guide.md#interruption-and-cleanup).

**Restoring the entry state is not saving the interruption.** It differs from §3.3's "re-set the
flag once an interruption has been observed": the former must not become the default pattern for
ordinary library functions, and interruption must not be treated as an ordinary ThreadLocal
context restored stack-wise. The pooled path also cannot assume this operation is a no-op: an
entry interruption an executor sets in `beforeExecute` is temporarily hidden, and the execution
does not see it.

Keeping every new interrupt would leak task cancellation into caller code.
Reconsider this trade-off if a flag can identify its origin or execution no
longer borrows threads. Changes to flag handling or inline support require an
execution policy decision here and an update to the user-visible limits.
See also INV-3 in the
[extension and wrapping contract](extension-and-wrapping.md).

### 2.4 Cancel-interrupt delivery stays within bounds <a id="cancel-interrupt-delivery" data-invariant></a>

- The cancelling side MUST publish that interrupt delivery is in progress before reading the
  runner, and MUST publish the end of delivery in `finally`, including paths where
  `Thread.interrupt()` throws.
- The executing side MUST revoke the runner first, then wait for any registered delivery to
  finish; the wait MUST complete before the entry interrupt flag is restored and before
  returning from `run()`, and MUST NOT exit early because of a cancellation interruption.
- A cancellation interruption MUST NOT be delivered to a later task reusing the same thread.
  Merely clearing the runner, rechecking the runner, or clearing the interrupt flag between
  tasks cannot substitute for the delivery handshake.
- The delivery handshake MUST record "this future's cancellation interruption has been delivered
  to this run": the record is written to the future's own volatile marker only when a non-null
  runner was read, and only after `Thread.interrupt()` returns normally, before the end of
  delivery is published. A refused delivery (`Thread.interrupt()` throws) MUST NOT write it.
  The runner MUST classify a late failure only after its exit cleanup and the wait for any
  registered delivery, and before it restores the entry interrupt flag; it MUST NOT wait for
  delivery before that cleanup, because a custom `Thread.interrupt()` may itself wait for it.
  A later task reusing the same thread MUST NOT read this marker. It only decides the
  log level of late failures ([synchronous exit contract](synchronous-scope-exit.md#interruption-and-bounded-cleanup)) and
  MUST NOT participate in results or attribution. `proposal:P0034`

The [runner proof](runner-interrupt-delivery.md#protocol-and-proof) covers volatile ordering
and detection of the interrupt. The handshake waits only for delivery. User code can ignore
the request, and execution exit can precede thread handoff.

Separate delivery failure from the receiver responding to interruption: when thread A's call to
`B.interrupt()` throws `SecurityException`, the exception happens on A; it is not B's blocking
operation throwing `InterruptedException`, and restoring the flag on A cannot fabricate one.
Java 8 access checks or custom threads can produce such delivery exceptions.

Delivery, handshake completion, future completion notification, and execution exit are
independent responsibilities. Releasing the delivery marker in `finally` alone does not prove
that the future's listeners, attribution, and runtime accounting continue to run; failure paths
must also check these follow-up steps. OpenJDK `FutureTask.cancel` runs `finishCompletion` in an
outer `finally` — a reference for completion notification being independent of delivery success.
§3.3's uninterruptible waits cannot compensate for a lost completion notification.

A refused interrupt MUST allow the task's settlement listeners to run. Guava
calls the interrupt hook before those listeners. Letting the refusal escape
there can leave a batch waiting for attribution even after the worker exits.
The winning cancellation call defers the refusal through completion, then
rethrows it with any later escaping cleanup failure suppressed. A repeated
cancellation MUST NOT consume that failure or deliver the interrupt again.
This includes a checked exception thrown by a custom worker through a JVM
method that declares none. Preserve its identity and type across the deferred
rethrow. Wrapping it would change the failure observed by the caller.

A task MUST report its refusal and any later escaping failure from its own
settlement as one failure, even when a scope initiated the cancellation.
For example, if the worker throws `SecurityException` and a direct settlement
listener throws `AssertionError`, the task reports the original
`SecurityException` with the error suppressed. A [scope
broadcast](cancellation-propagation.md#token-commit) logs that runtime
exception. The error stays with it and does not escape separately.

The scope MUST NOT promote suppressed exceptions into separate refusals.
A worker can supply exceptions that already carry suppressed failures.
Walking that list could report unrelated errors as cancellation failures.
Reporting the listener error independently would require carrying its origin
through the task and the aggregate. Keeping one failure per task preserves
the direct cancellation result without that extra state.

### 2.5 Checkpoints are deadline-aware and wake through their own window <a id="checkpoint-waits"></a>

Task code can observe cancellation without handling interruption through
`Checkpoints.checkpoint()`, blocking adapters and `onCancellation` aborts.

On task entry, checkpoints, blocking adapters and abort registration,
resolve [pending cancellation on this path](cancellation-propagation.md#token-commit)
before responding. A thread can confirm inherited cancellation or expiry while
the timer or another propagating thread is delayed. Only the current path is
needed. Leave existing hooks and other branches to the original propagation.

Blocking adapters inside a scoped task with a finite deadline follow these rules.

- An adapter MUST NOT wait past the scope's deadline. It MUST read that deadline on the token's
  [own clock](cancellation-propagation.md#deadline-clock-domain) independently of timer delivery.
- An adapter without a timeout, and `checkSleep`, MUST wait at most the remaining deadline. When
  the deadline passes first, they MUST confirm the timeout on this path and throw the
  cancellation acknowledgement. They have no result that can say "gave up".
- An adapter with a timeout MUST wait at most `min(timeout, remaining deadline)` and then return
  its ordinary timeout result (`false`, `TimeoutException`, or a still-alive thread for
  `checkJoin`) whichever term was shorter. When the deadline wins it MUST confirm the timeout
  before returning, so the reason stays `DEADLINE_EXCEEDED` and the next checkpoint throws. It
  MUST NOT throw a cancellation for reaching the deadline: its type already says "gave up". An
  interrupt that arrives because the deadline expired is reported the same way, with the flag
  restored. This holds only when the deadline is the scope's recorded cancellation (`TIMEOUT`,
  or a propagated cancellation that originated in one): when another source committed first, the
  adapter MUST throw that cancellation even if the deadline has also passed since.
  On an unsuccessful wait, check for a committed cancellation even when the
  caller's shorter limit ran out. A resource abort can delay the window
  interrupt until after the JDK wait has returned. A shorter member's timeout
  can cancel the group while the waiting member still has time left. In that
  case an unsuccessful adapter, including `checkSleep`, MUST throw the
  cancellation acknowledgement. A timed adapter can report the scope's
  deadline as an ordinary timeout only once its own effective deadline has
  elapsed.
- The backstop MUST preserve earlier decisions along the path. A child that
  already committed its own `TIMEOUT` keeps it and passes it to its descendants,
  even if a farther ancestor committed something else earlier.
- A zero scope budget sampled to bound a JDK wait MUST remain expired if the
  ticker wraps before that wait returns. The adapter can still return an
  acquired value. An unsuccessful zero-duration wait MUST NOT retry with a
  positive or unbounded budget. A zero caller timeout alone does not expire
  the scope.
- When a timed JDK wait returns before the token's clock reaches the deadline (a token on another
  clock), the adapter MUST wait again for the time still left. Only an expired deadline on the
  token's clock counts.
- The entry check is unchanged: an already-cancelled or already-expired scope throws before any
  wait. Without a deadline, and outside a scoped task, an adapter behaves as the JDK call.

Wake (any other cancellation source):

- While an adapter waits inside a scoped task, it MUST hold an interrupt window registered on the
  execution's token. A cancellation that commits while the window is open interrupts the
  adapter's thread through the window only.
- The window MUST be opened before the adapter re-reads the token, and a token found committed at
  that read MUST make the adapter throw without waiting.
- An interrupt sent through a window MUST land on the adapter's thread before the adapter call
  returns: the canceller publishes `INTERRUPTING` before `Thread.interrupt()` and `INTERRUPTED` in
  `finally`, and the adapter's exit waits out `INTERRUPTING`. A window interrupt MUST NOT reach
  code after the adapter or a later task on the same thread.
- If the awaited event completes while a window interrupt is in flight, the adapter MUST return
  its result: it has already taken the element or acquired the permit or lock, and throwing would
  lose it. The interrupt still lands before the return, and the next checkpoint throws.
- Translation after waking MUST go through the single policy point (§3.1). The engine's own
  cancellation interrupt (§2.4) is unchanged; one cancellation can therefore wake an adapter
  through both, and the user sees one exception.

`Checkpoints.onCancellation(AutoCloseable)` shares the wait window's registration
machinery. Each hook MUST fire at most once, only for cancellation. Closing a
registration or exiting the execution disarms pending hooks. An already cancelled
or expired path triggers the new hook immediately on the registering thread after
path confirmation, and registration returns normally. Check the path before
publishing the hook so a delayed broadcaster cannot claim an immediate abort.
For a live path, publish the hook and check again to cover a concurrent decision.
When registration races delivery, only one thread may claim that hook. Resource
aborts have no relative order. Before notifying wait windows the broadcaster
MUST attempt every still-armed abort on the affected branches whose registration
returned before the abort pass began. This includes tasks running inline on
the same worker. A callback claimed by another thread may still be running.

Registration can publish a hook after the broadcaster scanned that execution.
An enclosing wait can then interrupt the worker before the registration
recheck fires the hook. The recheck MUST attempt an unclaimed hook if it
observes cancellation. It cannot guarantee that this attempt precedes the
interrupt. Waiting for a registering thread could stall the entire broadcast.
Log abort failures at `DEBUG` without changing results or skipping other hooks.

Record **abort start** for this execution before invoking the action. A socket
close can immediately unblock a read with a truncated value, before the abort
returns or future cancellation arrives. Apply [settlement rules](task-group-cancellation.md#outcome-attribution-mapping)
from that point even for an unrelated `Exception` or a genuine value, since the
framework cannot tell them apart from effects of the abort. Mere registration,
disarming or cancellation confirmation provides no such evidence.

Polling introduces wakeups and makes responsiveness depend on the slice size.
A timed adapter already has a timeout result. Throwing when the deadline was
shorter would add another exit path, and the next checkpoint already reports
cancellation. Removing the engine's cancellation interrupt remains a separate
decision.

Keep the abort hook synchronous for prompt delivery. `AutoCloseable` accepts
checked close failures. A parallel `Runnable` overload would make no-argument
lambdas ambiguous. Running the hook immediately for an already-cancelled
scope gives the same outcome as a racing commit.

## 3. Per-role rules <a id="per-role-rules"></a>

Interruption handling depends on the role and the interface contract; it cannot be judged by the
mere presence of `catch` or `finally`.

### 3.1 Task code (user code, inside a `Callable`) <a id="task-code-rules"></a>

| Situation | Action |
|---|---|
| Wants to respond to cancellation | Call `Checkpoints.checkpoint()`; use the `Checkpoints` wrappers for blocking operations (`checkSleep`, etc.); they are deadline-aware (§2.5) |
| Blocked in a call that ignores interruption (socket read, JDBC, synchronous HTTP) | Register `Checkpoints.onCancellation(resource)` around the call; the abort must leave the resource unusable (`close()`, OkHttp `Call.cancel()`) and must not block |
| Caught `InterruptedException` and wants to exit | Rethrow it (`call() throws Exception` allows this), or restore the flag and return |
| Must finish a definite wait or necessary cleanup after catching | Record the interruption; restore before completing or exiting exceptionally, sharing the original time budget (§3.3) |
| An ordinary middle layer with no duty to keep running | Propagate, or restore and exit; must not merely log and continue ordinary business operations |

Task code throwing `InterruptedException` is supported. The task supervision boundary records the
original exception into the future as the report of an execution failure; it does not require
mechanically restoring the worker flag for every task exception.
[Settle classification](task-group-cancellation.md#outcome-attribution-mapping)
determines whether the exception signals cancellation.

Every checkpoint in the library converges on a single private policy point inside `Checkpoints`
(restore the flag + translate with cause preserved into `LeanCancellationException`, and decide
whether to attach the library-origin marker). This single policy point is deliberate: one change
applies everywhere. **New checkpoints must reuse it** and must not implement their own
translation.

Checkpoint cancellation confirmations are marked by source and attributed by token:

- `Checkpoints` MUST throw a cancellation confirmation carrying the library-origin marker only
  when it reads a **committed** cancellation token after confirming the path.
  The marker MUST be
  attached by the library at construction time (the package-private final subclass
  `CheckpointCancellation`); user code MUST NOT be able to construct or subclass a marked
  instance.
- The interrupt-translation paths (a blocking adapter catching `InterruptedException`,
  `rawCheckpoint` observing the flag) MUST restore the flag first, then read the current token
  and apply the same deadline backstop: committed states carry the marker; uncommitted states
  MUST keep an unmarked `LeanCancellationException` (whose cause is the original interruption),
  and attribution stays `FAILED` with `USER_CODE_FAILURE`.
- The marker is only used for [late-failure logging](synchronous-scope-exit.md#interruption-and-bounded-cleanup)
  and MUST NOT participate in attribution. No new
  `TaskTermination` is added: whether the confirmation arrives before or after settlement
  depends on a race with the cascade, and a new name would split one cancellation into two
  terminations; the execution-exit fact is already expressed by `executionExitConfirmed()`.
- The public surface offers no entry that maps user exception types to cancellation (the removed
  `checkRunnable` / `checkSupplier`: with no committed token the result was still
  `FAILED` with `USER_CODE_FAILURE`, so the cancellation the method names promised did not hold), nor a
  name-checking `checkpoint(String, boolean)` or the duplicate `sleep(long)`.

Historical source: `proposal:P0034`.

### 3.2 The library's blocking methods

Except for the uninterruptible policy the synchronous exit already declares (§2.2), blocking
methods must declare `throws InterruptedException` (P2). The validation order is fixed: argument
validation → self-wait check → interruption check → state check; the Javadoc must state "the
flag is cleared per Java convention when this throws".

The interruption check precedes the state check, **including the fast path where the state
already holds**: calling `awaitQuiescence(Duration.ZERO)` on an already-quiescent runtime with
the calling thread's flag set must throw `InterruptedException`. Do not copy the JDK
`FutureTask.get()` shortcut of "already done, so skip the interruption check" (§5.3 — that is
the behavior of a state-query method; this library reserves it for the read-only methods P4
covers and does not extend it to blocking methods). A blocking method MUST NOT turn an interrupted caller
into a boolean answer.

### 3.3 Deferred restore: saving an observed interruption

Explicitly uninterruptible waits use "catch, record, keep waiting, restore at the end". The
following is the core pattern of Guava's `Uninterruptibles.getUninterruptibly`:

```java
boolean interrupted = false;
try {
    for (;;) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            interrupted = true;
        }
    }
} finally {
    if (interrupted) {
        Thread.currentThread().interrupt();
    }
}
```

It temporarily assumes the completion-wait duty and hands any observed interruption back up on
exit. The `finally` has no flag-clearing `else`, so it never actively erases another
interruption set before exit; normal return and exceptional exit both pass through the restore.
If the flag were restored immediately after the catch, retrying a blocking operation that checks
the flag could throw immediately again and again, forming a busy loop.

This pattern is only for declared uninterruptible operations or necessary cleanup — not for
arbitrary business retries. Timed waits and cleanup must share the original budget across
interruptions; each attempt must not get a full timeout. This library prefers reusing Guava's
implementation; restoring the flag itself does not prove the work succeeded, nor can it make a
never-completing future make progress.

### 3.4 The library's state-query methods (read-only) <a id="state-query-methods"></a>

P4 applies. Three hard requirements:

1. Read completed futures with `Futures.getDone`, **not `get()`** (§5.3).
2. Do not change the return value because of the interrupt flag.
3. Return with the flag as it was on entry.

Reading the cause of a completed failure follows the same rule as result freezing at the
synchronous exit: MUST use a high-level read that does not consume interruption, MUST return the
original business cause and the existing settle attribution while preserving the caller flag,
including with a zero cleanup budget. Do not clear the flag to accommodate a getter, do not add
another classification carrier, and do not override the batch's settle pin.
Historical source: `proposal:P0014`.

### 3.5 The executor boundary (the easiest layer to miss)

Thread policy between tasks belongs to the executor owner, not to a generic future wrapper.
`FutureTask` does not itself clear flags left by a task (§5.2); `ThreadPoolExecutor.runWorker`
handles both the flag and the shutdown state when switching tasks:

```java
// If pool is stopping, ensure thread is interrupted;
// if not, ensure thread is not interrupted.  This
// requires a recheck in second case to deal with
// shutdownNow race while clearing interrupt
if ((runStateAtLeast(ctl.get(), STOP) ||
     (Thread.interrupted() && runStateAtLeast(ctl.get(), STOP))) &&
    !wt.isInterrupted())
    wt.interrupt();
```

This is not unconditional clearing: a pool entering `STOP` must stay interrupted, and the check
must also guard against the `shutdownNow` race. `beforeExecute` can also set an interruption
after this check. A generic task wrapper neither owns the pool's lifecycle nor can treat every
entry flag as residue from the previous task, so it cannot claim its unconditional clearing is
equivalent to `runWorker`. One fresh thread per task avoids reuse pollution but does not remove
that thread's own interruption-handling duties. Task-boundary policy on borrowed threads is in
§2.3.

## 5. Background: the counterintuitive properties of interruption

If interruption conventions are scattered across mechanism documents, the same problem gets
handled differently in different places. Historical lesson (§6): one interruption-hygiene
miss on the inline path once let only 3 of a 12-element batch execute while the other 9 were
silently abandoned — and the trigger was nothing more than "the task code did textbook-correct
interruption handling". The root cause is that **interruption is the easiest primitive to get
wrong in Java concurrency**: it has the three counterintuitive properties below, and the JDK
itself has stumbled over them.

### 5.1 Interruption is a request, not a command

`Thread.interrupt()` does not forcibly stop a thread. It issues a cooperative request; the
response depends on the operation in progress, and user code may not respond at all. Hence §2.1:
cancellation is the semantics, interruption is the mechanism, and the two must not be conflated.

### 5.2 Interruption is not attributable — a pit the JDK itself fell into

`FutureTask` contains an extremely rare piece of "deliberately unwritten code" (commented out in
the source, with a comment explaining why):

```java
// We want to clear any interrupt we may have received from
// cancel(true).  However, it is permissible to use interrupts
// as an independent mechanism for a task to communicate with
// its caller, and there is no way to clear only the
// cancellation interrupt.
//
// Thread.interrupted();
```

The authors wanted to clear the interrupt delivered by `cancel(true)` but **could not**: the
interrupt flag carries no source information. Clearing it might also clear another interrupt the
task uses as its own means of communication. Multiple deliveries also merge into one flag, so it
cannot count; even if the framework records that it delivered an interruption, it cannot prove
no external delivery happened at the same time.

This is the single most important basis of this document: **you cannot tell who set an interrupt
flag or why.** Clearing therefore requires an explicit handling duty and contract (P3); handling
authority cannot be inferred from the flag itself. By the same token, the library does not
interpret the caller's interrupt flag as cancellation (§2.2).

The same class shows another price paid for this — the `INTERRUPTING`/`INTERRUPTED` pair of
states. `cancel(true)` first CASes to `INTERRUPTING`, then calls `t.interrupt()`, and only then
sets `INTERRUPTED`; and `run()` spin-waits for this intermediate state to disappear before
finishing:

```java
if (s == INTERRUPTING)
    while (state == INTERRUPTING)
        Thread.yield(); // wait out pending interrupt
```

The purpose is to guarantee that `cancel(true)`'s interrupt can only land inside the window
where the task is **actually running**, and never arrives late onto the next task. In other
words: to keep interruption from crossing task boundaries, the JDK deliberately introduced a
state and a spin wait. **Cross-task interrupt leakage is a problem the JDK considered worth
these costs to prevent** (this library's counterpart protocol is in §2.4; the practical lesson
is in §6).

### 5.3 The flag–exception relationship is defined by each operation's contract

| Operation | Behavior in response to interruption |
|---|---|
| `sleep`, `wait`, `join`, and common interruptible blocking operations | Throw `InterruptedException` and clear the flag per their contracts |
| `Thread.interrupted()` | Reads and clears the current thread's flag |
| `Thread.isInterrupted()` | Read-only; does not clear the flag |
| `LockSupport.park` | May return because of interruption without throwing `InterruptedException` or clearing the flag; may also return for other reasons |
| Waiting to enter `synchronized` | Interruption does not cancel monitor acquisition |
| I/O blocked on an `InterruptibleChannel` | Closes the channel, sets the flag, and throws `ClosedByInterruptException` |

"Exception thrown" and "flag is true" are not mutually exclusive states: the catcher may restore
the flag, another thread may interrupt again, and the user can construct an
`InterruptedException` directly. Neither the current flag nor the interruption's source can be
reverse-inferred from the exception type alone.

After an interruptible blocking operation clears the flag, the exception assumes the duty of
carrying that interruption; a catcher with no consuming duty that neither propagates nor records
and restores loses the notification. The preconditions for deferred restore are in §3.3.

**The JDK–Guava disagreement on "already-completed futures"** directly shaped the rule in §3.4.

JDK `FutureTask.get()` checks state first and skips the interruption check when already done:
only an incomplete future enters `awaitDone`, where the interruption check happens. `awaitDone`
also carries an explicit design principle:

```java
else if (s == COMPLETING)
    // We may have already promised (via isDone) that we are done
    // so never return empty-handed or throw InterruptedException
    Thread.yield();
```

This is `FutureTask`'s implementation choice for completion states, not a universal rule every
`Future` implementation follows.

Guava `AbstractFuture` does the opposite: it checks the flag first, then reads the value:

```java
final V blockingGet() throws InterruptedException, ExecutionException {
    if (Thread.interrupted()) {      // checks this first (reads and clears)
        throw new InterruptedException();
    }
    Object localValue = valueField;  // only then reads this
}
```

Consequence: with two already-completed futures and the calling thread's interrupt flag set, JDK
`get()` returns normally with the flag preserved; Guava `get()` throws `InterruptedException`
**and eats the flag** — if the caller does not restore it, the signal is lost permanently. Guava
`getDone()` returns normally with the flag preserved.

**Rule: in this library, always use `Futures.getDone` for futures known to be complete; `get()`
is forbidden.** `getDone` goes through `getUninterruptibly` internally, whose retry loop
restores the flag before returning, so the conclusion is correct and no signal is lost.

## 6. Regression checks

Check a completed future with an already interrupted caller. Reading a success
must preserve the flag and outcome. For inline execution, verify that the task's
own restored interrupt cannot abort later submissions and that the
[bind protocol](cancellation-propagation.md#bind-protocol) arms cancellation
before a blocked first handoff can hold the submitter.

A testing lesson: when replacing `get()` with `getDone`, a hand-written stub of "`get()` throws
`InterruptedException` unconditionally" makes `getUninterruptibly`'s retry loop never exit —
**the test hangs instead of going red**. Tests for these paths must use real Guava futures and
real `interrupt()` calls, not hand-written stubs.

## 7. Primary sources

- [Java 8 Thread API](https://docs.oracle.com/javase/8/docs/api/java/lang/Thread.html): the flag
  semantics of `interrupt`, `interrupted`, `isInterrupted`, and the responses of different
  blocking operations.
- [OpenJDK FutureTask](https://github.com/openjdk/jdk8u/blob/jdk8u412-b08/jdk/src/share/classes/java/util/concurrent/FutureTask.java):
  `cancel`'s completion notification, `handlePossibleCancellationInterrupt`'s handoff handshake,
  and the reason the flag is not cleared.
- [OpenJDK ThreadPoolExecutor](https://github.com/openjdk/jdk8u/blob/jdk8u412-b08/jdk/src/share/classes/java/util/concurrent/ThreadPoolExecutor.java):
  `runWorker`'s task switching, shutdown-state check, and `beforeExecute` ordering.
- [Guava Uninterruptibles](https://github.com/google/guava/blob/v33.7.2/guava/src/com/google/common/util/concurrent/Uninterruptibles.java):
  `getUninterruptibly`'s deferred restore and the timed versions' shared budget.
- [JDK 25 StructuredTaskScope](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/concurrent/StructuredTaskScope.html):
  the contrast of owner interruption, `join`, and `close` cancelling the scope (§2.2's rejected
  alternative).
