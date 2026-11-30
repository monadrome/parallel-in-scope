[**English**](README.md) | [**中文**](README.zh-CN.md)

# parallel-in-scope

[![Maven Central](https://img.shields.io/maven-central/v/io.github.monadrome/parallel-in-scope.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.monadrome/parallel-in-scope)
[![Java 8+](https://img.shields.io/badge/Java-8%2B-007396?logo=openjdk&logoColor=white)](#环境要求)
[![License](https://img.shields.io/github/license/monadrome/parallel-in-scope)](LICENSE)
[![交互式演示](https://img.shields.io/badge/interactive--demo-live-blueviolet)](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)

> 最新稳定版：`0.4.1`。
> 标注 *(0.5.0)* 的内容随即将发布的 `0.5.0` 提供。
> 升级前请查看 [CHANGELOG](CHANGELOG.md)，其中每项破坏性变更都附有迁移方式；
> 从 `0.3.x` 升级请先阅读 [v0.4 迁移指南](docs/zh/migration-v0.4.md)。

`parallel-in-scope` 建立在应用已有的线程池和异步任务之上，用来管理任务的提交、取消和结束。
它提供结构化任务组、协作式取消、快速失败、上下文传播、有界调度，以及线程池死锁诊断。

## 环境要求

- Java 8 或更高版本。
- Guava 和 Alibaba TransmittableThreadLocal（TTL）是本构件的常规依赖，由 Maven 或 Gradle 自动引入。

## 安装

从 Maven Central 添加依赖：

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope</artifactId>
    <version>0.4.1</version>
</dependency>
```

## 快速示例

下面是一个完整程序：一个执行器、一个批次和一个显式超时：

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

程序输出 `SUCCESS:[1, 4, 9, 16]`。每个批次都遵守以下规则：

- **`map` 会阻塞。** 调用是同步的，返回无需 close 的冻结结果。调用线程被中断不会取消批次。
- **超时必须显式二选一。** 声明 `BatchOptions.timeout(name, duration)` 或
  `BatchOptions.inheritTimeout(name)`。批次不会因为漏写超时而无界运行，显式超时会被外层 deadline 封顶。
- **批次默认快速失败。** 首个失败会取消同批其余元素，包括尚未提交的元素。*(0.5.0)*
  `BatchOptions.joinPolicy(JoinPolicy.AWAIT_ALL)` 则让每个元素都跑完。
- **parallelism 默认不设上限。** 不写 `.parallelism(n)` 时整批一次性提交。需要有界滑动窗口就显式设置；
  0 或负数会被拒绝。
- **受检异常必须包一层。** `Par.map` 接收 `java.util.function.Function`，受检异常需要包装，例如把
  `IOException` 包成 `UncheckedIOException`。

*(0.5.0)* 每个元素的 `ImmediateResult.termination()` 返回 `TaskTermination`，其类别为 `SUCCESS`、
`FAILED` 或 `CANCELLED`。失败携带 `FailureCause`，取消携带 `CancellationReason`，据此可以区分用户代码失败与提交被拒、
deadline 超时与快速失败中止。释放任务共享的资源前，先检查结果的 `executionExitConfirmed()`。

固定的一组不同命名操作（例如取用户、取账户，再组装档案）改用一次性任务组而不是批次。类型化 key
为每个成员命名，并用来读回它的值：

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

`runAll()` 只运行一次任务组并返回冻结结果，没有需要关闭的句柄。默认首个成员失败会取消其余成员，成员超时则取消整个组。
*(0.5.0)* 在 `group(...)` 之后紧接着调用 `.joinPolicy(JoinPolicy.AWAIT_ALL)`，可让每个成员都跑完。

## 核心能力

- 面向同构输入的批量并发执行：`Par.map(...)`
- 面向异构任务、依赖关系和最终聚合的结构化任务组
- 批次或任务组内的快速失败取消
- *(0.5.0)* 按作用域选择汇合策略：`JoinPolicy.FAIL_FAST`（默认）或 `JoinPolicy.AWAIT_ALL`
- *(0.5.0)* 类型化终态：`TaskTermination` 携带 `FailureCause` 或 `CancellationReason`
- 显式取消、deadline、请求信号以及父子任务取消传播
- 有界并发的滑动窗口提交
- 基于 Alibaba `TransmittableThreadLocal`（TTL）的跨线程上下文传播
- *(0.5.0)* `ContextExecutors`：在正确的 TTL 上下文中内联执行 Future 监听器和回调
- 冻结后的任务观测：`completions()`、组 `members()` 与 `terminal()` 结果
- 线程池等待图与死锁诊断，含跨执行器的环路检测
- 可选的入队拒绝：`rejectEnqueue` 配合 `SubmissionAwareBlockingQueue`

## 文档

| 入口 | 内容 |
|---|---|
| [在线文档](https://monadrome.github.io/parallel-in-scope/zh/) | 已发布的文档站点 |
| [5 分钟快速上手](https://github.com/monadrome/parallel-in-scope/blob/v0.4.1/docs/zh/quickstart.md) | 在新 Maven 项目中完成首次批量调用 |
| [使用指南](https://github.com/monadrome/parallel-in-scope/blob/v0.4.1/docs/zh/user-guide.md) | 配置、公共 API、执行语义和进阶能力 |
| [交互式演示](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) | 单页交互式演示全部核心特性（英文界面） |
| [示例项目](https://github.com/monadrome/parallel-in-scope/tree/v0.4.1/demo) | 可运行示例与文章目录 |
| [集成示例](https://github.com/monadrome/parallel-in-scope/tree/v0.4.1/integrations) | Resilience4j、Sentinel、Spring 独立示例 |
| [CHANGELOG](CHANGELOG.md) | 发布历史与破坏性变更的迁移方式 |

## 参与贡献

欢迎提交问题报告、文档修正和 pull request，请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md)。

## License

[Apache License 2.0](LICENSE)
