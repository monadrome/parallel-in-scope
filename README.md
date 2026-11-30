[**English**](README.md) | [**中文**](README.zh-CN.md)

# parallel-in-scope

[![Maven Central](https://img.shields.io/maven-central/v/io.github.monadrome/parallel-in-scope.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.monadrome/parallel-in-scope)
[![Java 8+](https://img.shields.io/badge/Java-8%2B-007396?logo=openjdk&logoColor=white)](#requirements)
[![License](https://img.shields.io/github/license/monadrome/parallel-in-scope)](LICENSE)
[![Interactive demo](https://img.shields.io/badge/interactive--demo-live-blueviolet)](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)

> Latest stable release: `0.4.1`.
> Items marked *(0.5.0)* arrive with the upcoming `0.5.0` release.
> Upgrading? The [changelog](CHANGELOG.md) lists each breaking change with its migration action;
> from `0.3.x`, read the [v0.4 migration guide](docs/en/migration-v0.4.md) first.

parallel-in-scope builds on the thread pools and asynchronous tasks you already have. It gives those
tasks a clearer, safer lifecycle: structured grouping, cooperative cancellation, fail-fast execution,
context propagation, bounded scheduling, and thread-pool deadlock diagnostics.

## Requirements

- Java 8 or newer.
- Guava and Alibaba TransmittableThreadLocal (TTL) are regular dependencies of the artifact, so
  Maven or Gradle resolves them for you.

## Installation

Add the dependency from Maven Central:

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope</artifactId>
    <version>0.4.1</version>
</dependency>
```

## Quick Example

This complete program uses one executor, one batch, and an explicit timeout:

```java
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class QuickStart {

    public static void main(String[] args) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        ParRuntime runtime = ParRuntime.builder()
                .register(ParId.of("io"), pool)
                .defaultPar(ParId.of("io"))
                .build();

        try {
            Par io = runtime.defaultPar();
            List<Integer> numbers = Arrays.asList(1, 2, 3, 4);
            TaskBatchResult<Integer> squares = io.map(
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

It prints `SUCCESS:[1, 4, 9, 16]`. Keep these rules in mind for every batch:

- **`map` blocks.** The call is synchronous and returns frozen results that need no close.
  Interrupting the calling thread does not cancel the batch.
- **The timeout is a forced choice.** Declare either `BatchOptions.timeout(name, duration)` or
  `BatchOptions.inheritTimeout(name)`. A batch cannot run unbounded by omission, and an explicit
  timeout is capped by any enclosing deadline.
- **A batch fails fast by default.** The first failure cancels the rest of the batch, including
  elements not yet submitted. *(0.5.0)* `BatchOptions.joinPolicy(JoinPolicy.AWAIT_ALL)` lets
  every element finish instead.
- **Parallelism has no cap by default.** Without `.parallelism(n)` the whole batch is submitted at
  once. Set it to bound the sliding window; zero or negative values are rejected.
- **Checked exceptions must be wrapped.** `Par.map` takes a `java.util.function.Function`, so wrap
  a checked exception, for example an `IOException` in an `UncheckedIOException`.

*(0.5.0)* Each element's `ImmediateResult.termination()` returns a `TaskTermination` whose kind is
`SUCCESS`, `FAILED`, or `CANCELLED`. A failure carries a `FailureCause` and a cancellation a
`CancellationReason`, so you can tell user-code failures from rejected submissions and deadlines
from fail-fast aborts. Before releasing resources the tasks share, check
`executionExitConfirmed()` on the result.

A fixed set of different named operations, such as loading a user and an account and then
building a profile, goes through a one-shot group instead of a batch. Typed keys name each member
and read its value back:

```java
TaskKey<User> user = TaskKey.named("user");
TaskKey<Account> account = TaskKey.named("account");
TaskKey<Profile> profileKey = TaskKey.named("profile");
TaskGroupResult<Profile> profile = runtime
        .group("profile", Duration.ofSeconds(3))
        .par(user, io, () -> loadUser(userId))
        .par(account, io, () -> loadAccount(userId))
        .combineValues(profileKey, io,
                values -> Profile.of(values.valueOf(user), values.valueOf(account)))
        .runAll();
Profile value = profile.terminalValueOrThrow();
```

`runAll()` runs the group once and returns frozen results; there is no handle to close. By default
the first member failure cancels its siblings, and a member timeout cancels the group. *(0.5.0)*
Call `.joinPolicy(JoinPolicy.AWAIT_ALL)` right after `group(...)` to let every member finish.

## Core Capabilities

- Batch execution for homogeneous inputs with `Par.map(...)`
- Structured task groups for heterogeneous work, dependencies, and final aggregation
- Fail-fast cancellation within a batch or task group
- *(0.5.0)* Per-scope join policy: `JoinPolicy.FAIL_FAST` (default) or `JoinPolicy.AWAIT_ALL`
- *(0.5.0)* Typed terminations: `TaskTermination` with `FailureCause` or `CancellationReason`
- Explicit cancellation, deadlines, request signals, and parent-to-child cancellation propagation
- Sliding-window submission with bounded concurrency
- Cross-thread context propagation via Alibaba `TransmittableThreadLocal` (TTL)
- *(0.5.0)* `ContextExecutors` for running Future listeners and callbacks inline with the right TTL
  context
- Frozen task observations: `completions()` / group `members()` and `terminal()` results
- Thread-pool waiting-graph and deadlock diagnostics, with cycle detection across executors
- Opt-in queue refusal with `rejectEnqueue` and `SubmissionAwareBlockingQueue`

## Documentation

| Entry | Contents |
|---|---|
| [Online documentation](https://monadrome.github.io/parallel-in-scope/) | Published documentation site |
| [5-minute quickstart](https://github.com/monadrome/parallel-in-scope/blob/v0.4.1/docs/en/quickstart.md) | First batch in a new Maven project |
| [User guide](https://github.com/monadrome/parallel-in-scope/blob/v0.4.1/docs/en/user-guide.md) | Configuration, public API, runtime behavior, and advanced features |
| [Interactive demo](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) | Single-page interactive walkthrough of the core features |
| [Demo project](https://github.com/monadrome/parallel-in-scope/tree/v0.4.1/demo) | Runnable examples and the article catalog |
| [Integration samples](https://github.com/monadrome/parallel-in-scope/tree/v0.4.1/integrations) | Standalone Resilience4j, Sentinel, and Spring examples |
| [Changelog](CHANGELOG.md) | Release history and migration actions for breaking changes |

## Contributing

Bug reports, documentation fixes, and pull requests are welcome; start with
[CONTRIBUTING.md](CONTRIBUTING.md).

## License

[Apache License 2.0](LICENSE)
