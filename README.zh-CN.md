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
[![交互式演示](https://img.shields.io/badge/interactive--demo-live-blueviolet)](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)

用已有线程池并行处理一批数据或一组具名任务。可以统一设置超时、限制并发度，
并在失败时取消剩余任务。库还会传播 TransmittableThreadLocal 的值，报告线程池之间的循环等待。

## 环境要求

Java 8 及以上。Maven 或 Gradle 会自动引入 Guava 和 Alibaba TransmittableThreadLocal（TTL）。

## 安装

从 Maven Central 安装稳定版 `0.6.0`。升级步骤见 [CHANGELOG](CHANGELOG.md)。
从 `0.3.x` 升级请先读 [v0.4 迁移指南](docs/zh/migration-v0.4.md)。

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope</artifactId>
    <version>0.6.0</version>
</dependency>
```

库通过 SLF4J 2.x 记录日志。如果应用还没有兼容的日志实现，请按[日志配置](docs/zh/reference/diagnostics.md#library-logging)添加。

## 快速示例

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

程序输出 `SUCCESS:[1, 4, 9, 16]`。`map` 阻塞到结果确定，按输入顺序返回，无需关闭结果。
调用线程被中断不会取消批次，返回时会恢复中断标志。

- 必须指定超时，嵌套调用也可用 `inheritTimeout`。两种方式都受外层截止时间限制。
- `parallelism(2)` 将已提交但未完成的任务限制在两个以内。省略时允许整批在途。
- 默认首个失败会取消其余未完成的任务，包括尚未提交的元素。各项独立时用 `JoinPolicy.AWAIT_ALL`。
  映射函数内的受检异常需要包装。
- 取消后任务可能仍在运行。释放共享资源前，先检查 `executionExitConfirmed()`。线程池由应用关闭。

## 文档

[在线文档](https://monadrome.github.io/parallel-in-scope/zh/) ·
[快速上手](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/quickstart.md) ·
[使用指南](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/user-guide.md)

要并行执行不同操作（如读取用户和账户，再合成档案），可用一次性任务组。
另见[可运行示例](https://github.com/monadrome/parallel-in-scope/tree/v0.6.0/demo)和
[Resilience4j、Sentinel、Spring 集成示例](https://github.com/monadrome/parallel-in-scope/tree/v0.6.0/integrations)。

[参与贡献](CONTRIBUTING.md) · [Apache License 2.0](LICENSE)
