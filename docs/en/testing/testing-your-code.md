# Testing code that uses the library

For the evidence behind the library’s own guarantees, see [Verification design](verification-design.md).

## Test a timeout <a id="inject-the-timeout-not-the-clock"></a>

Pass a short timeout through your component's configuration. Use a stub that waits for
cancellation. A mock clock could not control real blocking calls, and a stopped production
clock could prevent synchronous calls from returning.

```java
final class PriceService {
    static final String UNKNOWN = "unknown";

    private final Par par;
    private final PriceClient client;
    private final BatchOptions options;

    PriceService(Par par, PriceClient client, BatchOptions options) {
        this.par = par;
        this.client = client;
        this.options = options;
    }

    String price(String sku) throws ExecutionException {
        ImmediateResult<String> result = par.batch(options)
                .map(Collections.singletonList(sku), client::fetch)
                .runAll()
                .results().get(0);
        return result.successful() ? result.valueOrThrow() : UNKNOWN;
    }
}

@Test
void fallsBackWhenTheClientHangs() throws ExecutionException {
    PriceClient hanging = sku -> {
        Checkpoints.checkAwait(new CountDownLatch(1));
        throw new AssertionError("released");
    };
    PriceService service = new PriceService(
            runtime.defaultPar(), hanging, BatchOptions.timeout("price", Duration.ofMillis(50)));

    assertEquals(PriceService.UNKNOWN, service.price("sku-1"));
}
```

- Assert the fallback, or inspect `CANCELLED` and `DEADLINE_EXCEEDED` if the reason matters.
  Elapsed time varies with scheduling. Check [late exceptions](../reference/cooperative-cancellation.md#logging-after-cancellation)
  separately from the result.
- Use `Checkpoints.checkAwait` so a cancelled stub releases its worker. To prove it started,
  signal a second latch inside the stub. A sleep cannot establish that order.

## Asserting that the execution exited

At timeout the default cleanup budget is exhausted. Set an explicit upper bound if your
test also asserts `executionExitConfirmed()` for direct tasks.

```java
BatchOptions options = BatchOptions.timeout("price", Duration.ofMillis(50))
        .closeGrace(Duration.ofSeconds(1));
```

## Logic that reads the remaining budget

To test a branch such as skipping an optional call with less than a second left, pass a fixed
budget through a small interface.

```java
interface Budget {
    Optional<Duration> remaining();
}

Budget production = Checkpoints::remaining;
Budget almostExpired = () -> Optional.of(Duration.ofMillis(10));
```

## Code that consumes results

For unit tests, wrap `Par` in an application interface and return a fixed result from a test
double. Keep a real `Par` timeout test for the wiring.

```java
ImmediateResult<String> timedOut = ImmediateResult.cancelled(
        CancellationReason.deadlineExceeded(), new TimeoutException("stub"));
```

## Test batch reports <a id="batch-reports"></a>

<!-- mkdocs-redirects appends the old fragment after #batch-reports. -->
<a id="batch-reports#taskbatchresult-report-testing-design"></a><a id="batch-reports#goals"></a><a id="batch-reports#behaviors-under-test"></a>

Use fixed `ImmediateResult` values for exact unit tests. Public `TaskBatchResult` reads are
frozen, even if internal tests also exercise pending futures.

<a id="batch-reports#test-layers"></a><a id="batch-reports#unit-tests"></a>

| Inputs | Assertions |
|---|---|
| No inputs | Empty counts, empty `failedTaskResult()` and empty summary |
| All successful | `SUCCESS:N` and no failure |
| Success, two failures and a cancellation | Counts sum to input size. The first `FAILED` in input order preserves its throwable by identity |
| Only cancellation or timeout | `CANCELLED` with the appropriate reason, no failed element |

Check immutable counts and identical repeated reads. No public result is `RUNNING`.
Test the whole `reportString()` separately, with counts in enum order and the first failure
message when present. Applications should use structured reads.

<a id="batch-reports#demo-integration-tests"></a><a id="batch-reports#avoid-timing-based-tests"></a>

For a [real fail-fast batch](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/src/test/java/demo/article/G2_BatchResultReportTest.java),
have one task signal entry and block, then let another throw a known exception. Check the total,
that exact failure and cancellation of the blocked and unsubmitted siblings. Other tasks may
finish before cancellation. Catching failures and returning fallback values counts as success.

<a id="batch-reports#maintenance-rules"></a>

When reports change, update the unit matrix, text order, public API documentation and demo
scenario together. Keep internal assertions in core and exercise only public APIs in the demo.
Run clean tests in both modules and repeat the controlled concurrency case. Fix missing
synchronization before retrying a flaky test.
