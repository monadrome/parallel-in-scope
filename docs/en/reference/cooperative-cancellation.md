# Cooperative Cancellation

## Why cooperative cancellation?

Java `Thread.interrupt()` only interrupts blocking operations such as `sleep`, `wait`, and queue operations. A CPU-bound loop can ignore the interrupt flag and continue running. `parallel-in-scope` therefore uses cooperative cancellation: the framework publishes a cancellation signal and task code checks it at explicit checkpoints.

## What the framework does automatically

| Location | Mechanism | Application work |
|---|---|---|
| Before task execution | `ScopedCallable` runs `Checkpoints.checkpoint()` | None |
| While an execution runs | Cancellation requests a runner interrupt | Use interruptible operations or client timeouts; I/O response depends on the client |
| While a `Checkpoints` adapter waits | The wait stops at the deadline and wakes on any other cancellation | None |
| Sliding-window submission | `SlidingWindowSubmitter` stops submitting after cancellation | None |

### Sliding-window preparation

Every element has its internal execution future prepared before cancellation and deadlines are
bound. Binding finishes before submission starts; the sliding window only controls when each
prepared task enters the executor. Cancellation therefore reaches running executions and prevents
unsubmitted tasks from starting. There are no placeholders or later delegate-binding steps.

`Par.map` waits for all results to settle and attempts bounded cleanup before returning frozen
`ImmediateResult` data. `unexitedExecutions()` reports direct executions whose exit was not confirmed;
terminal cancellation alone does not prove that an execution stopped.

Tasks that have not started are skipped, running executions receive an interrupt request, and unsubmitted
tasks do not enter the executor. An interrupt request does not guarantee that blocked I/O stops.

## Add checkpoints to CPU-bound work

```java
BatchOptions options = BatchOptions.timeout("my-task", Duration.ofSeconds(5)).parallelism(4);

global.par(ParId.of("myExecutor")).map(dataList, item -> {
    for (int i = 0; i < 1_000_000; i++) {
        if (i % 1000 == 0) {
            Checkpoints.checkpoint();
        }
        heavyComputation(item, i);
    }
    return result;
}, options);
```

Use the no-argument `Checkpoints.checkpoint()`: it checks the current scope unconditionally, needs no task name, and cannot go stale across a rename.

The two checkpoint forms differ in what they do **outside** any scoped task:

| Checkpoint | Outside a scoped task | When cancelled |
|---|---|---|
| `Checkpoints.checkpoint()` | Silent no-op | Throws `LeanCancellationException` |
| `Checkpoints.rawCheckpoint()` | Works — no scope required; also honors the thread's interrupt flag | Throws `LeanCancellationException` |

`rawCheckpoint()` translates an observed interrupt but does not consume it: the interrupt flag stays set for the thread owner, matching the blocking adapters in the same class.

Two utilities round out the API:

| Method | Purpose |
|---|---|
| `Checkpoints.remaining()` | Read the current scoped task's remaining budget (`Optional<Duration>`); empty outside a scoped task, `Duration.ZERO` once the deadline has elapsed, and exactly `Duration.ofNanos(Long.MAX_VALUE)` when the scope has no deadline. Read-only: it never throws, never cancels, and does not touch the interrupt flag. |
| `Checkpoints.propagateCancellation(ex)` | Re-throw cancellation exceptions from a catch block |

`remaining()` lets a task execution hand its real budget to a downstream call instead of a separately configured timeout:

```java
.par(TaskKey.<User>named("user"), ioPar, () -> {
    Checkpoints.checkpoint();
    Duration budget = Checkpoints.remaining().orElse(configuredClientTimeout);
    if (budget.isZero() || budget.equals(Duration.ofNanos(Long.MAX_VALUE))) {
        // zero means the deadline is spent — refuse the call rather than passing a
        // zero timeout to a client that reads zero as "wait forever"
    }
    return fetchWithBudget(id, budget);
})
```

A positive budget does not prove the scope is uncancelled (fail-fast may already be committed); keep a `checkpoint()` before relying on it.

Add checkpoints at a reasonable granularity: every N iterations of a long loop, between expensive phases, or at the entry to a recursive walk. Check cancellation before starting expensive I/O and configure the client's timeouts; very short functions normally need no extra checkpoint.

## Do not swallow cancellation

```java
global.par(ParId.of("myExecutor")).map(items, item -> {
    try {
        return riskyOperation(item);
    } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while loading item", ex);
    } catch (IOException ex) {
        Checkpoints.propagateCancellation(ex);
        log.error("failed", ex);
        return defaultValue;
    }
}, options);
```

