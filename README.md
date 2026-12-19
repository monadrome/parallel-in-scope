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
[![Interactive demo](https://img.shields.io/badge/interactive--demo-live-blueviolet)](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)

Run a batch or a group of named tasks on your own thread pools. Set a shared deadline,
limit concurrent work and cancel unfinished tasks on failure. The library propagates
TransmittableThreadLocal values and reports wait cycles between pools.

## Requirements

Java 8+. Maven and Gradle resolve Guava and Alibaba TransmittableThreadLocal (TTL) transitively.

## Installation

Use `0.6.0` from Maven Central. For upgrades, see the [changelog](CHANGELOG.md).
From `0.3.x`, start with the [v0.4 migration guide](docs/en/migration-v0.4.md).

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope</artifactId>
    <version>0.6.0</version>
</dependency>
```

The library logs through SLF4J 2.x. Add a compatible provider if your application
does not already have one. See [logging setup](docs/en/reference/diagnostics.md#library-logging).

## Quick Example

```java
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class QuickStart {

    public static void main(String[] args) {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("io"), pool)
                .defaultPar(ParId.of("io"))
                .build();

        try {
            List<Integer> numbers = Arrays.asList(1, 2, 3, 4);
            TaskBatchResult<Integer> squares = runtime.defaultPar().map(
                    numbers,
                    n -> n * n,
                    BatchOptions.timeout("squares", Duration.ofSeconds(5)).parallelism(2));
            System.out.println("SUCCESS:" + squares.valuesOrThrow());
        } finally {
            runtime.close();
            pool.shutdownNow();
        }
    }
}
```

The program prints `SUCCESS:[1, 4, 9, 16]`. `map` blocks and returns results in input order.
It restores caller interruption without cancelling the batch. The result needs no close.

- Set a timeout, or use `inheritTimeout` inside a task. An enclosing deadline caps either choice.
- `parallelism(2)` limits submissions in flight. The default permits the whole batch in flight.
- By default a failure cancels unfinished work, including elements awaiting submission.
  Choose `JoinPolicy.AWAIT_ALL` for independent outcomes. Wrap checked exceptions in the mapper.
- Cancellation can precede task exit. Check `executionExitConfirmed()` before releasing resources
  shared with tasks. The application owns the pool.

## Documentation

[Online documentation](https://monadrome.github.io/parallel-in-scope/) ·
[Quickstart](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/quickstart.md) ·
[User guide](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md)

Use a one-shot task group for different operations such as loading a user and an account
and combining them into a profile. See the [runnable demos](https://github.com/monadrome/parallel-in-scope/tree/v0.6.0/demo)
and [Resilience4j, Sentinel and Spring samples](https://github.com/monadrome/parallel-in-scope/tree/v0.6.0/integrations).

[Contributing](CONTRIBUTING.md) · [Apache License 2.0](LICENSE)
