# End-to-end metrics

[Chinese](README.md)

Run a pricing service, its downstream and a Prometheus endpoint on ephemeral
loopback ports. The demo uses the public Java APIs and installed JARs. It prints
the responses and stops both servers when the last request finishes.

## Run the demo

From the repository root with Maven and JDK 25, install the core library and
[Micrometer adapter](../micrometer/README.md), then run the standalone tests.

```sh
mvn -B -ntp -Dmaven.test.skip=true -Dmaven.javadoc.skip=true clean install
mvn -B -ntp -f micrometer/pom.xml clean install
mvn -B -ntp -f e2e/pom.xml clean test
mvn -q -f e2e/pom.xml compile exec:java
```

To run just one scenario, supply local GET paths in order. Each invocation starts
with fresh counters. Omit `/metrics` for a short transcript.

```sh
mvn -q -f e2e/pom.xml compile exec:java \
  -Dexec.args="/checkout/offline/1 /checkout/book/8 /checkout/pen/12 /metrics"
```

## Price a cart or check stock

[Storefront](src/main/java/e2e/Storefront.java) offers read-only quotes. A book
costs 10 with 7 in stock. A pen costs 3 with 12 in stock. The `offline` product
returns HTTP 503 for its price while its stock lookup still works. The CLI and
the application use loopback URLs and bypass HTTP proxies. On Java 8, the JVM
can still consult its SOCKS settings. Keep loopback traffic direct there too.

| GET | Response | What happened |
| --- | --- | --- |
| `/cart/book,pen,book,pen` | 200 `prices=[10, 3, 10, 3] total=26` | Two slots serve four price lookups. The combine preserves order and duplicates. |
| `/cart/offline,pen,book,pen` | 502 `cart unavailable` | Three prices succeed. No partial total is returned. |
| `/checkout/book/3` | 200 `quantity=3 total=30` | A typed task group combines price and stock. Nothing is reserved. |
| `/checkout/book/8` | 409 `insufficient stock available=7` | The group and its combine succeed. The requested quantity exceeds stock. |
| `/checkout/offline/1` | 502 `checkout unavailable` | The price fails. Stock succeeds and the combine never starts. |

Use 1–8 comma-separated products in a cart or a quantity of 1–99 without
leading zeros at checkout. Invalid items or quantities return 400 before any
scope starts. Both operations use `AWAIT_ALL`. A failed lookup leaves its
siblings running. The first cancellation recorded for the scope determines
the reason for a skipped combine. A failed dependency gives
`aborted_by_fail_fast` if its cancellation wins. A deadline that wins gives
`deadline_exceeded`, even if the lookups have already finished.
A skipped combine contributes to `pis_task_never_started_total` and
`pis_task_untimed_total`, with no duration sample. Four cart items plus the
combine put one `combined_batch` scope in size range `5-16`.

## Compare the other routes

| GET | Response | What to look for in the scrape |
| --- | --- | --- |
| `/batch` | 200 `10,7` | One successful quote batch and two successful elements |
| `/mixed` | 502 `quote unavailable` | A downstream 503 fails the batch. The successful element still counts. |
| `/race` | 200 `10` | One winner, one cancellation with reason `quorum_reached` and one unconfirmed exit |
| `/metrics` | 200 Prometheus text | Cumulative counters for this service instance |

[MetricsApplication](src/main/java/e2e/MetricsApplication.java) binds once with
`withReasons()` and enables timings. The operation labels are `quote`, `replica`,
`cart`, `checkout` and the fallback `other`. Products and quantities never
become labels. The default run includes the successful cart and all three
checkout examples in the table. Try the failed cart with `-Dexec.args`.

The race holds the slow replica in cleanup until the result is frozen. With zero
close grace, the replica has started but lacks a final observation at return.
Only the winner contributes durations. The slow replica adds one to
`pis_task_observation_missing_total` and `pis_task_untimed_total`. Releasing it
leaves the unconfirmed exit count unchanged.

[HTTP tests](src/test/java/e2e/MetricsE2ETest.java) check all nonzero outcome
counters, timer counts and sums against native observations. For measured tasks,
pre-submission and dispatch durations add up to the wait duration. Prometheus
exports sample counts and sums as `_seconds_count` and `_seconds_sum`.
[MultipleRuntimesTest](src/test/java/e2e/MultipleRuntimesTest.java) checks that
runtimes sharing a registry keep distinct series.

To test another locally installed core version, pass
`-Dparallel-in-scope.version=VERSION` to both the adapter and E2E builds.
The adapter version follows this checkout.
