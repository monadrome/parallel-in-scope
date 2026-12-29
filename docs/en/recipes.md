# Integration recipes

These examples follow the development branch. For 0.6.0 use the [tagged recipes](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md#integration-recipes).
Start with a [registered runtime](user-guide.md#runtime-setup). For a complete logging bridge, see [MDC](user-guide.md#mdc).

## Share a future without sharing cancellation <a id="shared-futures"></a>

Only [adopt a future](user-guide.md#adopted-futures) if the group can own its cancellation.
The examples use the runtime and profile key from that section.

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

**Executor dependencies.** Use `adopt(key, producerPar, future)` only if that executor completes
the future. At admission, a nested group adds the declared producer to the
[executor dependency report](reference/diagnostics.md#observe-nested-work).
If the caller and producer use the same executor object, the graph shows a self-loop
even for a completed future. Multiple IDs for that object share a node. A wrapper and
its delegate are separate nodes. Omitting the producer leaves this dependency unrecorded.

## Direct callbacks with context propagation <a id="callbacks"></a>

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

## OpenTelemetry <a id="tracing"></a>

Capture the whole context, including baggage and custom keys, and make it current inside each task.

```java
Context parent = Context.current();
TaskBatchResult<String> batch = databasePar.batch("load", Duration.ofSeconds(3))
        .map(ids, id -> {
            Span span = tracer.spanBuilder("load").setParent(parent).startSpan();
            try (Scope ignored = parent.with(span).makeCurrent()) {
                return load(id);
            } finally {
                span.end();
            }
        })
        .runAll();
```

The application supplies the OTel API. Setting a parent span alone omits baggage and custom
keys. Closing `Scope` restores the prior context. `span.end()` only ends the span. Create spans
inside the task and end them on exit, which can follow cancellation or synchronous return.
For nested calls recapture `Context.current()` inside the active scope. The library creates no
spans and the OTel agent may miss refills, combines or custom executors.

## Client timeouts <a id="timeouts"></a>

An interrupt can leave a socket read blocked. This example sets fixed limits for connecting and reading.
To cap a call by the time left after queueing, [read the remaining budget](reference/cooperative-cancellation.md#client-budget) before calling the client.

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

TaskBatchResult<String> executions = httpPar.batch("fetch", Duration.ofSeconds(5))
        .map(urls, url -> {
            try {
                return fetch(url);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        })
        .runAll();
```

The read timeout bounds each wait. A full response or a blocking close may outlast the batch,
even after fail-fast, `cancelOn` or a decided race. For earlier cancellation, register the
[resource to abort](reference/cooperative-cancellation.md#on-cancellation).

Run the [loopback HTTP test](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.en.md#http-abort) to compare a read timeout with cancellation during a response.

## Catch discarded results at compile time <a id="discarded-results"></a>

A call such as `par.batch(options).map(ids, this::load).runAll();` can return a failure that nobody
reads. In a consumer build that already runs Error Prone, append these options
inside its existing `-Xplugin:ErrorProne` argument.

```text
-Xep:CheckReturnValue:ERROR -XepOpt:CheckReturnValue:Packages=io.github.monadrome.parallelinscope
```

This opt-in check applies to the whole package, including `map`, `raceK` and `runAll`.
Stopping at `map` leaves the batch unexecuted.
Use `par.batch(options).map(ids, this::load).runAll().orThrow();` for a batch of side effects when
any failure should propagate. For partial results, inspect the returned snapshot.
The check can catch a discarded call. Assigning the result to a variable still
leaves handling it up to you.

## Diagnose one batch <a id="batch-summary"></a>

For a single `TaskBatchResult<?>` named `batch`, count cancellation reasons from the
frozen results. A task can have a result even when its exit observation is missing.

```java
java.util.Map<CancellationReason.Kind, Integer> reasons =
        new java.util.EnumMap<>(CancellationReason.Kind.class);
for (ImmediateResult<?> result : batch.results()) {
    CancellationReason reason = result.cancellationReason();
    if (reason != null) reasons.merge(reason.kind(), 1, Integer::sum);
}
int unconfirmed = batch.unexitedExecutions().values().stream()
        .mapToInt(Integer::intValue).sum();
System.out.printf("%s tasks=%s cancellations=%s unconfirmed=%d%n",
        batch.termination().kind(), batch.terminationKindCounts(), reasons, unconfirmed);
```

The cancellation breakdown is part of the task counts. Sum the exit counts because
several executions can share a name. The sum describes what was unconfirmed at return.
For a race, use the same loop over `race.results()`. A successful race can cancel
losers with `QUORUM_REACHED`.

## Runtime metrics <a id="metrics"></a>

[Setup](#metrics-setup) · [Counts](#metrics-counts) · [Timing](#metrics-timing) · [Stalled calls](#metrics-stalls) · [Task details](#metrics-tasks)

### Enable statistics and bind Micrometer <a id="metrics-setup"></a>

Enable statistics once during application startup. Without Micrometer you can read
`runtime.stats().completedScopes()` and `runtime.stats().failedScopes()` directly.
By default collection is off and `stats()` throws `IllegalStateException`.

For Micrometer, install the [local adapter](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/micrometer/README.md), add
`io.github.monadrome:parallel-in-scope-micrometer` and import
`io.github.monadrome.parallelinscope.micrometer.ParRuntimeMetrics`. Use your application's
`MeterRegistry` and keep the runtime and registry alive while serving traffic.

```java
ParRuntime runtime = ParRuntime.builder()
        .register(HTTP, httpPool)
        .recordStats("accounts")
        .recordTimings()
        .build();
new ParRuntimeMetrics(runtime).bindTo(registry);
```

### Read scope and task counts <a id="metrics-counts"></a>

Keep using `par.batch("accounts", timeout)` and read values normally.
Every public scope call returning a result contributes once, even if a later value read throws.
The outer batch and each nested group count separately. A winning race can have failed candidates.
See the [quote sample](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.en.md#count-returned-results-with-micrometer)
and the [HTTP example with a Prometheus scrape](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/e2e/README.en.md).

Use `recordStats()` for one aggregate operation or pass a small list of exact batch and group
names. Unlisted names share `operation="other"`. Never configure request IDs.
For multiple runtimes in a registry, assign distinct names with
`new ParRuntimeMetrics(runtime, "background")`. The unnamed binder uses `runtime="default"`.

The default binder groups failures and cancellations under `reason="all"` for each outcome.
Use `new ParRuntimeMetrics(runtime).withReasons().bindTo(registry)` to split them by reason.
The duration meters provide counts and sums for calculating means. A step registry
reports changes over an interval. Use `runtime.stats()` for cumulative totals.

For totals across all operations, read `successfulScopes()`, `failedScopes()`, `cancelledScopes()`
and `completedScopes()` on `runtime.stats()`. The task counterparts are `successfulTasks()`,
`failedTasks()`, `cancelledTasks()` and `totalTasks()`. A declared combine counts as a task even
when skipped. Compare `unconfirmedScopes()` with `unconfirmedExits()` to see how many scopes
returned with outstanding work and how many direct executions they reported.

When polling one operation, reuse its live counts and read just the outcomes you need.
The runtime-wide totals scan every configured operation and scope kind on each call.

```java
ParRuntimeStats.Counts batches = runtime.stats().scope("accounts", ParRuntimeStats.Kind.BATCH);
long failedElements = batches.tasks().failed();
long smallBatches = batches.size(ParRuntimeStats.SizeBucket.TWO_TO_FOUR);
ParRuntimeStats.Timings timings = batches.timings();
long skipped = timings.tasks().neverStarted();
long missing = timings.tasks().missingObservations();
ParRuntimeStats.Timer duration = timings.scopeDuration();
long n = duration.count();
double meanMillis = n == 0 ? Double.NaN : duration.totalNanos() / n / 1_000_000;
```

### Interpret timing samples <a id="metrics-timing"></a>

Size ranges count logical tasks. Omit `recordTimings()` for counts and sizes only.
Calling `recordTimings()` alone enables counts under `other`. Reads during updates are approximate.

The example above selects `Kind.BATCH` for a plain batch. Use `timings.tasks()` for elements,
race candidates or group members. For a combine, select `ParRuntimeStats.Kind.COMBINED_BATCH`
or `ParRuntimeStats.Kind.GROUP` in `scope(name, kind)` and read `timings.combine()` from that selection.

| Timer | What the interval includes |
|---|---|
| `scopeDuration()` | From scope entry through result freezing, including cleanup. |
| `cleanupDuration()` | Bounded waits for execution exit and publication of observations. |
| `TaskTimings.preSubmissionDuration()` | From preparation to the executor call. For a batch slot, read `timings.tasks().preSubmissionDuration()`. For a combine waiting on inputs, read `timings.combine().preSubmissionDuration()`. |
| `TaskTimings.dispatchDuration()` | From the executor call to execution start, including inline dispatch and context setup. Check pool metrics before attributing this time to queueing. |

Within each `TaskTimings` instance, the last two timers cover the same observed executor tasks. Adopted futures have no handoff
and contribute only to `waitDuration()` and `executionDuration()`.

Task wait and execution times come from started tasks observed at return. Two zero timestamps mark
an absent execution interval. Equal nonzero readings contribute a zero-duration sample.
`untimed()` adds positions known to have never started and positions without a final observation.
A missing observation alone cannot tell you whether execution exited. Read skipped combines under `timings.combine()`.

### Diagnose calls that stop returning results <a id="metrics-stalls"></a>

Enable `recordScopeLifecycleMetrics()` on the
builder above. It includes counts and timings. Read the live totals by kind across all
operation names, even after closing the runtime. Reading them without this option throws
`IllegalStateException`.

```java
ScopeLifecycleMetrics.Counts calls = runtime.scopeLifecycleMetrics().scope(ParRuntimeStats.Kind.BATCH);
long refused = calls.undelivered(ScopeLifecycleMetrics.Stage.ADMISSION);
long recoveredWithErrors = calls.cleanupFailures();
long outstanding = calls.started() - calls.delivered();
for (ScopeLifecycleMetrics.Stage stage : ScopeLifecycleMetrics.Stage.values()) {
    outstanding -= calls.undelivered(stage);
}
```

Rising starts with flat exit counts can signal a stall. The estimate can briefly be
negative during concurrent updates. A failed or cancelled result counts as delivered.
For a thrown exception, `undeliveredDuration(stage)` measures the whole call including
recovery. A cleanup timeout alone adds no recovery failure. Check
`cleanupWaits(path, outcome)` to see whether execution exit or observation publication
was still pending at its check. A later exit can be visible in the frozen result.

For Micrometer, bind `new ScopeLifecycleMetricsBinder(runtime).bindTo(registry)` from
the same adapter package. Each binder can be used alone or both can share a runtime and name.

### Inspect one task at a time <a id="metrics-tasks"></a>

For individual tasks, inspect [frozen observations](reference/diagnostics.md#completion-snapshots)
on the caller. Keep task names bounded.

```java
TaskBatchResult<Account> batch = httpPar.batch("accounts", Duration.ofSeconds(3))
        .map(accountIds, this::fetchAccount)
        .runAll();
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

## Guava and CompletableFuture interop <a id="futures"></a>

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

Because `runAll()` and `raceK(k)` are synchronous, results come back as the already-frozen
`ImmediateResult`; there is no running library future to compose. Futures from other libraries enter a
group as [adopted members](user-guide.md#adopted-futures).

## Resilience4j, Sentinel, and Spring <a id="frameworks"></a>

The standalone [integration samples](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.en.md)
show these libraries with batches and groups. Three rules carry over to any resilience or
flow-control library:

- Acquire the permit inside the task execution, around one downstream call. A circuit breaker or
  Sentinel entry acquired around `runAll()` or `raceK(k)` on the caller counts the whole fan-out as one call.
- Do not count cancellation as a downstream failure. Fail-fast, deadlines, and `cancelOn`
  interrupt executions; a breaker or degrade rule that records those failures opens because siblings
  were cancelled.
- Keep time and concurrency limits with the batch or group. A time limiter or thread-pool bulkhead
  moves the call to a thread that the scope's cancellation does not reach.

Resilience4j 1.7's retry rethrows an interrupted backoff as an undeclared `InterruptedException`
and clears the interrupt flag; the samples restore the flag and report a cancellation. In Spring,
register physical `ThreadPoolExecutor` beans and close the runtime and await quiescence in the
lifecycle stop phase, before executor beans are destroyed.
