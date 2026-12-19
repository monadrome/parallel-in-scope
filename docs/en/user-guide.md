# User Guide

This guide follows development. For `0.6.0` see the [stable guide](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md).

Use [`map`](#batch) for a collection, [`raceK`](#race-k) for interchangeable replies and
[a task group](#task-group) for different named operations. Each call blocks and returns
frozen results that need no close.

## 5-Minute Quickstart <a id="quickstart"></a>

Add the stable release to your Maven project's `<dependencies>` (Java 8+).

```xml
<dependency>
  <groupId>io.github.monadrome</groupId>
  <artifactId>parallel-in-scope</artifactId>
  <version>0.6.0</version>
</dependency>
```

Run this in `main`. The [complete program with imports](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/README.md#quick-example)
also labels the output.

```java
ExecutorService pool = Executors.newFixedThreadPool(4);
ParRuntime runtime = ParRuntime.builder()
    .register(ParId.of("io"), pool)
    .defaultPar(ParId.of("io"))
    .build();
try {
    TaskBatchResult<Integer> result = runtime.defaultPar().map(
        Arrays.asList(1, 2, 3, 4), n -> n * n,
        BatchOptions.timeout("squares", Duration.ofSeconds(5)).parallelism(2));
    System.out.println(result.valuesOrThrow());
} finally {
    runtime.close();
    pool.shutdownNow();
}
```

Expect `[1, 4, 9, 16]`. Two items can be in flight at a time. `map` waits for the results,
then `valuesOrThrow()` reads them in input order. The first failure cancels unfinished work.
Handle checked exceptions in the mapper, for example by wrapping `IOException` in `UncheckedIOException`.

Set an explicit timeout for a top-level batch. Inside a task, `BatchOptions.inheritTimeout("squares")`
can reuse the enclosing deadline. In an application, reuse the runtime and close it at shutdown.

For different operations such as loading a user and an account together, use a
[one-shot group](#task-group). The [interactive demo](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)
shows how failure, deadlines and the submission window interact.

## Build the execution topology

Create one `ParRuntime` at application startup. Pass it or its executor bindings (`Par`) to
the components that need them. The library has no global instance.

```java
ParRuntime global = ParRuntime.builder()
        .register(ParId.of("database"), databaseExecutor)
        .register(ParId.of("http"), httpExecutor)
        .defaultPar(ParId.of("http"))
        .build();

Par httpPar = global.par(ParId.of("http"));
Par databasePar = global.par(ParId.of("database"));
```

`ParId` is immutable and rejects null or blank names. It preserves case and whitespace.
`Par.id()` returns the lookup key. Two keys can share one physical executor, identified by
object reference. `build()` freezes bindings and policies. `par(id)` rejects unknown keys.

[Register physical pools](reference/executor-registration.md) so the runtime can inspect
rejection policies. Avoid rejection handlers that silently drop tasks. The application owns
queue cleanup and pool shutdown.

## Execute a batch <a id="batch"></a>

```java
TaskBatchResult<Account> batch = httpPar.map(
        accountIds, this::fetchAccount,
        BatchOptions.timeout("accounts", Duration.ofSeconds(3))
                .parallelism(8)
                .closeGrace(Duration.ofSeconds(1)));
List<Account> accounts = batch.valuesOrThrow();
```

- Even for null or empty input, `map` requires a non-null mapper and options, a valid
  deadline source and an open runtime. Such input then succeeds with no results. Null
  elements fail before execution. Keep non-concurrent collections unchanged while `map`
  takes its shallow immutable snapshot.
- The mapper is a JDK `Function` and may return null. Handle checked exceptions inside it or use
  a one-member group for a `Callable`.
- Choose `BatchOptions.timeout(name, positiveDuration)` or, inside a task,
  `BatchOptions.inheritTimeout(name)`. The enclosing deadline caps either choice.
- `valuesOrThrow()` calls `orThrow()` to check the elements in input order. It returns all
  values, throws the [first failure](#scope-termination) or throws `CancellationException`
  if an element was cancelled and none failed. For partial results read `results()`. For counts
  and the first failure use `terminationKindCounts()` and `failedTaskResult()`.

### Limit submissions <a id="submission-window"></a>

With 100 inputs and `parallelism(8)`, at most eight submitted tasks are outstanding, including
queued work. Each completion frees a slot, so slower tasks slow submission automatically.
The rest stay outside the pool but are already cancellable. Acquiring a semaphore inside a
worker would leave the backlog in the pool.

Choose a window that fits downstream capacity. The default (`Integer.MAX_VALUE`, capped at batch
size) permits submitting everything at once. A nonpositive value throws `IllegalArgumentException`.

An executor handoff failure yields `SUBMISSION_REJECTED` with a `SubmissionException` retaining
the cause, even an `Error`. If an executor attaches a completion listener and then rejects
the task, an error from that listener leaves the rejection intact. The batch reports the
same rejection for the remaining unsubmitted elements. Validation and closed-runtime
errors throw directly.

Choose queueing and rejection policies on the [registered executor](reference/executor-registration.md).
This pool can buffer up to 64 commands across callers. The window limits this batch to four
submitted, unfinished elements.

```java
ThreadPoolExecutor cpuPool = new ThreadPoolExecutor(
        4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64));

ParRuntime global = ParRuntime.builder()
        .register(ParId.of("cpu"), cpuPool)
        .build();

TaskBatchResult<Score> scores = global.par(ParId.of("cpu")).map(
        records, this::score,
        BatchOptions.timeout("score", Duration.ofSeconds(5)).parallelism(4));
```

For direct handoff use a `SynchronousQueue`. If no worker is waiting to receive a task, the
pool tries to grow or invokes its rejection handler. This applies to every submission, including
refills. A completing worker may submit the next element before it can accept work again.
Even a window of one can then hit rejection on a one-worker pool.

Keep synchronous waits outside pools the awaited work needs. For a single final operation,
call [`mapAndCombine`](#batch-combine) from outside the pool and give the combine its own
buffered executor. The last element's worker can submit the combine before returning to the
pool. On the same one-worker handoff pool this can yield `SUBMISSION_REJECTED` even after
every element succeeds. The combine guard also rejects an inline attempt by `CallerRunsPolicy`.
Check [observed waits](reference/diagnostics.md) in integration tests.

### Let every element finish <a id="join-policy"></a>

`JoinPolicy.FAIL_FAST` cancels unfinished siblings, including unsubmitted work, on the first
failure. For independent outcomes, such as one quote per SKU, use `AWAIT_ALL`.

```java
TaskBatchResult<Quote> quotes = quotePar.map(
        skus, this::quote,
        BatchOptions.timeout("quotes", Duration.ofSeconds(5))
                .parallelism(8)
                .joinPolicy(JoinPolicy.AWAIT_ALL));
Map<TaskTermination.Kind, Integer> counts = quotes.terminationKindCounts();
```

A failure stays `FAILED` with its `FailureCause` and the window keeps advancing. A broad
`catch` returning a fallback would count that failure as success and could swallow cancellation.
A deadline, `cancelOn` or enclosing cancellation still stops unfinished work. For example, a
deadline after a failure gives remaining tasks `DEADLINE_EXCEEDED` while the scope and `orThrow()`
still report the first failure in input order. Nested scopes choose their own join policy.

### Take the first k successes <a id="race-k"></a>

Use `Par.raceK` when any `k` replies will do. The `k`th success wins
the race and triggers cancellation of the rest, interrupting running tasks.

```java
BatchRaceResult<Reply> race = replicaPar.raceK(
        2, replicas, this::readReplica,
        BatchOptions.timeout("read", Duration.ofMillis(200)));
List<Reply> replies = race.winnerValuesOrThrow();   // exactly two, in acceptance order
```

- Choose `1 <= k <= inputs.size()`. Each position counts separately, including repeated values
  and successful nulls. `parallelism` can be smaller than `k`. Staggered starts belong in the
  client. The race controls stopping, so it rejects `JoinPolicy.AWAIT_ALL`.
- Failures, rejections and cancellations are misses. The first miss that makes `k` unreachable
  decides the race with its own cause. A deadline, `cancelOn` or enclosing cancellation that
  wins first ends the race as `CANCELLED`.
- A win leaves the race `SUCCESS` and cancels unfinished candidates with `QUORUM_REACHED`.
  The decision stops new submissions even while the initial window is filling.
  A handoff already in progress can still reach the executor.
  Read `winnerIndices()` in acceptance order. `results()` is in input order and may contain
  extra successes that beat cancellation. Check `executionExitConfirmed()` before releasing
  shared resources.

### Combine a batch into one result <a id="batch-combine"></a>

Use `mapAndCombine` for a nonempty batch and a final computation under one deadline,
admission and cancellation policy.

```java
BatchCombinedResult<Price, Report> run = ioPar.mapAndCombine(
        ids, this::loadPrice,
        BatchOptions.timeout("prices", Duration.ofSeconds(3)).parallelism(8),
        cpuPar, this::buildReport);
TaskBatchResult<Price> elements = run.batchResult();
Report report = run.terminalValueOrThrow();
```

The caller captures the combine's Alibaba TransmittableThreadLocal (TTL) context and binds its
deadline with the batch. Only after every element succeeds does the library submit it once to
its own `Par` in the same runtime. A `Combiner<List<@Nullable E>, C>` receives values in input
order, including nulls, and may throw checked exceptions.

`terminalResult()` records a skipped combine's cancellation (for example `DEADLINE_EXCEEDED`)
or a rejected handoff (`SUBMISSION_REJECTED`). With `AWAIT_ALL`, a failed element cancels the
combine with `ABORTED_BY_FAIL_FAST` once the elements settle. `terminalValueOrThrow()` checks
elements first so this cancellation cannot hide the failure. The combined result's
`executionExitConfirmed()` and `unexitedExecutions()` cover both stages.

Suppose every price task succeeds and the `cancelOn` signal first fires during the combine.
If it cancels the combine, `elements.termination()` reports `CANCELLED` with reason
`CANCELLED_BY_CALLER`, but `elements.orThrow()` succeeds and `elements.valuesOrThrow()` returns
all prices. Use `run.orThrow()` or `run.terminalValueOrThrow()` to check the combine too.
For an earlier cancellation, check `elements.results()` for each task’s outcome.

## Execute a heterogeneous task group <a id="task-group"></a>

Declare and run a group on the same thread. Only `runAll()` starts the timeout, captures TTL,
installs timers and submits work. It consumes the draft once. Stale stages, duplicate names
(including the combine), entries from other runtimes and reuse of the draft are rejected.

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

Reuse the **same key object** for declaration and lookup. Even a same-named `TaskKey<User>` is
unknown and throws `IllegalArgumentException`, including on an empty group or a null-valued
slot. Keys can be `static final` and shared across runs. Results and execution IDs stay per run.
The compiler checks `T`, including `TaskKey<List<Order>>`. Raw types and unchecked casts bypass
that check and there is no runtime type check.

| Read | What you get |
|---|---|
| `result.resultOf(key)` | Typed `ImmediateResult<T>` for a member or combine, including failure or cancellation |
| `result.resultOf(name)`, `result.resultAt(index)` | Member `ImmediateResult<?>` by name or zero-based declaration position |
| `result.valuesOrThrow()` | Immutable `GroupValues` on group success. `valueOf(key)` reads a typed, possibly null member. `valueOf(name)` and `valueAt(index)` return `Object` |
| `result.terminalResult()` | Combine result, null only if no combine was declared. A successful null has a result container |

Without a combine, `runAll()` returns `TaskGroupResult<Void>`. Even an empty group returns a
member snapshot of size zero. `terminalValueOrThrow()` requires a combine. A failed combine makes
aggregate reads throw but individual successes remain readable.

**Deadlines and failures.** `groupInheriting(name)` requires an enclosing task at execution.
`TaskOptions` can shorten member or combine deadlines. Under either join policy, a group or member
timeout, `cancelOn` or enclosing cancellation stops all unfinished members.

By default (`FAIL_FAST`), a failed or directly cancelled member cancels its siblings.
For independent work, such as stopping subsystems, set `.joinPolicy(JoinPolicy.AWAIT_ALL)`
before the first member. Each keeps its own outcome in `results()`. If any member did not
succeed, the combine is cancelled with `ABORTED_BY_FAIL_FAST` when the last member settles.

### Three or more members

Add `.par(orderKey, httpPar, () -> loadOrder(userId))` before `combineValues` and read
`values.valueOf(orderKey)` alongside the other values. Adding or reordering members preserves
the result type. `GroupValues` keeps declaration order and key identities.

`combine` and `combineValues` are equivalent. The latter makes the keyed input explicit.
Both receive a non-null member snapshot excluding the combine itself, run only after every
member succeeds and have their own scoped execution and TTL snapshot. A direct executor is
supported. A `ThreadPoolExecutor` rejection handler may never run the combine inline.

### Adopt futures already in flight <a id="adopted-futures"></a>

Use `adopt(key, future)` for a finite Guava future, such as an HTTP call, a
`ListeningExecutorService` submission or a `FluentFuture` chain. It shares the group's
policies and typed reads. The group submits no execution and replays no TTL for it.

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

**Ownership.** Adopt a future once per group. From `runAll()` the group owns cancellation.
If admission fails, the group requests cancellation of every adopted future and rethrows the
admission error. Check `getSuppressed()` on that error for additional cleanup failures.
Exceptions thrown by a source's `cancel` call are logged separately.
A stale stage or wrong thread leaves the sources untouched.
Group cancellation calls `cancel(true)` on unfinished sources. Cancelling one yourself counts as
direct member cancellation and triggers fail-fast under the default policy. Success passes through
and failure retains the original throwable in `FailureCause`.

If a future throws while the group attaches its completion listener, the member keeps any
result or cancellation it has already published. Otherwise the member reports `SUBMISSION_REJECTED` and the group requests
`cancel(true)` on that source. Check the member failure's `getCause()` for the original error.
Under `AWAIT_ALL` the remaining members still run. A source that refuses cancellation and all
completion listeners can prevent the runtime from reaching quiescence.

**Shared futures.** If several requests share a cache lookup, adopting its future directly
lets one request's timeout cancel the lookup for everyone. Give each group its own Guava
wrapper around the shared future.

```java
ListenableFuture<Profile> shared = profileCache.getOrLoad(userId);
TaskGroupResult<Void> request = global.group("profile", Duration.ofSeconds(2))
        .adopt(profileKey, Futures.nonCancellationPropagating(shared))
        .runAll();
```

If the group times out during the lookup, it cancels only its wrapper. Other callers can
still receive the result. Cancelling `shared` cancels all pending wrappers.
`request.executionExitConfirmed()` can be true while the lookup is still running because
the group tracks the wrapper.

**Scheduling.** Use one group per tick. `ListenableScheduledFuture` overloads always throw
`UnsupportedOperationException`. For a one-shot scheduled result, pass a `ListenableFuture`
reference. General overloads reject a detectable periodic `RunnableScheduledFuture` before
changing the draft or cancelling the source. Wrapping or widening a periodic source to hide its
type cannot make it safe.

**Resources.** The group never closes a returned value, even on sibling failure or late success.
The producer or recipient owns it. For adopted work `executionExitConfirmed()` covers source
settlement only. External cleanup may continue. A source still unsettled at return appears in
`unexitedExecutions()`.

Register intermediate resources with `ClosingFuture` and adopt `finishToFuture()` to start
cleanup on success, failure or cancellation.

```java
ListenableFuture<Profile> profile = ClosingFuture.from(client.get("/profile"))
        .transform((closer, response) -> {
            closer.eventuallyClose(response, closingExecutor);
            return response.readProfile();
        }, executor)
        .finishToFuture();
```

`ClosingFuture.from(future)` alone leaves the value open. Give each resource one closing owner.

**Wait diagnostics.** Use `adopt(key, producerPar, future)` only if that executor completes
the future. A nested group then records the wait in the [executor dependency report](reference/diagnostics.md#observe-nested-work).
A task on `io` waiting for another task queued behind it on `io` can form a self-loop and time out.
Omit the producer and the runtime records no such wait.

<a id="read-task-attribution-from-a-future"></a>

## Immediate results <a id="task-future-attribution"></a>

`ImmediateResult<T>` is a shallowly immutable value or throwable. Reads never wait or consume
the caller's interrupt. `termination()` classifies each task independently.

| `TaskTermination.Kind` | `fold` receives |
|---|---|
| `SUCCESS` | The value, possibly null. Only this branch makes `successful()` true |
| `FAILED` | A `FailureCause` distinguishing user failure from submission rejection and preserving the cause |
| `CANCELLED` | A `CancellationReason`, including `ABORTED_BY_FAIL_FAST` for cancelled siblings |

`fold` requires all three handlers and returns the selected handler's result.

```java
Price price = batch.results().get(i).fold(
        value -> value,
        failure -> {
            LOGGER.warn("price failed for {}", sku, failure.cause());
            return Price.UNKNOWN;
        },
        reason -> Price.UNKNOWN);
```

Count failures with `result.failureCause() != null`. For cancellation, read
`result.cancellationReason()`. For example, a replica cancelled after a [race](#race-k)
is won reports `QUORUM_REACHED` even though the race succeeded.

`throwable()` returns null on success. Both failure and cancellation carry a throwable,
which `valueOrThrow()` preserves as the cause of `ExecutionException`. The `failed` and
`cancelled` factories preserve the supplied object. A task can throw `CancellationException`
as a user failure, and a cancelled result can carry a different exception type.

**When upgrading to 0.7**, replace `ImmediateResult.failure()` with `throwable()` and recompile.
For the method reference in the [0.4 migration guide](migration-v0.4.md), use
`ImmediateResult::throwable`. Keep `ScopeTermination.failure()` and
`TaskExitObservation.failure()` unchanged.

**Before compensating**, assume any unsuccessful task may have run. Track side effects with
idempotency keys or reconciliation. Confirm exit with `executionExitConfirmed()` for the direct
scope or a non-null [exit observation](reference/diagnostics.md#completion-snapshots) for one
task (`completions().get(i)` or `members().get(name)`).

### Scope termination

`ScopeTermination` describes the whole run. `SUCCESS` carries no payload. `FAILED` carries
`failureCause()`, the original `failure()` and, if known, `failedTask()`. `CANCELLED` carries
`cancellationReason()`. Accessors return null outside their branch. Only `SUCCESS` makes
`successful()` true.

For `map` and groups, a recorded failure outranks cancellation. Choose the first failure in
input or declaration order, with the combine last, regardless of completion order.
`failedTaskResult()`, a group's `failedTaskName()` and `orThrow()` agree. The failed group
result may be the combine, which is absent from `results()`. Without a failure, a directly
cancelled member can give the group `CANCELLED_BY_MEMBER`. Otherwise the committed cancellation
source determines the reason. [Races](#race-k) have their own decision rule.

`orThrow()`, `valuesOrThrow()` and `terminalValueOrThrow()` rethrow unchecked failures,
wrap checked failures in `CompletionException` and throw `CancellationException` if a task
checked by that read was cancelled and none failed. See the [batch example](#batch-combine).

```java
ScopeTermination termination = batch.termination();
if (termination.kind() == ScopeTermination.Kind.FAILED) {
    LOGGER.warn("batch failed in {}", termination.failedTask(), termination.failure());
} else if (termination.kind() == ScopeTermination.Kind.CANCELLED) {
    LOGGER.info("batch ended with {}", termination.cancellationReason().kind());
}
```

For Guava listeners, [adapt the frozen result](#guava-and-completablefuture-interop).

## Interruption and cleanup

`map` and `runAll` wait through caller interruption, including during cleanup, and restore the
flag on return. They run even if the flag was already set. Check `Thread.currentThread().isInterrupted()`
before or after the call if your policy requires stopping. Deadlines, fail-fast, parent
cancellation, worker interruption and checkpoints remain active.

Use [`cancelOn`](#request-cancellation) to stop work from outside. To react **only** to
cancellation of a wrapper future, forward just that event.

```java
SettableFuture<Void> stop = SettableFuture.create();
outerFuture.addListener(() -> {
    if (outerFuture.isCancelled()) {
        stop.set(null);
    }
}, MoreExecutors.directExecutor());
par.map(ids, this::fetch, BatchOptions.timeout("fetch", timeout).cancelOn(stop));
```

A worker cannot return to the pool with a cancellation interrupt still in flight. This protects
the next task. Execution exit alone does not prove thread handoff has finished. A direct executor
or `CallerRunsPolicy` may run work inline before the caller waits. Inline work restores the
entry flag and can lose an external interrupt received meanwhile. A blocking executor handoff,
task or resource close can exceed the deadline.

**Cleanup budget.** After results settle, the library waits for exit for up to `closeGrace`.
Zero skips the wait. The default uses the remaining execution budget, which is zero at timeout.
Set an explicit grace to wait after a timeout. Interruption neither resets nor skips the budget.

**Resource ownership.** `executionExitConfirmed()` is frozen at return. It covers direct
elements, members and the combine through `finally`, or confirmation that they could never
start. Check [adopted sources](#adopted-futures) and nested calls separately. For missing exits
`unexitedExecutions()` gives names and counts without a separate warning.

Keep task-local resources inside the task.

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

Retain shared resources until **every user** exits. A nested call can outlive its parent.
If confirmation is missing, arrange later cleanup. The library cannot close captured or
returned objects, manage external work or force a task to stop. Java's primary and suppressed
exception rules apply. [Late failures](reference/cooperative-cancellation.md#logging-after-cancellation)
are logged with task identity and leave a settled cancellation unchanged.

### Application shutdown

`close()` is idempotent. It rejects new work immediately and lets admitted runs drain before
shutting down internal timer and timeout services. It never waits for exit or shuts down
registered pools.

```java
runtime.close();
if (runtime.awaitQuiescence(Duration.ofSeconds(30))) {
    httpExecutor.shutdown();
    databaseExecutor.shutdown();
} else {
    LOGGER.warn("Still draining {}", runtime.snapshot());
}
```

- Call `close()` first. `awaitQuiescence` needs a closed runtime, drained admissions and futures,
  execution exit and service shutdown. It returns false on timeout. A nonpositive timeout checks
  once. Interruption takes precedence even on that check. Propagate `InterruptedException` or
  restore the flag and follow your shutdown policy.
- On timeout or interruption the application still owns cleanup. Decide whether to keep waiting
  or escalate (for example `shutdownNow()`). An interrupt cannot guarantee exit.
- `inFlight()` counts admissions in setup and undrained batches. It can reach zero while
  cancelled tasks unwind. `snapshot()` adds the closed flag and unexited signals to those
  counts. The fields are sampled independently, so use them for logging only.

## Cancellation and nested batches

Nested `map` and `runAll` calls inherit cancellation and the earliest applicable deadline.
Task preparation captures TTL bindings. Workers replay them and restore their prior bindings.
Ordinary `ThreadLocal` values stay on their thread. Put concurrent work in the same group.
There is no running member handle. Cancelling a wrapper future cannot confirm inner execution exit.

### Cancel when a request completes <a id="request-cancellation"></a>

Use a caller-owned `ListenableFuture<?>` as a request-disconnect input. Completion in any way —
success, failure, or cancellation — cancels the whole batch or group, including a `mapAndCombine`
terminal, and interrupts running executions exactly as a deadline or fail-fast does; there is no
non-interrupting variant. The library never completes or cancels the source.

```java
SettableFuture<Void> disconnect = SettableFuture.create();
onClientDisconnect(() -> disconnect.set(null));
TaskBatchResult<Price> prices = par.map(
        skus,
        this::fetchPrice,
        BatchOptions.timeout("prices", Duration.ofSeconds(3)).cancelOn(disconnect));
```

Declare a group's input once on `GroupStart`, before its first member. `TaskOptions` deliberately has
no member-level `cancelOn`: request cancellation belongs to the whole scope, not to an independent
member policy.

```java
TaskGroupResult<Void> prices = runtime.group("prices", Duration.ofSeconds(3))
        .cancelOn(disconnect)
        .par(TaskKey.<Price>named("price"), par, () -> fetchPrice(sku))
        .runAll();
```

- The first cancellation to commit wins among the request, an ancestor and the deadline.
  When the request determines the scope outcome, `termination()` reports `CANCELLED_BY_CALLER`.
  Elements, members and terminal tasks cancelled by that scope report `CANCELLED_BY_PARENT_SCOPE`.
  Recorded failures take precedence for `map` and groups. A group also gives priority to a
  directly cancelled member (`CANCELLED_BY_MEMBER`) over a later request cancellation.
- Registration follows successful preparation and precedes binding and submission. An already
  complete source prevents even inline work. Empty batches and groups succeed without
  registration. `mapAndCombine` rejects empty input.
- Each run detaches its own listener link at normal termination. Options retain the source,
  so keep them request-scoped. Bounded cleanup still applies.

### Read nested results inside an execution <a id="nested-reads"></a>

`valuesOrThrow()` reads a frozen batch or group without waiting or declaring checked exceptions.

```java
TaskBatchResult<Report> reports = cpuPar.map(customers, customer -> {
    List<Order> orders = dbPar.map(customer.orderIds(), this::loadOrder, BatchOptions.inheritTimeout("orders"))
            .valuesOrThrow();
    return Report.of(customer, orders);
}, BatchOptions.timeout("reports", Duration.ofSeconds(5)));
```

Let inner exceptions propagate. Wrapping `CancellationException` can turn cancellation into a
user failure. If the outer element was already cancelled it keeps that reason. If the outer
scope committed cancellation first and the execution then exits by cancellation exception, it
takes the outer reason (for example `DEADLINE_EXCEEDED` or `ABORTED_BY_FAIL_FAST`). An inner
cancellation alone, while the outer scope is active, counts as a user failure there.

A checkpoint that commits an inherited deadline gives the group and observing member or combine
`DEADLINE_EXCEEDED`. Elapsed time alone cannot reclassify a business cancellation exception.
For partial results, [fold individual outcomes](#task-future-attribution). Group members are
`Callable`s and can also propagate checked exceptions.

## Diagnose problems

For nested calls, inspect [executor dependencies and cycles](reference/diagnostics.md#observe-nested-work)
with `runtime.executorDependencyReport()`. The report includes handoff and opaque executors.
A nested call can select the same executor whether the child runs inline, runs on a second
worker or times out in the queue. A cycle can span requests and produces no automatic warning. For task
duration and outcome, [read final observations](reference/diagnostics.md#completion-snapshots).
[Configure a logging provider](reference/diagnostics.md#library-logging) to see warnings.
The `io.github.monadrome.parallelinscope.ExecutorDependencyGraph` logger warns if recording a dependency fails.

## Purge cancelled queue entries

Cancellation before execution releases the task's captures and slot. Its queue entry can still
take up capacity until dequeued, causing rejections. On a physical `ThreadPoolExecutor`, the
prepared future is the queued `RunnableFuture`, so its owner can call `pool.purge()`.
Wrapping executors must manage the objects they enqueue. Purge cannot stop running code.
The application owns any periodic cleanup and its shutdown.

## General-purpose queues

`DrainingBlockingQueue` and `ResizableBlockingQueue` are not part of this library. They live in the
standalone [blocking-queues](https://github.com/monadrome/blocking-queues) project
(`io.github.monadrome:blocking-queues`, package `io.github.monadrome.queues`), which documents
their usage and contracts. Declare that dependency directly if you use these queues.

## Integration recipes

### MDC (SLF4J)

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
        () -> httpPar.map(accountIds, id -> MdcBridge.inExecution(() -> fetchAccount(id)),
                BatchOptions.timeout("accounts", Duration.ofSeconds(3))));
```

If a filter already sets the same TTL, only `inExecution` is needed. Library-managed
tasks propagate TTL without an agent. Wrap direct submissions to the pool yourself.

### Direct callbacks with context propagation

Guava's `MoreExecutors.directExecutor()` can run a listener on the completion thread without
the registration context. Choose when to capture TTL.

| `ContextExecutors` factory | Captures | Reuse |
|---|---|---|
| `directContextExecutor()` | At each `execute`, invoking a configured copier once per command | Across requests |
| `registrationContextExecutor()` | Once at creation | Only within that registration context |

```java
Executor direct = ContextExecutors.directContextExecutor();
direct.execute(callback);
future.addListener(listener, ContextExecutors.registrationContextExecutor());
```

Both run inline and restore the execution thread's prior bindings. A shallow copier can still
share mutable contents. Use immutable values, copy-on-write or a deep copier for isolation.
With the TTL Java agent, `TtlExecutors.getTtlExecutor(MoreExecutors.directExecutor())` can
return the original executor unchanged. Then the copier never runs and changes such as `remove()`
leak back to the caller.

### OpenTelemetry

Capture the whole context, including baggage and custom keys, and make it current inside each task.

```java
Context parent = Context.current();
TaskBatchResult<String> batch = databasePar.map(ids, id -> {
    Span span = tracer.spanBuilder("load").setParent(parent).startSpan();
    try (Scope ignored = parent.with(span).makeCurrent()) {
        return load(id);
    } finally {
        span.end();
    }
}, BatchOptions.timeout("load", Duration.ofSeconds(3)));
```

The application supplies the OTel API. Setting a parent span alone omits baggage and custom
keys. Closing `Scope` restores the prior context. `span.end()` only ends the span. Create spans
inside the task and end them on exit, which can follow cancellation or synchronous return.
For nested calls recapture `Context.current()` inside the active scope. The library creates no
spans and the OTel agent may miss refills, combines or custom executors.

### Client timeouts

An interrupt can leave a socket read blocked. Configure connect and read timeouts for each call.

```java
String fetch(String url) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    connection.setConnectTimeout(1_000);      // client-side connect budget
    connection.setReadTimeout(2_000);         // client-side read budget
    try (InputStream in = connection.getInputStream()) {
        return new String(ByteStreams.toByteArray(in), StandardCharsets.UTF_8);
    } finally {
        connection.disconnect();
    }
}

TaskBatchResult<String> executions = httpPar.map(urls, url -> {
    try {
        return fetch(url);
    } catch (IOException failure) {
        throw new UncheckedIOException(failure);
    }
}, BatchOptions.timeout("fetch", Duration.ofSeconds(5)));
```

The read timeout bounds each wait. A full response or a blocking close may outlast the batch,
even after fail-fast, `cancelOn` or a decided race. For earlier cancellation, register the
[resource to abort](reference/cooperative-cancellation.md#on-cancellation).

### Metrics callbacks

Aggregate [frozen observations](reference/diagnostics.md#completion-snapshots) on the caller.

```java
TaskBatchResult<Account> batch = httpPar.map(accountIds, this::fetchAccount,
        BatchOptions.timeout("accounts", Duration.ofSeconds(3)));
for (TaskExitObservation<Account> completion : batch.completions()) {
    if (completion == null) continue;         // not confirmed published before return
    metrics.record(
            completion.taskName(),
            completion.termination(),
            completion.waitTime(),
            completion.executionTime());
}
```

Groups expose member observations by name in `members()` and the combine in `terminal()`.
`waitTime()` starts at preparation, so it includes waiting for a window slot or a combine's
inputs. Use executor metrics for queue depth.

### Guava and CompletableFuture interop

`ImmediateResult.asFuture()` returns an already completed `ListenableFuture`. `cancel` and
`isCancelled` return false. Both `get` overloads read immediately and preserve interruption.
Timed `get` validates `TimeUnit` and cannot time out. The static signatures still declare
checked exceptions.

Both failure and cancellation make `get()` throw `ExecutionException` with the stored
throwable as its cause. Both reach Guava's `onFailure`. The adapter alone cannot tell you
which occurred or why. An external future's cancellation flag also cannot tell you which
scope or deadline triggered it.

**To preserve the outcome**, pass the entire snapshot as the future's value. This future
succeeds even when the task was cancelled. Its consumer can still call `fold`.

```java
ImmediateResult<Account> result = batch.results().get(0);
ListenableFuture<ImmediateResult<Account>> snapshot = Futures.immediateFuture(result);
ListenableFuture<String> label = Futures.transform(snapshot, r -> r.fold(
        value -> value == null ? "No account" : value.displayName(),
        failure -> failure.kind().name(),
        reason -> reason.kind().name()), executor);
```

With `CompletableFuture`, use `CompletableFuture.completedFuture(result)` to keep the
snapshot. Be careful with the bridge below. If a task throws `CancellationException` as a
user failure, `completeExceptionally` makes the destination report `isCancelled() == true`.
That flag describes the destination, so use the snapshot to classify the task.

**To pass just the value or exception**, bridge `asFuture()` to `CompletableFuture` with a
listener. For a group's `valuesResult()` the adapter preserves a recorded member or combine
failure. Listeners run on your executor outside the completed scope and its resource lifetime.

```java
ListenableFuture<Account> account = result.asFuture();
CompletableFuture<Account> future = new CompletableFuture<>();
account.addListener(() -> {
    try {
        future.complete(Futures.getDone(account));
    } catch (ExecutionException failure) {
        future.completeExceptionally(failure.getCause());
    }
}, executor);
```

Because `map` and `runAll` are synchronous, results come back as the already-frozen
`ImmediateResult`; there is no running library future to compose. Futures from other libraries enter a
group as [adopted members](#adopted-futures).

### Resilience4j, Sentinel, and Spring

The standalone [integration samples](https://github.com/monadrome/parallel-in-scope/blob/main/integrations/README.en.md)
show these libraries with batches and groups. Three rules carry over to any resilience or
flow-control library:

- Acquire the permit inside the task execution, around one downstream call. A circuit breaker or
  Sentinel entry acquired around `map` on the caller counts the whole fan-out as one call.
- Do not count cancellation as a downstream failure. Fail-fast, deadlines, and `cancelOn`
  interrupt executions; a breaker or degrade rule that records those failures opens because siblings
  were cancelled.
- Keep time and concurrency limits with the batch or group. A time limiter or thread-pool bulkhead
  moves the call to a thread that the scope's cancellation does not reach.

Resilience4j 1.7's retry rethrows an interrupted backoff as an undeclared `InterruptedException`
and clears the interrupt flag; the samples restore the flag and report a cancellation. In Spring,
register physical `ThreadPoolExecutor` beans and close the runtime and await quiescence in the
lifecycle stop phase, before executor beans are destroyed.

## Operational rules

- Keep a `ParRuntime` for the application lifetime and close it during application shutdown.
- Keep registered executor ownership outside the library; shut executors down in the owning component.
- Give each batch a stable task name and add checkpoints to long CPU work.
- Use different `Par` entries for resources that require isolation, even when both are IO-bound.
- Treat `MultiTaskContext`, `ExecutorRuntime`, and `ExecutorIdentity` as runtime/internal concepts, not configuration objects to cache or construct.
