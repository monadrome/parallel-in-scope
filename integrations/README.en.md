[**Chinese**](README.md) | **English**

# Connect a Java service

The [quote service](src/main/java/integrations/app/QuoteService.java) calls pricing and inventory in parallel.
Run the sample against the 0.7.0 development API or open the adapter closest to your problem.
Its [dependencies](pom.xml) are local to this example.

| Goal | Start here |
|---|---|
| Count returned scopes and task outcomes | [ParRuntimeMetrics](../micrometer/src/main/java/io/github/monadrome/parallelinscope/micrometer/ParRuntimeMetrics.java) |
| Retry a call without retrying cancellation | [ResilientCall](src/main/java/integrations/resilience4j/ResilientCall.java) |
| Limit traffic around one call | [SentinelGuard](src/main/java/integrations/sentinel/SentinelGuard.java) |
| Close the runtime before its pools | [ParRuntimeLifecycle](src/main/java/integrations/spring/ParRuntimeLifecycle.java) |

## Build and run

```bash
mvn install -DskipTests -Dmaven.javadoc.skip=true   # repository root, JDK 25
mvn -f micrometer/pom.xml clean install
cd integrations
mvn test
mvn exec:java                                        # integrations.app.QuoteApplication
```

`QuoteApplication` quotes 12 SKUs against healthy simulated services, then takes pricing down:
quotes fail until the breaker opens, then degrade to an unavailable price.

## Abort a slow HTTP response <a id="http-abort"></a>

After the two installs above, run `mvn -Dtest=HttpCancellationTest test` in this directory.
[HttpCancellationTest](src/test/java/integrations/http/HttpCancellationTest.java) starts a
loopback server and holds back the last byte. The client registers a socket close with
`Checkpoints.onCancellation` before connecting. After the first byte, the other task waits until
it sees `InputStreamReader.read` on the worker's stack. Then it fails or wins the race.
This test requires a JVM that exposes that frame. The client itself needs no stack inspection.
Each test checks the cancellation reason, the abort callback,
the failed read and confirmed execution exit separately.

The client samples the remaining budget before connecting, before reading the headers
and after receiving the first byte of the body. It refuses a timeout below one millisecond
because zero disables the socket timeout. Each socket read uses the last configured timeout.
Slow headers can span several reads, so the scope deadline may trigger cancellation first.
When the shorter client timeout fires first, the group reports application failure.
For a winner that returns before cleanup
finishes, see the [HTTP metrics example](../e2e/README.en.md).

## Count returned results with Micrometer <a id="count-returned-results-with-micrometer"></a>

Supply one application-owned `MeterRegistry` bean when importing `QuoteConfiguration`.
The sample prints nonzero measurements from a Spring-owned `SimpleMeterRegistry`.
The runtime enables `recordStats("quotes", "quote")` and configuration binds
`new ParRuntimeMetrics(runtime).withReasons().bindTo(registry)` once. Business code needs no recording calls.

One successful `quotes` batch for five SKUs contributes five elements. The five `quote` groups
contribute ten members and five combines. Filter by the outer operation for request rates.
The example opts into detailed reasons. Omit `withReasons()` to group each failed or
cancelled outcome under `reason=all`. Add `recordTimings()` on the runtime builder for
scope, cleanup, wait and execution durations. Compare the two parts of task wait with
`pis.task.pre.submission.duration` and `pis.task.dispatch.duration`. All counters carry `runtime`, `operation` and `kind` tags.

| Counter | Increment per recording | Additional tags |
|---|---|---|
| `pis.scope.results` | One frozen scope decision | `outcome`, `reason`, `exit` |
| `pis.task.results` | One per element, candidate, member and declared combine | `outcome`, `reason`, `role` |
| `pis.scope.size` | One fixed size range per scope, including declared combines | `range` |
| `pis.execution.exit.unconfirmed` | Sum of unconfirmed direct execution counts at return | None |

Kinds are `batch`, `combined_batch`, `race` and `group`. Roles are `element`, `candidate`, `member`
and `combine`. Exit is `confirmed` or `unconfirmed`. Use the lowercase frozen outcome and failure
or cancellation category, with reason `none` for success. A race can succeed with failed candidates
and `quorum_reached` cancellations. A skipped combine counts. One rejected handoff can produce
several `submission_rejected` results. Missing timing observations never remove logical outcomes.
Direct exit counts describe the return boundary, including unsettled adopted sources.

See the [local adapter](../micrometer/README.md) for runtime gauges, multiple runtimes and
the distinction between a frozen count and a current sample.

## Decorate downstream calls inside the body

Resilience4j and Sentinel keep their state per call on the calling thread. Acquire a permit
inside the task body, on the worker thread, around one downstream call. A permit acquired around
`runAll()` on the caller covers the whole fan-out as one call and is released on the wrong thread.

```java
TaskBatchResult<Long> prices = downstreamPar.batch("prices", Duration.ofSeconds(2))
        .parallelism(8)
        .map(skus, sku -> ResilientCall.call(breaker, retry, () -> pricing.priceCents(sku), open -> UNAVAILABLE))
        .runAll();
```

