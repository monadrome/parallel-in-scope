# End-to-end metrics

[Chinese](README.md)

Run from the repository root with Maven and JDK 25. Install the core and the
[Micrometer adapter](../micrometer/README.md) locally first. The E2E project
builds independently and uses their public APIs.

```sh
mvn -B -ntp -Dmaven.test.skip=true -Dmaven.javadoc.skip=true clean install
mvn -B -ntp -f micrometer/pom.xml clean install
mvn -B -ntp -f e2e/pom.xml clean test
```

To see the HTTP responses and the Prometheus scrape, run the example.

```sh
mvn -q -f e2e/pom.xml compile exec:java
```

[MetricsApplication](src/main/java/e2e/MetricsApplication.java) starts a service and
a downstream on ephemeral loopback ports. The example calls each route in order,
prints the responses and stops both servers. No external services are needed.

| GET | HTTP response | What to look for in the scrape |
| --- | --- | --- |
| `/batch` | 200 and `10,7` | One successful quote batch and two successful elements |
| `/mixed` | 502 and `quote unavailable` | A downstream 503 fails the batch. Awaiting both calls preserves the successful element |
| `/race` | 200 and `10` | One successful race, one winner, one cancellation with reason `quorum_reached` and one unconfirmed exit |
| `/metrics` | 200 and Prometheus text | Cumulative counters for the current service instance |

The application calls `recordStats("quote", "replica").recordTimings()` and binds once
with `withReasons()` at startup. The two quote calls contribute two scope and cleanup
samples, four element wait and execution samples and two entries in size range `2-4`.
For each observed task in this application, the sums from `pis_task_pre_submission_duration`
and `pis_task_dispatch_duration` add up to the sum from `pis_task_wait_duration`.
Only the winner contributes task durations in the race. The slow candidate started and lacks a final observation at return. It adds one to
`pis_task_observation_missing_total` and `pis_task_untimed_total`.
`pis_task_never_started_total` stays zero. Prometheus reports durations as `_seconds_count` and `_seconds_sum`.
The scrape carries `runtime="default"`. [MultipleRuntimesTest](src/test/java/e2e/MultipleRuntimesTest.java)
also verifies that two runtimes sharing a registry publish distinct series.

The race holds the slow replica in cleanup until the result is frozen. Zero close
grace makes the unconfirmed exit observable. Releasing the replica leaves the
counter unchanged. It counts observations at return, not currently running tasks.

[The tests](src/test/java/e2e/MetricsE2ETest.java) check the responses and all nonzero
`pis_` counters, timer counts and sums over HTTP. For example, after one run the two quote requests together
produce three successful elements and one failure. To test a different locally installed
core version, pass `-Dparallel-in-scope.version=VERSION` to the adapter and E2E builds.
The adapter version follows this checkout.
