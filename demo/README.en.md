[**Chinese**](README.md) | **English**

# parallel-in-scope-demo

This standalone Java 8 consumer uses the artifact built from this checkout.
From the repository root with JDK 25, install the library and run the examples.

```bash
mvn install -DskipTests -Dmaven.javadoc.skip=true
mvn -f demo/pom.xml verify -Prun-all-demos
```

The profile runs the tests and these four demos. For the basic example alone, use
`mvn -f demo/pom.xml compile exec:java`.

| Main class | Example |
|---|---|
| [`demo.basic.BasicParDemo`](src/main/java/demo/basic/BasicParDemo.java) | Mapping a batch |
| [`demo.basic.CancellationDemo`](src/main/java/demo/basic/CancellationDemo.java) | Timeouts and cooperative cancellation |
| [`demo.advanced.ExecutorDependencyDemo`](src/main/java/demo/advanced/ExecutorDependencyDemo.java) | Same executor dependency, different outcomes |
| [`demo.integration.BatchProcessingDemo`](src/main/java/demo/integration/BatchProcessingDemo.java) | Batch processing |

Override the library version in [pom.xml](pom.xml) with `-Dparallel-in-scope.version=<version>`.
CI passes the version it just built. `slf4j-simple` prints library diagnostics.

## Find a runnable test

After installing the library, run one test from the repository root with
`mvn -f demo/pom.xml -Dtest=G5_BatchHttpCallsTest test`. In G5, compare waiting for all
HTTP calls with cancelling unfinished calls after the first failure.

| Goal | Tests | What to look for |
|---|---|---|
| Map a collection | [QuickStart](src/test/java/demo/article/QuickStartTest.java) · [BatchBestPractices](src/test/java/demo/article/BatchBestPracticesTest.java) · [H1](src/test/java/demo/article/H1_NullEmptyInputTest.java) | Check empty inputs and successful null results separately. |
| Fan out to HTTP or a database | [G5](src/test/java/demo/article/G5_BatchHttpCallsTest.java) · [G6](src/test/java/demo/article/G6_BatchDbQueryTest.java) | Bound each batch and size the shared connection pool across requests. |
| Stop work after timeout | [D1](src/test/java/demo/article/D1_GetTimeoutStillRunningTest.java) · [D2](src/test/java/demo/article/D2_LateBindRaceConditionTest.java) · [A2](src/test/java/demo/article/A2_NestedCancelPropagationTest.java) | A timed wait can end while work continues. Pass the remaining budget downstream. |
| Cancel a busy loop | [A1](src/test/java/demo/article/A1_CancelTrueInvalidTest.java) · [G3](src/test/java/demo/article/G3_CheckpointsCooperativeCancelTest.java) · [A3](src/test/java/demo/article/A3_LeanVsFatExceptionTest.java) | Wait for the loop to start before cancelling. Compare interruption with explicit checkpoints. |
| Bind inputs to an order | [ScopeLocalOrder](src/test/java/demo/article/ScopeLocalOrderTest.java) | Compare a trace-only audit with statistics and an archive. Both omit the tenant, but only the archive keeps the original request trace. |
| Restore request context | [B1](src/test/java/demo/article/B1_MdcContextLostTest.java) · [B2](src/test/java/demo/article/B2_FunctionSignatureBloatTest.java) | Pass business inputs explicitly. Restore diagnostic context after each task. |
| Diagnose nested waits | [C1](src/test/java/demo/article/C1_ThreadPoolDeadlockTest.java) · [C2](src/test/java/demo/article/C2_CachedVsFixedPoolTest.java) · [G4](src/test/java/demo/article/G4_NamedExecutorPoolTest.java) | Identify the physical pool behind each name and check which workers are waiting. |
| Limit queued work | [E1](src/test/java/demo/article/E1_QueueFloodingTest.java) · [E2](src/test/java/demo/article/E2_SubmitterPoolOffloadingTest.java) · [F1](src/test/java/demo/article/F1_CpuTaskQueuingTest.java) | A semaphore in the task body cannot limit submissions already in the queue. |
| Measure latency and outcomes | [G1](src/test/java/demo/article/G1_CompletionFutureMonitoringTest.java) · [G2](src/test/java/demo/article/G2_BatchResultReportTest.java) | Use exit snapshots for timings and termination counts for totals. |

[User guide](../docs/en/user-guide.md) · [Test your application](../docs/en/testing/testing-your-code.md) ·
[Scenario catalog in Chinese](docs/zh-CN/articles/scenarios.md)
