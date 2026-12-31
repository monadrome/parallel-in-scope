# Cooperative Cancellation <a id="why-cooperative-cancellation"></a>

Cancellation settles a result before the code necessarily stops. A batch’s `runAll()` waits for
all results and attempts bounded cleanup. Check `unexitedExecutions()` for direct
executions whose exit was still unconfirmed when the result froze.

## What the framework does automatically <a id="sliding-window-preparation"></a>

| When cancellation arrives | What happens |
|---|---|
| Outside the [submission window](../user-guide.md#submission-window) | Each future is already bound to cancellation. The submitter stops admitting work. |
| Before user code starts | The entry checkpoint skips cancelled work. |
| During execution | The runner receives an interrupt request. CPU loops need checkpoints and I/O may need a client timeout or [abort](#on-cancellation). |
| During a `Checkpoints` wait | The adapter observes the deadline and wakes on other cancellation. |

## Add checkpoints to CPU-bound work

Check every few iterations of a long loop, between expensive phases, on recursive
entry or before costly I/O. Short functions usually need only the entry check.

```java
for (int i = 0; i < items.size(); i++) {
    if (i % 1000 == 0) {
        Checkpoints.checkpoint();
    }
    process(items.get(i));
}
```

`Checkpoints.checkpoint()` throws `LeanCancellationException` on cancellation or
deadline expiry and does nothing outside a scoped task. `rawCheckpoint()` also
honors the thread's interrupt flag, even outside a task, and leaves it set.

A checkpoint can detect a shared timeout before the timer runs. By the
time it throws, the scopes on that call path can recognize the cancellation.
It does not wait for siblings or run existing abort actions. Other tasks can
still be waiting for notification.

## Give a client the remaining budget <a id="client-budget"></a>

`Checkpoints.remaining()` reads the current task's budget, capped by its ancestors.
It returns an empty `Optional` outside a task, `Duration.ZERO` after expiry and
`Duration.ofNanos(Long.MAX_VALUE)` for an inherited absence of a deadline.
It never cancels, throws on cancellation or changes the interrupt flag.
Check for cancellation separately, since a sibling can fail while time remains.

This group member caps the call at two seconds. Its client takes whole milliseconds
and treats zero as unlimited, so it refuses a call that would round down to zero.

```java
.par(TaskKey.<User>named("user"), ioPar, () -> {
    Duration limit = Duration.ofSeconds(2);
    Duration budget = Checkpoints.remaining()
            .filter(time -> time.compareTo(limit) < 0)
            .orElse(limit);
    Checkpoints.checkpoint();
    if (budget.compareTo(Duration.ofMillis(1)) < 0) {
        throw new TimeoutException("less than one millisecond left");
    }
    return fetchWithBudget(id, budget);
})
```

The checkpoint handles an expired deadline. With a positive fraction of a millisecond
left, the explicit `TimeoutException` is an application failure.

## Do not swallow cancellation

```java
global.par(ParId.of("myExecutor")).batch(options)
        .map(items, item -> {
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
        })
        .runAll()
        .orThrow();
```

This example degrades recoverable I/O failures only; cancellation exceptions escape the catch clauses.
`propagateCancellation` rethrows cancellation exceptions or a committed scope cancellation. It does
not restore the flag for an ordinary `InterruptedException`: a Function must restore and translate
that exception with its original cause, as above. A group member's Callable can throw it directly.

## Waits stop at the deadline <a id="replace-threadsleep-with-checkpointschecksleep"></a>

Use `Checkpoints.checkSleep(Duration.ofSeconds(1))` or
`Checkpoints.checkSleep(1, TimeUnit.SECONDS)` for interruptible sleep.
All blocking adapters check cancellation on entry and cap their own waits
at the scope deadline, even if the timer is late.

| Adapter | Waits at most | When the deadline ends the wait |
|---|---|---|
| Without a timeout: `checkTake`, `checkPut`, `checkGet(future)`, `checkAwait(latch)`, `checkJoin(thread)`, `checkAwaitTermination(executor)` | The remaining deadline | Throws `LeanCancellationException`; the task reads `DEADLINE_EXCEEDED` |
| `checkSleep(duration)` | The shorter of `duration` and the remaining deadline | Throws if the deadline cut the sleep short |
| With a timeout: `checkTryLock`, `checkTryAcquire`, `checkAwait(…, timeout)`, `checkGet(…, timeout)`, `checkJoin(…, timeout)`, `checkAwaitTermination(…, timeout)` | The shorter of your timeout and the remaining deadline | Returns its normal timeout result (`false`, `TimeoutException`, or a still-alive thread). The deadline is recorded, so your next checkpoint throws |

For example, a loop retrying `checkTryLock` gets `false` if the deadline ends
its wait. Its next call throws. Other cancellations during a wait wake even
timed adapters with `LeanCancellationException`. Outside a task there is no
scope deadline, but the adapter still translates interruption and restores the flag.

## Stop a call that ignores interruption <a id="on-cancellation"></a>

If a socket, JDBC driver or HTTP client ignores interruption, register a resource
or abort action with `Checkpoints.onCancellation`. This API is in beta and may change in a future 0.x release.
Keep a client timeout too.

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

The abort must **prevent a later start**. Cancellation can win just before
`execute()`. A driver whose `Statement.cancel()` only stops an active query
would miss that case. Use a fast, nonblocking action safe to run concurrently
with the call. It can run on a deadline worker, a sibling, the thread completing
`cancelOn` or a race winner. A slow abort can delay other aborts and interrupts.

- Any cancellation source can trigger each registration at most once.
  Even a successful race cancels unfinished candidates.
- If cancellation races registration, the interrupt may arrive first. The
  registering thread checks again and can run the abort itself before returning.
- If a nested call times out first on the same thread, an enclosing cancellation
  can deliver its pending abort before interrupting that thread. Two independent
  deliveries can overlap.
- If already cancelled or expired, registration runs the abort immediately on your
  thread and returns normally. Outside a task it registers nothing.
- Closing the registration or finishing the task disarms it. An abort that already
  started may still finish. Exceptions from the abort itself are logged at `DEBUG`
  and leave the result unchanged.

If a socket closes mid-read, the reader might return a shorter response
without throwing. **Once an abort starts for this execution**, a subsequent
return value or `Exception` counts as cancellation. An `Error` still counts
as a failure. Before any abort starts, a normal return (including `null`)
can still succeed if it settles first. Registering the hook alone changes
no outcome. Once cancellation settles the task, later results cannot replace it.

## Logging after cancellation

When cancellation has already settled a task, an execution that then exits by throwing has no result
left to carry; the engine logs it from the `ExecutionPhaseHintFuture` logger as
`task '<name>' failed after cancellation`, with the original exception. The level depends on where
the exception came from, never on its type:

| Late exception, no suppressed exceptions | Level |
|---|---|
| Thrown by a `Checkpoints` call that read the committed cancellation | `DEBUG` |
| Any exception from an execution whose `onCancellation` abort ran | `DEBUG` |
| A raw `InterruptedException` from a JDK blocking call that the engine's cancellation interrupt woke on this run | `DEBUG` |
| Anything else: your own `CancellationException` or `LeanCancellationException`, a wrapped one, an `InterruptedException` the engine did not cause, or any business failure | `WARN` |

Any late exception carrying a suppressed exception, typically a failing `close()` in
try-with-resources, stays a `WARN` with the suppressed failure attached. The log level never
changes the result: read cancellation counts from `terminationKindCounts()` or `TaskTermination`, not from
the number of warnings.

A `Checkpoints` blocking adapter interrupted while the scope is not cancelled throws the same
`LeanCancellationException` type with the `InterruptedException` as cause, and the task's
termination is a user-code failure: an interrupt alone does not say who sent it.

## Why a task stopped <a id="cancellation-sources"></a>

Read `termination()` on the scope result and on [each `ImmediateResult`](../user-guide.md#read-outcome).
The scope and its tasks can report different `CancellationReason.Kind` values.
The last column describes tasks affected by the event. Already settled results stay unchanged.

| What happened? | Scope outcome | Task outcomes |
|---|---|---|
| A [`cancelOn` signal](../user-guide.md#request-cancellation) completed in any way and won | `CANCELLED_BY_CALLER` | Tasks cancelled by the scope report `CANCELLED_BY_PARENT_SCOPE`. |
| A parent cancelled the nested scope for a reason other than timeout | `CANCELLED_BY_PARENT_SCOPE` | `CANCELLED_BY_PARENT_SCOPE` |
| A timeout won, including one inherited from a parent | `DEADLINE_EXCEEDED` | `DEADLINE_EXCEEDED` |
| A mapper or group member failed during `runAll()` under `FAIL_FAST` | `FAILED` | The task keeps its failure. Unfinished siblings cancelled by fail-fast report `ABORTED_BY_FAIL_FAST`, including those awaiting submission. |
| An adopted future was cancelled directly under `FAIL_FAST` | `CANCELLED_BY_MEMBER` | The member reports `CANCELLED_BY_CALLER`. Siblings cancelled by the group report `CANCELLED_BY_PARENT_SCOPE`. |
| A mapper or member failed, or an adopted future was cancelled directly, under `AWAIT_ALL` | `FAILED` for failure, `CANCELLED_BY_MEMBER` for direct member cancellation alone | The member keeps its failure or direct `CANCELLED_BY_CALLER`. Siblings continue. A skipped combine reports `ABORTED_BY_FAIL_FAST` if the scope was still active when the last member settled. |
| A [race](../user-guide.md#race-k) candidate failed while `k` successes remained possible | Still undecided | The failed candidate keeps its failure. The others can still win. |
| A race won with `k` successes | `SUCCESS` | Unfinished candidates cancelled by the win report `QUORUM_REACHED`. |
| A miss made `k` successes impossible | The deciding candidate's failure or cancellation | Remaining candidates cancelled by that decision report `ABORTED_BY_FAIL_FAST`. |

Each scope accepts its own first decision. A nested scope can still finish
or reach quorum after its parent times out if it wins the race with notification.
Passing the cutoff alone does not change a result. In ordinary batches and
groups, [a recorded failure takes priority](../user-guide.md#scope-termination). Without a failure,
a group names the first directly cancelled member in declaration order if there is one.
[Batch submission rejection](../user-guide.md#join-policy) can stop later submissions even under `AWAIT_ALL`.

Interrupting a caller waiting in `runAll()` or `raceK(k)` leaves the work running. The wait restores
the flag on exit. `asFuture().cancel(...)` always returns false.

## Nested scope cancellation propagation

```text
Outer batch ["A", "B", "C"]
  ├── A → inner batch [1, 2, 3]
  ├── B → throws
  └── C → inner batch [4, 5, 6]
```

If B fails first under `FAIL_FAST`, the outer batch reports B's failure.
A and C report `ABORTED_BY_FAIL_FAST` if that cancellation stops them.
Their nested batches can accept the cancellation as `CANCELLED_BY_PARENT_SCOPE`.
Blocking I/O still depends on the client.

Passing a `CancellationException` or `InterruptedException` from one task to
another through application code does not transfer cancellation. If a group
member throws that exception and neither the member nor its group has accepted
cancellation at settlement, the group records a user failure. This can trigger
`FAIL_FAST`. Check `termination()` before deciding to retry.
