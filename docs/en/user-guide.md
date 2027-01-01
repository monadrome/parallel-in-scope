# User Guide

This guide follows development. For `0.6.0` see the [stable guide](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md).

| If you need to… | Start here |
|---|---|
| Run your first call | [Quickstart](#quickstart) |
| Apply one operation to many inputs | [`batch` → `map` → `runAll`](#batch) → [bound submissions](#submission-window) → [handle partial failures](#join-policy) |
| Combine a batch into one result under the same deadline | [`combine` → `runAll`](#batch-combine) |
| Take the first *k* successful replies from replicas | [`raceK`](#race-k) |
| Run operations with different return types | [`ParRuntime.group`](#task-group) or [adopt existing futures](#adopted-futures) |
| Read partial results | [Handle one outcome](#read-outcome) → [check the whole scope](#scope-termination) |
| Stop work on disconnect | [Set a signal](#request-cancellation) → [identify the cancellation source](reference/cooperative-cancellation.md#cancellation-sources) |
| Handle a timeout | [Check exit before releasing resources](#resource-release) → [test cleanup](testing/testing-your-code.md) |
| Pass request data to tasks | [Bind inputs](#scope-inputs) → [choose what to inherit](#input-inheritance) → [limit access](#binding-lifetime) |
| Manage a service’s thread pools | [Register pools with `ParRuntime`](#runtime-setup) → [shut down safely](#shutdown) |
| Integrate with other libraries | [Scope inputs](#scope-inputs) · [MDC](#mdc) · [Integration recipes](recipes.md) |

## 5-Minute Quickstart <a id="quickstart"></a>

This example uses **0.7.0-SNAPSHOT**. For the Maven Central release, use the
[0.6.0 quickstart](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/quickstart.md).

To try this checkout, run `mvn install -DskipTests -Dmaven.javadoc.skip=true` at the
repository root with JDK 25 and Maven 3.9.x. Add the locally installed library to your
Java 8+ application's `<dependencies>`.

```xml
<dependency>
  <groupId>io.github.monadrome</groupId>
  <artifactId>parallel-in-scope</artifactId>
  <version>0.7.0-SNAPSHOT</version>
</dependency>
```

Import `io.github.monadrome.parallelinscope.*`, `java.time.Duration`, `java.util.Arrays`
and `java.util.concurrent.*`. Run this in `main`.

```java
ExecutorService pool = Executors.newFixedThreadPool(4);
ParRuntime runtime = ParRuntime.builder()
    .register(ParId.of("io"), pool)
    .defaultPar(ParId.of("io"))
    .build();
try {
    TaskBatchResult<Integer> result = runtime.defaultPar()
        .batch("squares", Duration.ofSeconds(5))
        .parallelism(2)
        .map(Arrays.asList(1, 2, 3, 4), n -> n * n)
        .runAll();
    System.out.println(result.valuesOrThrow());
} finally {
    runtime.close();
    pool.shutdownNow();
}
```

Expect `[1, 4, 9, 16]`. Two items can be in flight at a time. `runAll()` waits for the results,
then `valuesOrThrow()` reads them in input order. The first mapper failure cancels unfinished work.
Handle checked exceptions in the mapper, for example by wrapping `IOException` in `UncheckedIOException`.

Set an explicit timeout for a top-level batch. Inside a task, `par.batchInheriting("squares")`
can reuse the enclosing deadline. In an application, reuse the runtime and close it at shutdown.

For different operations such as loading a user and an account together, use a
[one-shot group](#task-group). The [interactive demo](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)
shows how failure, deadlines and the submission window interact.

For overloads, defaults and exceptions, use the Javadoc for your installed version. The API links here open the development source.

## Build the execution topology <a id="runtime-setup"></a>

Build one [ParRuntime](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/ParRuntime.java) at startup. Inject a `Par` for each downstream service. Two names on the same pool still compete for the same workers. [Choose a pool and rejection policy](reference/diagnostics.md#executor-registration) before setting per-request limits.

By default, the runtime tries to start a diagnostic thread at construction.
If that fails, it drops asynchronous announcements. It starts the timer on
the first deadline registration and creates action workers on demand.
The timer stays alive until shutdown. Idle workers can retire.

- Use `prestartDeadlineThreads(true)` on the builder to start the timer
  and one action worker during `build()`. If either start fails, construction
  fails. With lazy startup, a failed first timer start leaves the next request
  free to retry. An accepted alarm retries worker creation until handoff or
  cancellation.
- Use `serviceThreadFactory(factory)` to create the diagnostic, timer and
  action threads, including those needed for accepted alarms after close.
  The factory must be thread-safe and promptly return a fresh, unstarted
  thread. Avoid waiting for a group inside the factory. Its timer may need
  that very thread to start. The factory controls daemon status. The default
  creates named daemon threads in the builder's non-daemon thread group. On older
  JDKs a security manager must allow `modifyThread`. Registered executors
  keep their own factories and remain yours to close.

Returning `null` when creating the timer fails the call with
`IllegalStateException`. If the factory throws `RejectedExecutionException`
during lazy startup, the usual scheduler rejection rules apply. A nested
scope can try its own runtime after an inherited scheduler rejects the
alarm. If the deadline has passed by then, the scope can time out without
scheduling another alarm. If scheduling still fails with a rejection, the
caller sees it unless cancellation already covers the work.

Build outside requests. Service threads can inherit thread-local data
from the thread creating them, including the first request. Keep inheritance
hooks safe and fast. PIS neither isolates these values nor forwards task
TTL to service threads. A Java agent can still transmit context. Capture
the data a `Checkpoints.onCancellation` callback needs when registering it,
since it can run on any thread. Each business task still receives its own
TTL snapshot regardless of which thread submits it.

```java
ParRuntime global = ParRuntime.builder()
        .register(ParId.of("database"), databaseExecutor)
        .register(ParId.of("http"), httpExecutor)
        .defaultPar(ParId.of("http"))
        .build();

Par httpPar = global.par(ParId.of("http"));
Par databasePar = global.par(ParId.of("database"));
```

## Execute a batch <a id="batch"></a>

Start a fresh batch on the `Par` bound to the mapping executor. Use `par.batch(name, timeout)`
for an explicit budget or `par.batchInheriting(name)` to use the enclosing task's deadline.
To reuse immutable [BatchOptions](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/BatchOptions.java),
call `par.batch(options)` for each run.

1. Before `map`, configure `parallelism`, `joinPolicy`, `closeGrace`, `cancelOn` and
   [scope inputs](#scope-inputs) on `BatchStart` as needed.
2. Call `map(inputs, function)` to declare the work and get a `MappedBatch<R>`.
3. Choose `runAll()` for input-ordered results or [`raceK(k)`](#race-k) for the first *k*
   successes. To [combine](#batch-combine) values after all elements succeed, call
   `combine(combinePar, combiner)` on the mapped batch. The resulting `CombinedBatch<R, C>`
   has one terminal call, `runAll()`.

**Only `runAll()` or `raceK(k)` starts work.** Until then, `map` holds the collection by
reference without asking for its size or reading any elements. Changes made before the
terminal call are visible. Even an empty batch checks that an inherited deadline has
a parent. For nonempty input, the batch timeout starts after the initial size check
and includes taking the [input snapshot](#nullability). An inherited deadline keeps
running during the size check. If the snapshot contains work, the batch resolves scope
inputs once, captures TTL per task and connects cancellation before submission.

Keep the chain on the thread that created it and use each returned stage. After `map`
the start is stale, and after `combine` the mapped stage is stale. A valid terminal
call consumes the batch even if admission fails, for example if there is no deadline
to inherit. Reusing a stale stage or calling from a different thread throws
`IllegalStateException`. The declaration checks the mapper and combiner for null and
requires the combine executor to belong to the same runtime.

### Limit submissions <a id="submission-window"></a>

For 100 inputs, `parallelism(8)` keeps at most eight submissions outstanding, including queued work. Each completion opens another slot. Ten concurrent batches could submit 80 tasks. Use a shared limit to protect the service.

### Let every element finish <a id="join-policy"></a>

```java
TaskBatchResult<Quote> quotes = quotePar.batch("quotes", Duration.ofSeconds(5))
        .parallelism(8)
        .joinPolicy(JoinPolicy.AWAIT_ALL)
        .map(skus, this::quote)
        .runAll();
Map<TaskTermination.Kind, Integer> counts = quotes.terminationKindCounts();
```

Use `valuesOrThrow()` when you need every value. To display partial quotes, read `quotes.results()` in input order.
By default, a mapper failure cancels unfinished siblings with `ABORTED_BY_FAIL_FAST`.
This includes both running tasks and inputs still waiting for a submission slot.
`AWAIT_ALL` keeps submitting after a mapper failure.
Returning a fallback for a mapper error can hide the failure as a success.
A late return cannot replace a cancellation that has already settled the task.

Suppose `execute()` throws `RejectedExecutionException` before the second of six lookups
starts, as with `AbortPolicy` on a full pool. Submission stops after two attempts.
Without competing cancellation, inputs two through six all fail with `SUBMISSION_REJECTED`.
The first lookup can finish under `AWAIT_ALL`. The default `FAIL_FAST` requests cancellation
if it is still pending.

A deadline or request cancellation can win while the executor is handling the submission.
If the last mapper has returned but the executor still holds a worker in `execute()`,
cancellation can release the caller waiting for submission. The completed results
stay intact. A caller blocked inside `execute()` itself must still wait for it to return.

Each input already cancelled stays cancelled. Check each outcome before retrying. Use
`FailureCause.kind()` to identify rejection. The wrapper `SubmissionException` is package-private.

A saturated pool using [`CallerRunsPolicy`](reference/diagnostics.md#executor-registration)
can run the mapper on the submitting thread. If `execute()` returns normally, the batch
handles the mapper's outcome as usual.

### Take the first k successes <a id="race-k"></a>

If any two replicas suffice, use a race. The second success triggers cancellation of unfinished work. A failed replica need not stop the others while two successes remain possible.

```java
BatchRaceResult<Reply> race = replicaPar.batch("read", Duration.ofMillis(200))
        .map(replicas, this::readReplica)
        .raceK(2);
List<Reply> replies = race.winnerValuesOrThrow();   // exactly two
```

Use `raceK(1)` for one reply. A race decides when to stop. `JoinPolicy.AWAIT_ALL` or `k < 1`
causes `IllegalArgumentException` and leaves the mapped batch available for `runAll()`.
If the input snapshot has fewer than `k` positions, admission throws the same exception
and consumes the batch.

`winnerValuesOrThrow()` returns the winners in acceptance order. `results()` follows input order and can include extra successes. If a candidate handles a timeout and returns a value after the race has committed cancellation, that value can appear in `results()` without adding a position to `winnerIndices()`. Even a successful null counts. Use [BatchRaceResult](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/BatchRaceResult.java) to inspect winners and misses.

### Combine a batch into one result <a id="batch-combine"></a>

For a nonempty batch, declare the report with `combine` before `runAll()`.
It receives values in input order only if every element succeeds. Mapping, queueing
and the report share the same deadline.

```java
BatchCombinedResult<Price, Report> run = ioPar.batch("prices", Duration.ofSeconds(3))
        .parallelism(8)
        .map(ids, this::loadPrice)
        .combine(cpuPar, this::buildReport)
        .runAll();
TaskBatchResult<Price> elements = run.batchResult();
Report report = run.terminalValueOrThrow();
```

If a cancellation hook closes a response and the mapper returns partial data,
the cancelled element prevents the report from running under either join policy.
If the report itself records a failure during request cancellation, `run.termination()`
reports that failure and `elements.valuesOrThrow()` still returns the prices.

Check the combined result even if every price arrived. The report can still
time out or fail with `SUBMISSION_REJECTED`. The [pool diagnostics](reference/diagnostics.md#executor-registration)
explain how cancellation can win during handoff.
Call from outside the worker pool and give the combine a separate buffered pool in the same runtime. The last worker can submit the combine before it becomes available again. A one-worker `SynchronousQueue` pool can then reject even a successful batch’s combine or a window refill.

## Execute a heterogeneous task group <a id="task-group"></a>

Use a group when operations return different types. Declare and run it once on the same thread.
`runAll()` starts the timeout and submits the work. [Reserve pool capacity for the combine](#batch-combine).

### Configure a group with `GroupStart` <a id="group-options"></a>

`ParRuntime.group(...)` returns a `GroupStart`. Set `cancelOn`, `closeGrace` and `joinPolicy` here.
The first `par` or `adopt` returns a `GroupStep`. You can add members there, but you can no longer change group settings.

For independent members, set `.joinPolicy(JoinPolicy.AWAIT_ALL)` before the first member.
A member timeout still stops the group. A failed member prevents the combine under either policy.

```java
TaskKey<User> userKey = TaskKey.named("user");
TaskKey<Account> accountKey = TaskKey.named("account");
TaskKey<Profile> profileKey = TaskKey.named("profile");

TaskGroupResult<Profile> result = global
        .group("profile", Duration.ofSeconds(3))
        .closeGrace(Duration.ofSeconds(1))
        .par(userKey, databasePar, () -> loadUser(userId))
        .par(accountKey, httpPar, () -> loadAccount(userId))
        .combineValues(profileKey, httpPar, values -> buildProfile(
                values.valueOf(userKey), values.valueOf(accountKey)))
        .runAll();
ImmediateResult<User> user = result.resultOf(userKey);
Profile profile = result.terminalValueOrThrow();
```

### Three or more members

Add another `.par(...)` before `combineValues`. Reuse the **same key object** for declaration and lookup. A new key with the same name cannot read the result. If the combine fails, [TaskGroupResult.resultOf](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/TaskGroupResult.java) still gives you each member’s outcome.

### Adopt futures already in flight <a id="adopted-futures"></a>

```java
TaskKey<Profile> profileKey = TaskKey.named("profile");
TaskKey<Orders> ordersKey = TaskKey.named("orders");
TaskKey<Page> pageKey = TaskKey.named("page");

TaskGroupResult<Page> result = global
        .group("page", Duration.ofSeconds(2))
        .adopt(profileKey, client.getProfile())
        .adopt(ordersKey, client.getOrders())
        .combineValues(pageKey, cpuPar, values -> render(
                values.valueOf(profileKey), values.valueOf(ordersKey)))
        .runAll();
```

When a valid `runAll()` consumes the draft, the group takes responsibility for cancellation, even if admission fails. Calling a stale stage or calling from the wrong thread leaves ownership unchanged. For shared work, adopt a separate `Futures.nonCancellationPropagating(shared)` wrapper per request. Otherwise one timeout can cancel another reader’s lookup. [Check producer lifetime separately](recipes.md#shared-futures).

When `executionExitConfirmed()` returns true, each adopted future has settled. A cancelled future can still have a running producer. If an earlier direct listener throws an `Error`, Guava can skip delivery to the group. The group can then time out even though the source succeeded.

<a id="read-task-attribution-from-a-future"></a>

## Immediate results <a id="task-future-attribution"></a>

For one input, read `batch.results().get(i)`. For a group member, read `groupResult.resultOf(key)` with the original key.
Check [scope termination](#scope-termination) for the overall outcome and [execution exit](#resource-release) before releasing shared resources.

### Nulls and failures <a id="nullability"></a>

The terminal call takes a shallow snapshot of a nonempty collection. Copying counts against
the timeout. If a concurrent collection changes during admission, the copied positions
determine the batch size and cap the submission window. A null element throws
`NullPointerException` before any work runs. A mapper **can succeed with null**.

A null or initially empty collection skips the copy. Otherwise, the resulting snapshot
determines whether the batch is empty. For empty input, a plain `runAll()` returns an
empty result after validation without listening to `cancelOn`. A combined `runAll()`
or `raceK(k)` throws `IllegalArgumentException`. A race needs at least `k` positions.

JSpecify `@NullMarked` makes non-null the default in core and `@Nullable` marks
exceptions for static tools. Neither enforces runtime checks.

### Handle a single outcome with `fold` <a id="read-outcome"></a>

Use [ImmediateResult.fold](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/ImmediateResult.java) to choose separate policies for success, failure and cancellation. An exception’s type alone can mislead you. A task can throw `CancellationException` as a business failure.

```java
Quote quote = quotes.results().get(i).fold(
        value -> value,
        failure -> {
            LOGGER.warn("quote failed for {}", sku, failure.cause());
            return Quote.UNKNOWN;
        },
        reason -> Quote.UNKNOWN);
```

In 0.7 replace `ImmediateResult.failure()` with `throwable()` and recompile. It covers both failure and cancellation. Use `termination()` to tell them apart.

For tasks the library runs, the result preserves the original exception even when
its `toString()` throws. For an adopted future, the library can preserve only what
the source exposes. A wrapper that fails while reading its own result may expose
the read error alone. Check for failure before using `throwable().getClass()`.

Batch `reportString()` replaces each line break in the first failure message with a space.
If reading the message throws, the report prints the exception class name.

### Scope termination and failure priority <a id="scope-termination"></a>

For ordinary batches and groups, failures take priority over cancellation. The first failure follows input or declaration order, with the combine last. An empty `failedTaskResult()` means no recorded failure. A timeout can still leave cancelled tasks. Check `termination()` before reporting success. [Races](#race-k) decide by quorum.

## Interruption and cleanup <a id="cleanup"></a>

`runAll()` and `raceK(k)` keep waiting if the caller is interrupted during the wait and restore the flag on return. Inline tasks on a direct executor or under `CallerRunsPolicy` restore their entry flag and can lose an interrupt received during execution. Use [a cancellation signal](#request-cancellation) to stop the scope. Blocking handoff, inline execution or slow cleanup can exceed the deadline.

If a custom worker throws from `interrupt()`, cancellation continues to the remaining tasks and pending submissions. The refusing worker's task can settle as cancelled while its code keeps running. Check execution exit before releasing shared resources.

### Release shared resources after a timeout <a id="resource-release"></a>

Release a connection only when every user has exited. `executionExitConfirmed()` freezes what was known at return about direct executions, including their `finally` blocks. Nested work can outlive its parent. Check nested calls and adopted producers separately. For task-local resources, close inside the task.

```java
TaskGroupResult<Void> result = global.group("read", Duration.ofSeconds(2))
        .closeGrace(Duration.ofSeconds(1))
        .par(TaskKey.<String>named("read"), databasePar, () -> {
            try (Reader reader = openReader()) {
                return readAll(reader);
            }
        })
        .runAll();
```

The default exit wait uses the remaining budget. Once the deadline is confirmed expired, that wait is zero. Set `closeGrace` to allow extra time. If `unexitedExecutions()` still lists work, arrange later cleanup. Check side effects before retrying. [Make blocking calls responsive to cancellation](reference/cooperative-cancellation.md).

If cleanup runs out of time, the runtime requests a warning with the scope
name and the outcome of each wait. A task can exit before its final observation
arrives. An observation can also arrive between the two checks, after the
budget expires. Check the returned result even if
no warning arrives. A busy [diagnostic handler](reference/diagnostics.md#library-logging),
backend failure or runtime shutdown can drop it.

### Application shutdown <a id="shutdown"></a>

A nested scope running on another runtime keeps its inherited deadline even if the runtime that set it closes first. If that runtime rejects a new timer, the nested runtime uses only the time left after the rejection.

If a timeout worker cannot start, the runtime retries delivery without
extending the deadline. Checkpoints still detect expiry. Other tasks may
wait for cancellation until a worker can start. Keep a separate timeout
on blocking I/O.

If group preparation fails after attaching an external future, the runtime still waits for that source to settle. A source that refuses cancellation can keep the runtime from draining.

Close the runtime to stop admissions. Only the owner should shut down its pools. `inFlight()` can reach zero while tasks unwind, so wait for quiescence. Propagate `InterruptedException` or restore the flag. On timeout or interruption, keep ownership of cleanup.

For every batch and group, `snapshot().activeAdmissions()` covers setup
through the initial handoff, including work run inline. Once the caller
starts waiting for results or cleanup, even a race or a combined batch
has left admission. `inFlight()` adds admissions and undrained runs, so
one run can count twice during startup.

Quiescence also requires all internal services to accept shutdown. If a
service stalls or refuses shutdown, treat a timed-out wait as incomplete
cleanup. A failure during `close()` can reach the caller. A later service
failure in a completion callback leaves the task results intact.

```java
global.close();
if (global.awaitQuiescence(Duration.ofSeconds(30))) {
    httpExecutor.shutdown();
    databaseExecutor.shutdown();
} else {
    LOGGER.warn("Still draining {}", global.snapshot());
}
```

## Cancellation and nested batches <a id="nested"></a>

Nested calls inherit cancellation and the earliest applicable deadline.
If a group has 100 ms left, a nested batch asking for 200 ms still has at most
100 ms. Even a batch started by code still running after its outer result
settled keeps the original cutoff. For a nested group, call `deadlineNanos()`
on its `TaskGroupResult` to read the effective cutoff, even if the enclosing
budget has already expired.
A blocking adapter that exhausts this budget cannot restart the wait.
If a timed wait gets no result and a request has already cancelled the scope,
the adapter throws cancellation even if its own timeout has also elapsed.
If a sibling's shorter deadline cancels the group while your task still has
time left, an unsuccessful wait or `Checkpoints.checkSleep` throws cancellation
even when the timer callback is late.
Keep blocking parents off pools their children need.

Where you set a **shorter** timeout matters under both join policies.

- Give a group member 30 ms with `TaskOptions.timeout` and a timeout there
  stops the group. Under `AWAIT_ALL`, even a failed member releases its timer
  so the others keep their budget. If the group has already accepted a timeout,
  a member returning a value can keep that value, but the group skips the combine.
- Give a batch **inside** that member 30 ms and the member can handle the
  batch's timeout and continue within its remaining budget.

Use the [cancellation table](reference/cooperative-cancellation.md#cancellation-sources) to distinguish a request signal, an inherited deadline and a sibling failure.

### Cancel when a request completes <a id="request-cancellation"></a>

```java
SettableFuture<Void> disconnect = SettableFuture.create();
onClientDisconnect(() -> disconnect.set(null));
TaskBatchResult<Price> prices = par.batch("prices", Duration.ofSeconds(3))
        .cancelOn(disconnect)
        .map(skus, this::fetchPrice)
        .runAll();
```

**Any completion** of the signal requests cancellation of the whole scope, including the combine. If only disconnects should stop work, use a dedicated signal per request. Set `cancelOn` before `map` or the first group member.

If registering the signal throws, the call releases its prepared work and rethrows the original exception. The library leaves the signal under your control.

If a custom worker throws `SecurityException` from `interrupt()`, completing
the signal can still return normally. Check the [cancellation logs](reference/diagnostics.md#library-logging).
If an `Error` escapes a direct listener as the same task settles, look for
a separate record for the listener. The scope handles failures from other
workers independently.

After attempting the remaining cancellations, the scope rethrows the first
`Error` or checked exception that escapes delivery. It preserves the original
exception object. The library makes a best-effort log entry for each later failure. The signal
implementation decides which listener exceptions reach the caller completing
the signal.

If nested work runs inline, cancellation attempts its active resource aborts
before interrupting the shared worker through an enclosing wait. This order
covers registrations completed before the abort pass began. If you are still
registering a callback, the interrupt can arrive first.
If startup fails during cancellation, the submitting thread can run any remaining
`Checkpoints.onCancellation` callbacks before interrupting workers. Each registration
runs at most once. Keep callbacks short and independent of the submitting thread.

### Read nested results inside an execution <a id="nested-reads"></a>

```java
TaskBatchResult<Report> reports = cpuPar.batch("reports", Duration.ofSeconds(5))
        .map(customers, customer -> {
            List<Order> orders = dbPar.batchInheriting("orders")
                    .map(customer.orderIds(), this::loadOrder)
                    .runAll()
                    .valuesOrThrow();
            return Report.of(customer, orders);
        })
        .runAll();
```

When an `orders` checkpoint detects the shared deadline first, `reports` already
recognizes the timeout by the time the checkpoint throws. An exception from an
independently cancelled inner batch can still count as a failure in `reports`.
For partial results, [handle individual outcomes](#task-future-attribution).

## Diagnose problems <a id="diagnose"></a>

For stalled requests, inspect [executor dependencies and completion logs](reference/diagnostics.md).

## Purge cancelled queue entries

Cancelled entries may still occupy queue space. The owner of a physical `ThreadPoolExecutor` can call `purge()`. Wrappers manage their own queue entries. Purging cannot stop running work.

## General-purpose queues

For `DrainingBlockingQueue` and `ResizableBlockingQueue`, see the separate [blocking-queues](https://github.com/monadrome/blocking-queues) dependency.

## Bind inputs to a scope <a id="scope-inputs"></a>

[Bind a key](#scope-keys) · [Configure members](#group-bindings) · [Choose inheritance](#input-inheritance) · [Revoke access](#binding-lifetime) · [Save a snapshot](#capture-inputs)

**Prefer explicit parameters, favor scoped bindings, and support transparent context propagation.**

- Pass an account ID directly to the function that loads the account.
- When several tasks and the services they call need the same tenant ID, bind it once
  with [`ScopeLocal`](#scope-keys). You can [choose which keys a child inherits](#input-inheritance).
- If an integration already reads a trace ID from `TransmittableThreadLocal` (TTL),
  it can keep doing so. The library captures TTL separately for each task it prepares.
  Filtering scope inputs with `inheritOnly` or `inheritNone` leaves TTL propagation unchanged.

A request helper can configure a group or a batch before you declare work. Use
`ScopeStart<?>` if the helper only needs to update settings. Return the concrete start
stage to keep chaining. Only the batch offers `parallelism`, and only the group offers
`par` and `adopt`.

```java
static <S extends ScopeStart<S>> S forRequest(S start, ScopeContext request) {
    return start.baseContext(request).closeGrace(Duration.ofMillis(50));
}
```

### Bind and read a `ScopeLocal` <a id="scope-keys"></a>

In 0.7.0-SNAPSHOT, keep the same typed key at declaration and lookup. This batch shares
one tenant across every window. Race candidates and the batch combiner see the same bindings.

```java
static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
static final ScopeLocal<String> CURRENCY = ScopeLocal.named("currency");

TaskBatchResult<String> load(Par par, List<String> ids, String tenant) {
    return par.batch("accounts", Duration.ofSeconds(3))
            .binding(TENANT, tenant)
            .parallelism(8)
            .map(ids, id -> TENANT.get() + "/" + id)
            .runAll();
}
```

Use a nonblank name safe to show in exceptions. Two calls to `ScopeLocal.named("tenant")`
create independent keys. For a missing key, including outside a task, `TENANT.get()`
throws `NoSuchElementException` and `TENANT.find()` returns `Optional.empty()`.

### Give group members different inputs <a id="group-bindings"></a>

For a group, bind inputs before the first member. Here the audit inherits just the
group's trace. The combine reads the group's tenant. Use a registered `par` with
capacity for the [combine](#batch-combine).

```java
TaskKey<String> price = TaskKey.named("price");
TaskKey<String> audit = TaskKey.named("audit");
TaskKey<String> receipt = TaskKey.named("receipt");
TaskOptions traceOnly = TaskOptions.inheritTimeout().inheritOnly(TRACE);
ScopeContext order = ScopeContext.empty()
        .with(TENANT, "shop-A").with(TRACE, "incoming").with(CURRENCY, "USD");

TaskGroupResult<String> result = forRequest(runtime.group("checkout", Duration.ofSeconds(3)), order)
        .binding(TRACE, "r42")
        .par(price, par, TENANT::get)
        .par(audit, par, traceOnly, () -> TRACE.get() + "/" + TENANT.find().orElse("-"))
        .combine(receipt, par, values -> TENANT.get() + "/" + values.valueOf(audit))
        .runAll();
String label = result.terminalValueOrThrow();  // "shop-A/r42/-"
```

### Choose which inputs to inherit <a id="input-inheritance"></a>

On a group or batch start, `BatchOptions`
or `TaskOptions`, the last source choice wins. Each member and the combine applies
its own options to the group independently. Compare these options for the order above.

| Member inputs | Trace | Tenant | Currency |
|---|---|---|---|
| `inheritAll()` (default) | `r42` | `shop-A` | `USD` |
| `inheritNone()` | absent | absent | absent |
| `inheritOnly(TRACE)` | `r42` | absent | absent |
| `inheritExcept(TENANT)` | `r42` | absent | `USD` |
| `baseContext(order.without(TENANT))` | `incoming` | absent | `USD` |

`inheritExcept(TENANT)` also admits new keys the group may add later. The key lists
are copied immediately. `inheritOnly(TRACE).inheritExcept(TENANT)` admits currency
too. To filter a saved snapshot, apply `select` or `without` to the snapshot itself.

**Explicit bindings always win.** The last `binding` for a key overrides the source
in either order. Both `binding(TRACE, "r42").inheritNone()` and
`inheritNone().binding(TRACE, "r42")` leave just the trace. Even `baseContext(order)`
keeps explicit bindings.

A nested group or batch inherits from the task enclosing `runAll()` or `raceK(k)`,
even with an explicit timeout. It cannot recover a key its parent omitted.
An adopted future keeps its own environment. Input settings leave deadlines,
cancellation and TTL propagation unchanged. An unrelated executor does not capture them.

### Limit access with `revokeBindingsOnClose` <a id="binding-lifetime"></a>

By default, bindings remain available through
user cleanup, even if the [scope returns before the task exits](#cleanup). To cut off
later lookups, call `revokeBindingsOnClose()` before the first member or `map`, or set
it on `BatchOptions`. Each run revokes its own bindings after bounded cleanup and
before the terminal call returns or throws. Cancellation and result settlement alone
leave them readable.

This includes bindings introduced by `binding` or `baseContext` on that run and its
group members and combine. Inherited bindings keep their original owner. If that
owner revokes a binding, `get()` and `find()` both throw `IllegalStateException`,
even in a descendant. No previous value or fallback takes its place. A read racing
close may see the value or throw. Rebinding even the same object creates a new binding.

### Save a snapshot with `ScopeContext.capture` <a id="capture-inputs"></a>

`ScopeContext.capture()` takes a consistent, shallow snapshot
of live inputs. It omits revoked bindings and is empty outside a task. Earlier snapshots
stay readable after close. `order.get(TRACE)`, `order.orElse(TRACE, "-")` and
`order.contains(TRACE)` read only the snapshot. `with`, `without` and `select` leave
the original unchanged. Keys, values and snapshot fallbacks must be non-null.

Revocation cannot recall references already read. Keep resources alive until all
users exit. Avoid caching options or snapshots that hold request values.

A `CompletableFuture` callback may run on the same thread under a different task.
Suppose task A registers `thenApply` and task B completes the future. If B runs the callback
inline, `TRACE.get()` reads B's trace. If the future was already complete, A may run it
immediately and see A's trace. To use A's trace in both cases, save just that binding
when A calls `tag`. Reading the snapshot leaves the active task unchanged.

```java
CompletableFuture<String> tag(CompletableFuture<String> source) {
    ScopeContext registered = ScopeContext.capture().select(TRACE);
    return source.thenApply(value -> registered.get(TRACE) + "/" + value);
}
```

## Integration recipes

### MDC (SLF4J) <a id="mdc"></a>

MDC uses thread-local storage. Carry diagnostic fields in a TTL, install them in MDC inside
each task and restore both sets of bindings for nested or inline work.

```java
import com.alibaba.ttl.TransmittableThreadLocal;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.MDC;

public final class MdcBridge {
    private static final TransmittableThreadLocal<Map<String, String>> FIELDS =
            new TransmittableThreadLocal<>();

    private MdcBridge() {}

    public static <R> R withFields(Map<String, String> fields, Supplier<R> submission) {
        Map<String, String> previous = FIELDS.get();
        FIELDS.set(fields);
        try {
            return submission.get();
        } finally {
            if (previous == null) FIELDS.remove();
            else FIELDS.set(previous);
        }
    }

    public static <R> R inExecution(Supplier<R> taskCode) {
        Map<String, String> fields = FIELDS.get();
        Map<String, String> previousMdc = MDC.getCopyOfContextMap();
        try {
            if (fields != null) fields.forEach(MDC::put);
            return taskCode.get();
        } finally {
            if (previousMdc == null) MDC.clear();
            else MDC.setContextMap(previousMdc);
        }
    }
}
```

```java
TaskBatchResult<Account> batch = MdcBridge.withFields(
        Collections.singletonMap("traceId", traceId),
        () -> httpPar.batch("accounts", Duration.ofSeconds(3))
                .map(accountIds, id -> MdcBridge.inExecution(() -> fetchAccount(id)))
                .runAll());
```

If a filter already sets the same TTL, only `inExecution` is needed. Library-managed
tasks propagate TTL without an agent. Wrap direct submissions to the pool yourself.

### More integration recipes

- <a id="direct-callbacks-with-context-propagation"></a>[Propagate context to callbacks](recipes.md#callbacks)
- <a id="opentelemetry"></a>[Trace work with OpenTelemetry](recipes.md#tracing)
- <a id="client-timeouts"></a>[Set client timeouts](recipes.md#timeouts)
- <a id="metrics-callbacks"></a>[Measure outcomes, scope sizes and task timings, diagnose calls that throw with `recordScopeLifecycleMetrics()` and bind Micrometer](recipes.md#metrics)
- <a id="guava-and-completablefuture-interop"></a>[Bridge Guava and CompletableFuture](recipes.md#futures)
- <a id="resilience4j-sentinel-and-spring"></a>[Add retries, traffic limits or Spring shutdown](recipes.md#frameworks)

## Operational rules

Before deploying, [test the real executor and client boundaries](testing/testing-your-code.md), including what happens after a timeout.