Concurrency and time limits stay with this library. `parallelism` bounds one fan-out and the
batch or group deadline bounds the whole call. Resilience4j's `TimeLimiter` and
`ThreadPoolBulkhead` are not used, because both move the call to a thread outside the scope
whose cancellation must reach it.

## Cancellation is not a downstream failure

Fail-fast, a deadline, or `cancelOn` interrupt running bodies, and those bodies then fail with
cancellation-shaped exceptions. If a breaker or Sentinel counts them, one failing element opens the
breaker for the whole downstream. `Cancellations.causedByCancellation` recognizes them: a cancelled
or expired scope, a set interrupt flag, or a cause chain holding `CancellationException`,
`InterruptedException`, `ClosedByInterruptException`, or a non-timeout `InterruptedIOException`.
A `SocketTimeoutException` stays a downstream failure.

## Resilience4j: `integrations.resilience4j.ResilientCall`

- `circuitBreakerConfig()` ignores cancellation-caused failures, so the permit is released without
  recording a result. `ResilientCallTest` shows the difference: one failure among four fail-fast
  siblings leaves the breaker CLOSED with one recorded failure, while the default configuration
  records four and opens.
- `retryConfig()` never retries cancellation or `CallNotPermittedException`. Calling
  `retryOnException` again replaces that predicate, so combine your own with `ResilientCall.retryable`.
- Every attempt starts with `Checkpoints.checkpoint()`. A request cancelled without interruption
  during the backoff does not start another attempt.
- Resilience4j 1.7 waits between attempts with `Thread.sleep`. An interrupt there comes out as an
  **undeclared `InterruptedException` with the interrupt flag cleared**. `call` restores the flag and
  translates it to `CancellationException`, keeping the original as the cause. A deadline during the
  backoff therefore ends the element `CANCELLED` with reason `DEADLINE_EXCEEDED` within the
  deadline, not after the backoff.
- An open breaker returns the fallback, so that element succeeds with a degraded value. Other
  failures fail the element after retries and trigger the batch's fail-fast as usual.

## Sentinel: `integrations.sentinel.SentinelGuard`

- `call(resource, downstream, whenBlocked)` acquires `SphU.entry` and exits it in the same body.
  A `BlockException` degrades to the fallback value.
- Business failures go to `Tracer.traceEntry`, and cancellation does not. Fail-fast siblings
  therefore do not trip exception-ratio or exception-count degrade rules.
- Sentinel's context is a plain `ThreadLocal` that this library does not propagate. On a worker,
  origin-specific rules (`limitApp`) see an empty origin. `callWithOrigin(context, origin, ...)` takes
  the origin captured on the request thread and enters and exits the context inside the body, so
  nothing stays on the pooled thread. When the thread already has a context, as when a body runs
  inline on the caller, that context is kept.
- Thread-grade rules use a check-then-increment that can admit more than the limit when first
  entries race. Treat them as an approximate concurrency cap.
- `SentinelFlowRules` loads flow-rule beans into the JVM-global `FlowRuleManager` and clears them on
  close. A production system would use a dynamic rule data source instead.

## Spring: `integrations.spring`

- `ParallelInScopeConfiguration` registers physical `ThreadPoolExecutor` beans. The sample
  submits directly to those pools, bypassing Spring's `TaskDecorator`.
  The outer batch uses `quotes` and the inner groups use `downstream`.
  [QuoteServiceTest](src/test/java/integrations/app/QuoteServiceTest.java) requires exactly
  one observed dependency, `quotes → downstream`. Checking only for cycles would miss
  an unexpected call to a third pool. Exercise every relevant path in a fresh runtime
  because the report accumulates selected executors across requests. An edge alone
  cannot establish that a thread blocked.
- Shutdown order: `ParRuntimeLifecycle` (a `SmartLifecycle`, phase `DEFAULT_PHASE - 4096`) closes the
  runtime and calls `awaitQuiescence` during the stop phase, before Spring destroys any bean. Bodies
  can still use clients and pools while they finish. The executor beans are shut down afterwards by
  their `destroyMethod`. Boot's graceful web server shutdown stops earlier, so requests stop arriving
  first.
- The configuration uses `proxyBeanMethods = false` and plain `@Bean` methods. A Boot application
  imports it as is; the project deliberately ships no starter (see the
  [Spring wiring trade-off](../docs/en/design/idea-graveyard.md#spring-wiring)).

## The combined service: `integrations.app.QuoteService`

`quote(caller, sku)` runs one group. Price and stock run in parallel on `downstream`, and the
combine builds the `Quote`. Pricing goes through the retry and breaker, inventory through Sentinel.
`quoteAll` fans out one group per SKU on `quotes`, and the batch deadline caps each nested group's
deadline.

```java
return runtime.group("quote", QUOTE_TIMEOUT)
        .par(PRICE, downstream, () -> price(sku))
        .par(STOCK, downstream, () -> stock(caller, sku))
        .combineValues(QUOTE, downstream, values -> new Quote(sku, values.valueOf(PRICE), values.valueOf(STOCK)))
        .runAll()
        .terminalValueOrThrow();
```
