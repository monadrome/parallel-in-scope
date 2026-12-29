[**English**](README.md) | [**中文**](README.zh-CN.md)

<h1 id="parallel-in-scope">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/wordmark-dark.svg">
    <img src="docs/assets/wordmark-light.svg" alt="Parallel in Scope" width="388">
  </picture>
</h1>

[![Maven Central](https://img.shields.io/maven-central/v/io.github.monadrome/parallel-in-scope.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.monadrome/parallel-in-scope)
[![Java 8+](https://img.shields.io/badge/Java-8%2B-007396?logo=openjdk&logoColor=white)](#环境要求)
[![License](https://img.shields.io/github/license/monadrome/parallel-in-scope)](LICENSE)

**在现有线程池上使用结构化并发，支持 Java 8 及以上版本。**

让一组任务共享截止时间，限制提交到线程池的任务数，并在失败时取消未完成的任务。
Parallel in Scope 还能跨线程传播 TransmittableThreadLocal 的值，报告嵌套调用中执行器之间的循环依赖。

| 使用的版本 | 从这里开始 |
|---|---|
| Maven Central 稳定版 **0.6.0** | [添加依赖](#安装)，在 Java 8 及以上版本[运行完整示例](#快速示例)。 |
| 当前分支开发版 **0.7.0-SNAPSHOT** | [本地构建](docs/zh/user-guide.md#quickstart)，再看[如何用 `runAll()` 限制并发查询数](#查询-100-个账户并发上限为-8)。 |

[选择 API](#文档) ·
[交互式演示](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) ·
[AI 技能](docs/zh/index.md#agent-skill) · [在线文档](https://monadrome.github.io/parallel-in-scope/zh/)

## 安装

<a id="环境要求"></a>

稳定版 **0.6.0** 需要 Java 8 及以上版本。Maven 和 Gradle 会自动引入 Guava 和 Alibaba TransmittableThreadLocal（TTL）。
如果应用尚未配置兼容的日志实现，请参阅 [SLF4J 2.x 日志配置](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/reference/diagnostics.md#library-logging)。

**Maven** · 将以下依赖加入 `<dependencies>`。

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope</artifactId>
    <version>0.6.0</version>
</dependency>
```

**Gradle** · 配置 `mavenCentral()` 仓库，并将以下依赖加入 `dependencies`。

```kotlin
implementation("io.github.monadrome:parallel-in-scope:0.6.0")
```

## 快速示例

下面的程序使用 Maven Central 上的 **0.6.0** 稳定版，计算四个数的平方，同时最多有两个任务在执行或排队。
将代码保存到项目中的 `QuickStart.java`，运行 `main` 即可。
[开发版快速上手](docs/zh/user-guide.md#quickstart)展示了如何用 `runAll()` 完成同样的计算。

<details>
<summary>展开完整程序，包含 import 和线程池配置</summary>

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

预期输出为 `SUCCESS:[1, 4, 9, 16]`。

在服务中，建议复用同一个 `ParRuntime`，在应用退出时关闭。线程池由应用负责关闭，批次结果无需关闭。

**已取消的任务仍可能在运行。** 释放与任务共享的资源前，先检查 `executionExitConfirmed()`。
中断正在等待的调用线程不会取消批次，`map` 返回时会恢复调用线程的中断标志。

顶层批次需要指定超时，嵌套调用也可以用 `inheritTimeout` 继承外层截止时间。
两种方式都受外层截止时间限制。映射函数需要自行处理受检异常。

## 查询 100 个账户，并发上限为 8

本例使用 **0.7.0-SNAPSHOT** 开发版。在 `runtime` 上注册默认线程池后，让 100 个账户查询共享 3 秒的超时预算。

```java
TaskBatchResult<Account> batch = runtime.defaultPar()
        .batch("accounts", Duration.ofSeconds(3))
        .parallelism(8)
        .map(accountIds, this::fetchAccount)
        .runAll();

List<Account> accounts = batch.valuesOrThrow();
```

- **限制提交数量。** 已提交但尚未完成的查询最多有 8 个，排队中的也算。
  每完成一个就能再提交一个。不限制并发度时，整批任务都可能一次性提交到线程池。
- **按输入顺序返回。** `map` 声明查询，`runAll()` 启动批次并等待结果。即使最后一个查询最先完成，
  整批成功时 `valuesOrThrow()` 仍按传入 ID 的顺序返回账户。
- **失败时取消。** 默认情况下，一旦映射函数抛出异常，库就会取消其余未完成的查询，包括尚未提交的查询。
  如果希望映射函数失败后其他查询继续执行，请在 `map` 前设置
  [`.joinPolicy(JoinPolicy.AWAIT_ALL)`](docs/zh/user-guide.md#join-policy)，再通过 `batch.results()` 查看每项结果。

## 让 AI 在应用中使用本库

[安装技能](docs/zh/index.md#agent-skill)后，试试这样提问：
“`$use-parallel-in-scope` 把账户查询限制在最多八个在途任务，保持输入顺序，并测试一次查询失败的情况。”
技能会先核对应用实际依赖的版本，再选择 API。

## 取消可靠吗？

[跟踪一次迟到的中断](docs/zh/testing/verification-design.md)，看看线程复用时可能发生什么、哪些测试能发现问题，以及应用还需要验证什么。

## 文档

| 需求 | 开发版用法（0.7.0-SNAPSHOT） |
| --- | --- |
| 对集合中的每个元素执行相同的操作 | [`batch(...).map(...).runAll()`](docs/zh/user-guide.md#batch) |
| 在同一截止时间内将整批结果汇总为一个值 | [`map(...).combine(...).runAll()`](docs/zh/user-guide.md#batch-combine) |
| 从多个副本中取得最先成功的 *k* 个响应 | [`map(...).raceK(k)`](docs/zh/user-guide.md#race-k) |
| 同时查询用户和账户，再合并结果 | [`ParRuntime.group`](docs/zh/user-guide.md#task-group) |
| 注册线程池并指定默认线程池 | [`ParRuntime`](docs/zh/user-guide.md#build-the-execution-topology) |

**0.6.0** · [5 分钟快速上手](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/quickstart.md) · [使用指南](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/user-guide.md) ·
[可运行示例](https://github.com/monadrome/parallel-in-scope/tree/v0.6.0/demo) · [Resilience4j、Sentinel 和 Spring 集成示例](https://github.com/monadrome/parallel-in-scope/tree/v0.6.0/integrations)

[参与贡献](CONTRIBUTING.md) · [Apache License 2.0](LICENSE)