This example degrades recoverable I/O failures only; cancellation exceptions escape the catch clauses.
`propagateCancellation` rethrows cancellation exceptions or a committed scope cancellation. It does
not restore the flag for an ordinary `InterruptedException`: a Function must restore and translate
that exception with its original cause, as above. A group member's Callable can throw it directly.

## Replace `Thread.sleep()` with `Checkpoints.checkSleep()`

Inside a `Par` task execution, use `Checkpoints.checkSleep()` instead of `Thread.sleep()`:

```java
// not recommended
Thread.sleep(1000);  // you must handle InterruptedException yourself

// recommended
Checkpoints.checkSleep(1000, TimeUnit.MILLISECONDS);  // converts the interruption for you
Checkpoints.checkSleep(Duration.ofSeconds(1));        // same, with a Duration
```

`Checkpoints.checkSleep()` uniformly converts `InterruptedException` into `LeanCancellationException`,
so interruption-driven and cooperative cancellation surface as the same exception type, and a normal
cancellation does not collect a useless stack trace.

## Waits stop at the deadline

Every `Checkpoints` blocking adapter is deadline-aware. Inside a task whose scope has a deadline,
an adapter never waits past it, and it reads the deadline itself instead of relying on a timer:

| Adapter | Waits at most | When the deadline ends the wait |
|---|---|---|
| Without a timeout: `checkTake`, `checkPut`, `checkGet(future)`, `checkAwait(latch)`, `checkJoin(thread)`, `checkAwaitTermination(executor)` | The remaining deadline | Throws `LeanCancellationException`; the task reads `DEADLINE_EXCEEDED` |
| `checkSleep(duration)` | The shorter of `duration` and the remaining deadline | Throws if the deadline cut the sleep short |
| With a timeout: `checkTryLock`, `checkTryAcquire`, `checkAwait(…, timeout)`, `checkGet(…, timeout)`, `checkJoin(…, timeout)`, `checkAwaitTermination(…, timeout)` | The shorter of your timeout and the remaining deadline | Returns its normal timeout result (`false`, `TimeoutException`, or a still-alive thread). The deadline is recorded, so your next checkpoint throws |

An adapter with a timeout never invents a result: its type already says "gave up", so it says
exactly that, and your code keeps the exit path it already has. A loop such as
`while (!Checkpoints.checkTryLock(lock, Duration.ofMillis(100))) { … }` stops at its next call
after the deadline, because every adapter first checks the scope and throws if it is already
cancelled.

Any other cancellation that arrives while an adapter waits (a failing sibling, `cancelOn`, an
enclosing scope, a decided race) wakes it at once, and it throws `LeanCancellationException`,
including an adapter with a timeout. Without a deadline, and outside any task, an adapter behaves
exactly as the JDK call it wraps.

## Stop a call that ignores interruption {#on-cancellation}

A socket read, a JDBC query, or a synchronous HTTP call does not wake on interruption, so a
checkpoint cannot reach it while it blocks. Register the resource it is blocked on with
`Checkpoints.onCancellation`, and the library closes it when the scope is cancelled:

```java
Call call = client.newCall(request);                  // OkHttp
try (Checkpoints.Registration abort = Checkpoints.onCancellation(call::cancel);
     Response response = call.execute()) {
    return parse(response);
}
```

```java
try (Statement statement = connection.createStatement();
     Checkpoints.Registration abort = Checkpoints.onCancellation(statement);
     ResultSet rows = statement.executeQuery(sql)) {
    return readAll(rows);
}
```

Two rules:

