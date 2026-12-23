[**English**](README.md) | [**中文**](README.zh-CN.md)

<h1 id="parallel-in-scope">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/wordmark-dark.svg">
    <img src="docs/assets/wordmark-light.svg" alt="Parallel in Scope" width="388">
  </picture>
</h1>

[![Maven Central](https://img.shields.io/maven-central/v/io.github.monadrome/parallel-in-scope.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.monadrome/parallel-in-scope)
[![Java 8+](https://img.shields.io/badge/Java-8%2B-007396?logo=openjdk&logoColor=white)](#requirements)
[![License](https://img.shields.io/github/license/monadrome/parallel-in-scope)](LICENSE)

**Structured concurrency for Java 8+ on your existing thread pools.**

Give related tasks a shared deadline, limit concurrent submissions and cancel unfinished work
on failure. Parallel in Scope also propagates TransmittableThreadLocal values across threads
and reports wait cycles between pools.

[Install](#installation) · [Run the example](#quick-example) · [Choose an API](#documentation) ·
[Interactive demo](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) ·
[AI skill](#use-with-a-coding-agent) · [Documentation](https://monadrome.github.io/parallel-in-scope/)

## Fetch 100 accounts, eight at a time

With your pool registered as the default on `runtime`, pass the IDs and your lookup method
to `map`. All 100 lookups share one three-second deadline.

```java
TaskBatchResult<Account> batch = runtime.defaultPar().map(
        accountIds, this::fetchAccount,
        BatchOptions.timeout("accounts", Duration.ofSeconds(3)).parallelism(8));

List<Account> accounts = batch.valuesOrThrow();
```

- **Bounded submissions.** At most eight lookups are running or queued. Each completion frees
  a slot. Without a limit, the whole batch can enter the pool at once.
- **Ordered results.** `map` blocks. If all lookups succeed, `valuesOrThrow()` returns the
  accounts in the same order as `accountIds`, regardless of which lookup finished first.
- **Fail-fast cancellation.** By default, the first failure cancels unfinished work, including lookups
  still waiting for a slot. To keep going after individual failures, use
  [`JoinPolicy.AWAIT_ALL`](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md#join-policy) and inspect `batch.results()`.

## Installation

<a id="requirements"></a>

Java 8 or later. Maven and Gradle pull in Guava and Alibaba TransmittableThreadLocal (TTL)
transitively. Add an [SLF4J 2.x provider](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/reference/diagnostics.md#library-logging)
if your application doesn't already have one.

**Maven** · Add this to `<dependencies>`.

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope</artifactId>
    <version>0.6.0</version>
</dependency>
```

**Gradle** · Add this line to `dependencies` with `mavenCentral()` in `repositories`.

```kotlin
implementation("io.github.monadrome:parallel-in-scope:0.6.0")
```

## Quick Example

Save this program as `QuickStart.java` in your project and run `main`. It squares four numbers
with at most two tasks running or queued.

<details>
<summary>Show the complete program with imports and pool setup</summary>

```java
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class QuickStart {

    public static void main(String[] args) {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        ParId io = ParId.of("io");
        ParRuntime runtime = ParRuntime.builder()
                .register(io, pool)
                .defaultPar(io)
                .build();

        try {
            TaskBatchResult<Integer> squares = runtime.defaultPar().map(
                    Arrays.asList(1, 2, 3, 4), n -> n * n,
                    BatchOptions.timeout("squares", Duration.ofSeconds(5)).parallelism(2));
            System.out.println("SUCCESS:" + squares.valuesOrThrow());
        } finally {
            runtime.close();
            pool.shutdownNow();
        }
    }
}
```

</details>

The program prints `SUCCESS:[1, 4, 9, 16]`.

In a service, reuse one `ParRuntime` and close it at shutdown. Your application owns the pool.
You don't need to close the batch result.

**A cancelled task may still be running.** Check `executionExitConfirmed()` before releasing
resources shared with the batch. Interrupting the waiting caller does not cancel the batch.
`map` restores the caller's interrupt flag on return.

Set a timeout for a top-level batch. Nested calls can use `inheritTimeout` instead.
The enclosing deadline caps either choice. Handle checked exceptions inside the mapper.

## Use with a coding agent

[Install the consumer skill](docs/en/index.md#agent-skill) in your application. Try
“`$use-parallel-in-scope` bound these account lookups to eight at a time, keep input order and test a failing lookup.”
The skill checks your dependency version before choosing an API.

## How reliable is cancellation?

[Follow a late interrupt through a reused worker](docs/en/testing/verification-design.md).
The walkthrough connects a failure scenario to the tests that exercise it and explains what remains for your application to verify.

## Documentation

| Task | API |
| --- | --- |
| Apply one operation to a collection | [`map`](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md#batch) |
| Combine a batch into one result under the same deadline | [`mapAndCombine`](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md#batch-combine) |
| Get the first *k* successful replies from replicas | [`raceK`](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md#race-k) |
| Load a user and an account together, then combine them | [`ParRuntime.group`](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md#task-group) |
| Register thread pools and select a default | [`ParRuntime`](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md#build-the-execution-topology) |

[5-minute quickstart](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/quickstart.md) · [User guide](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md) ·
[Runnable demos](https://github.com/monadrome/parallel-in-scope/tree/v0.6.0/demo) · [Resilience4j, Sentinel and Spring samples](https://github.com/monadrome/parallel-in-scope/tree/v0.6.0/integrations)

[Contributing](CONTRIBUTING.md) · [Apache License 2.0](LICENSE)
