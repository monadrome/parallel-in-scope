[**English**](README.md) | [**中文**](README.zh-CN.md)

# parallel-in-scope

[![CI](https://github.com/monadrome/parallel-in-scope/actions/workflows/ci.yml/badge.svg)](https://github.com/monadrome/parallel-in-scope/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.monadrome/parallel-in-scope.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.monadrome/parallel-in-scope)
[![Java 8+](https://img.shields.io/badge/Java-8%2B-007396?logo=openjdk&logoColor=white)](https://github.com/monadrome/parallel-in-scope#compatibility-and-build)
[![License](https://img.shields.io/github/license/monadrome/parallel-in-scope)](LICENSE)
[![交互式演示](https://img.shields.io/badge/interactive--demo-live-blueviolet)](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)

> 最新稳定版：`0.4.1`。本版本新增类型化任务 key、请求级取消、在途 future 收养和运行时诊断。
> 从 `0.3.x` 升级请先阅读 [v0.4 迁移指南](docs/zh/migration-v0.4.md)。

`parallel-in-scope` 建立在应用已有的线程池和异步任务之上，用来管理任务的提交、取消和结束。
它提供结构化任务组、协作式取消、快速失败、上下文传播、有界调度，以及线程池死锁诊断。

## 环境要求

| 用途 | 要求 |
|---|---|
| 运行 | Java 8 或更高版本 |
| 构建 | JDK 25 LTS（编译期由 Error Prone/NullAway 强制检查） |
| 构建工具 | Maven 3.9.x |

发布构件仍是 Java 8 字节码。JDK 21 会被 enforcer 拒绝，运行 Maven 前请切换到 JDK 25。

## 最小示例

从 Maven Central 添加依赖：

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope</artifactId>
    <version>0.4.1</version>
</dependency>
```

下面是一个最小完整程序：一个执行器、一个批次和一个显式超时：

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

预期输出为 `SUCCESS:[1, 4, 9, 16]`。`map` 是同步调用，会阻塞调用线程；调用线程被中断不会取消批次。
超时必须显式选择 `timeout(...)` 或 `inheritTimeout(...)`。批次默认快速失败：首个失败会取消其余元素，包括尚未提交的元素；
`BatchOptions.joinPolicy(JoinPolicy.AWAIT_ALL)` 则让每个元素都跑完。

`Par.map` 接收 `Function`，受检异常必须包一层，例如使用 `java.io.UncheckedIOException`。在 `0.3.x` 中，
`valuesOrThrow()` 抛受检的 `ExecutionException`；`0.4.0` 改为非受检失败。

第一次调用前，先记住三条契约：

- **超时必须显式二选一。** 批次声明 `BatchOptions.timeout(name, duration)` 或
  `BatchOptions.inheritTimeout(name)`，不存在第三种状态：批次不会因为漏写超时而无界运行，显式超时会被外层
  deadline 封顶。
- **批次默认快速失败。** 第一个元素失败会取消同批其余元素，包括尚未提交的元素；`JoinPolicy.AWAIT_ALL`
  让每个元素都跑完。逐元素的结论读
  `ImmediateResult.termination()`（`SUCCESS`、`FAILED` 或 `CANCELLED`），需要归因时继续读取其中的
  `FailureCause` 或 `CancellationReason`。执行同步返回，结果无需 close；释放直接任务共享的资源前检查
  `executionExitConfirmed()`，嵌套任务须分别确认退出。
- **parallelism 默认不设额外上限。** `BatchOptions` 缺省即 `Integer.MAX_VALUE`，解析时被任务总数
  封顶——不写 `.parallelism(...)` 等于整批一次性提交。需要有界窗口就显式设置；0 或负数在入口
  被拒绝。

固定的一组异构命名操作——取用户、取账户，再组装档案——改用一次性任务组而不是批次。使用可复用的类型化 key：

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

`runAll()` 一次性消费声明并返回冻结结果，没有需要关闭的句柄。默认首个成员失败会取消其余成员
（`GroupStart.joinPolicy(JoinPolicy.AWAIT_ALL)` 让每个成员都跑完），成员超时则取消整个组。聚合读取使用冻结结果模型；开发线上的破坏性变更及其迁移方式见
[CHANGELOG](CHANGELOG.md)。

仍在使用稳定版 `0.2.0`？它的 API 不同（`GlobalPar` / `ParName`），请参阅
[v0.2.0 使用指南](https://github.com/monadrome/parallel-in-scope/tree/v0.2.0/docs/zh/user-guide.md)。

## 核心能力

- 面向同构输入的批量并发执行：`Par.map(...)`
- 面向异构任务、依赖关系和最终聚合的结构化任务组
- 批次或任务组内的快速失败取消
- 按作用域选择汇合策略：`JoinPolicy.FAIL_FAST`（默认）或 `JoinPolicy.AWAIT_ALL`
- 显式取消、deadline、请求信号以及父子任务取消传播
- 有界并发的滑动窗口提交
- 基于 Alibaba `TransmittableThreadLocal`（TTL）的跨线程上下文传播
- 冻结后的任务观测：`completions()`、组 `members()` 与 `terminal()` 结果
- 线程池等待图与死锁诊断，含跨执行器的环路检测
- 可选的入队拒绝：`rejectEnqueue` 配合 `SubmissionAwareBlockingQueue`

## 文档

| 入口 | 内容 |
|---|---|
| [在线文档](https://monadrome.github.io/parallel-in-scope/) | 已发布版本的使用指南 |
| [交互式演示](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) | 单文件交互式演示全部核心特性（英文界面） |
| [稳定版中文文档](https://monadrome.github.io/parallel-in-scope/zh/) | `0.4.1` 发布线指南 |
| [v0.4 文档源码](https://github.com/monadrome/parallel-in-scope/tree/v0.4.1/docs/zh) | 发布版冻结源码 |
| [English documentation](https://monadrome.github.io/parallel-in-scope/) | 英文稳定版入口 |
| [示例项目](https://github.com/monadrome/parallel-in-scope/tree/v0.4.1/demo) | 可运行示例与文章目录 |
| [集成示例](https://github.com/monadrome/parallel-in-scope/tree/v0.4.1/integrations) | 0.4.1：Resilience4j、Sentinel、Spring 独立示例 |

## 兼容性与构建

- 运行环境：Java 8+
- 构建 JDK：25（LTS）——编译期运行 Error Prone/NullAway，产物仍为 Java 8 字节码
- 构建工具：Maven 3.x
- 发布构件：`core/` 模块（`io.github.monadrome:parallel-in-scope`）；根 POM 是构建聚合器
- 示例：独立的 `demo/` 项目，不发布

```bash
mvn clean verify
mvn install -DskipTests -Dmaven.javadoc.skip=true
mvn -f demo/pom.xml test
```

## License

[Apache License 2.0](LICENSE)