- **The abort must leave the resource unusable**, as `close()` and OkHttp's `Call.cancel()` do.
  Cancellation can arrive just before the call starts; an abort that only stops a call already in
  progress (most drivers' `Statement.cancel()`) then does nothing, and the call blocks for its own
  timeout.
- **The abort must be fast.** It runs on the thread that cancels the scope: a timer, a sibling
  task, the code completing your `cancelOn` source, or a race winner. It must also be safe to call
  while your task's thread is using the resource.

The library handles the rest:

- It closes the abort at most once, for every cancellation source including the deadline, and
  never when the scope succeeds.
- If the scope is already cancelled when you register, it closes the abort at once on your thread
  and returns normally; the call then fails on the closed resource.
- An exception from the abort is logged at `FINE` and never changes the result.
- The registration ends when you close it or when the task finishes, whichever comes first.
- The exception the aborted call then throws is logged at `FINE`, not as a warning.
- Outside any task, `onCancellation` registers nothing.

`onCancellation` is beta in 0.x: its shape may still change. Keep a per-call client timeout as
well, ideally from `Checkpoints.remaining()`; nothing cancels a call that has no budget.

## Logging after cancellation

When cancellation has already settled a task, an execution that then exits by throwing has no result
left to carry; the engine logs it from the `ExecutionPhaseHintFuture` logger as
`task '<name>' failed after cancellation`, with the original exception. The level depends on where
the exception came from, never on its type:

| Late exception, no suppressed exceptions | Level |
|---|---|
| Thrown by a `Checkpoints` call that read the committed cancellation | `FINE` |
| Any exception from an execution whose `onCancellation` abort ran | `FINE` |
| A raw `InterruptedException` from a JDK blocking call that the engine's cancellation interrupt woke on this run | `FINE` |
| Anything else: your own `CancellationException` or `LeanCancellationException`, a wrapped one, an `InterruptedException` the engine did not cause, or any business failure | `WARNING` |

Any late exception carrying a suppressed exception, typically a failing `close()` in
try-with-resources, stays a `WARNING` with the suppressed failure attached. The log level never
changes the result: read cancellation counts from `terminationKindCounts()` or `TaskTermination`, not from
the number of warnings.

A `Checkpoints` blocking adapter interrupted while the scope is not cancelled throws the same
`LeanCancellationException` type with the `InterruptedException` as cause, and the task's
termination is a user-code failure: an interrupt alone does not say who sent it.

## Cancellation sources

| Source | `CancellationReason.Kind` | Meaning |
|---|---|---|
| Sibling failure | `ABORTED_BY_FAIL_FAST` | Under the default `JoinPolicy.FAIL_FAST`, one task failed and its unfinished siblings were cancelled; the scope reports the failure. Under `AWAIT_ALL` a failure cancels no sibling |
| Timeout | `DEADLINE_EXCEEDED` | The configured timeout elapsed |
| Parent cancellation | `CANCELLED_BY_PARENT_SCOPE` | An outer scope cancelled a nested scope (`DEADLINE_EXCEEDED` when the outer cancellation was a timeout) |
| External source `cancelOn` | `CANCELLED_BY_CALLER` | A caller-held `ListenableFuture` completing in any way — success, failure, or cancellation — cancels the whole batch or group; a winning source records `CANCELLED_BY_CALLER` on the scope; running executions are interrupted, as for every other cancellation source |
| Direct member cancellation | `CANCELLED_BY_MEMBER` | A group member was cancelled directly, for example by adopting an already-cancelled future; the member reads `CANCELLED_BY_CALLER` and the group names it with `CANCELLED_BY_MEMBER` |
| Race decided | `QUORUM_REACHED` | `Par.raceK` accepted its `k` successes; unfinished candidates are cancelled and interrupted, and the race itself still succeeds |

Among cancellation sources the first to commit names the scope; a recorded member failure still
outranks it and makes the scope `FAILED`. All sources use the same internal cancellation check. The external input is declared on the batch's
`BatchOptions` or on `GroupStart` (before the first member); task executions never poll an application
flag. See [Cancel when a request completes](../user-guide.md#request-cancellation).
Nested `Par.map` calls inherit a parent token,
so cancellation reaches child tasks at their next checkpoint or interruptible blocking operation.
Task executions can also throw cancellation exceptions. `ImmediateResult.termination()` exposes the frozen
task attribution; see [Immediate results](../user-guide.md#task-future-attribution).
Interrupting the caller waiting in `map` or `runAll` does not cancel execution; those waits restore
the interrupt flag on exit. Results expose no execution-owned token or running future;
`asFuture().cancel(...)` always returns false.

## Nested scope cancellation propagation

When a `Par.map()` call runs inside another `Par.map()`, the framework propagates cancellation
automatically through the `CancellationToken` parent–child chain:

```text
Outer Par.map(["A", "B", "C"])
  ├── A → inner Par.map([1, 2, 3])    ← owns a child CancellationToken
  ├── B → throws an exception          ← triggers the outer fail-fast
  └── C → inner Par.map([4, 5, 6])    ← owns a child CancellationToken
```

When B fails:

1. Under the default `JoinPolicy.FAIL_FAST`, the outer batch cancels A and C. They end
   `CANCELLED` with `ABORTED_BY_FAIL_FAST`, and the outer batch reports B's failure.
2. The cancellation reaches the inner `Par.map` calls of A and C through the parent–child chain;
   their elements end `CANCELLED` with `CANCELLED_BY_PARENT_SCOPE`.
3. The inner tasks of A and C respond at their next checkpoint or interruptible blocking
   operation; ordinary I/O still depends on the client.

You do not orchestrate this propagation yourself — provided the inner tasks carry enough
checkpoints.
