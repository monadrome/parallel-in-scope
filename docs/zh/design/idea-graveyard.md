# API 取舍与替代方案 <a id="idea-graveyard"></a>

这里按使用场景说明库的边界、取舍和替代方案。旧版 API 迁移见[升级说明](../index.md#upgrades)。

## 失败、重试与超时（Retry 和 Deadline） <a id="failure-and-timeouts"></a>

### 可配置的失败策略（Failure Policy）

[`JoinPolicy`](../user-guide.md#join-policy) 只改变决定结局的时机。
默认 `FAIL_FAST` 在首个失败时取消同伴，`AWAIT_ALL` 让失败或被直接取消的成员单独结束。
两者共用截止时间、`cancelOn`、父级取消和归因逻辑。失败仍保留 `FailureCause`，
作用域仍报告 `FAILED`，`orThrow()` 仍会抛出失败。

- `IGNORE`、`COLLECT` 或 `PARTIAL` 状态重复了单项 `TaskTermination`，也会削弱 `orThrow()`。
- 开放策略或用户谓词需要暴露或复制内部取消状态机，并在收敛线程上跑用户代码。
  自定义取消条件可用 `AWAIT_ALL` 配合 `cancelOn(signal)`，归因为 `CANCELLED_BY_CALLER`。
- 前 k 个成功需要单独返回赢家，见 [`raceK(k)`](../user-guide.md#race-k)。
- 成员可选标记与 `GroupValues` 中合法的成功值 null 冲突。降级前用 `Checkpoints.checkpoint()`
  检查取消，避免宽泛的 `catch` 吞掉中断或取消。返回降级值算成功，业务自行统计。
- 运行时默认策略会悄悄改变已有批次的行为，所以每个作用域单独选择。

### 重试（Retry）

一次 HTTP POST 能否安全重放、哪些异常能重试、如何退避和加抖动，都取决于下游。
重试还会影响并发窗口、尝试次数的统计，以及哪一次失败才应取消同伴。
把重试放进任务函数，或使用 Resilience4j、Failsafe、Spring Retry。
此时所有尝试共用一个窗口位置，框架只看到该任务的最终结局。

### 批次元素的独立 deadline

映射的所有元素共享批次预算，逐项计时会增加定时器。单次 I/O 可另设客户端超时。

```java
httpPar.batch("fetch", Duration.ofSeconds(5))
        .map(urls, url -> httpClient.fetch(url, Duration.ofSeconds(2)))
        .runAll()
        .orThrow();
```

需要给成员或汇合单独分配预算时，用任务组的 `TaskOptions.timeout(Duration)`。
组预算仍是上限，成员超时会使整组超时。若希望成员自行处理这次超时，
把较短的超时设在[嵌套批次](../user-guide.md#nested)或客户端的单次调用上。

### 无 deadline 工厂（`unbounded()`）

`runAll()` 和 `raceK(k)` 的同步等待不会因调用方中断而取消，调用方也拿不到运行句柄。
顶层若没有截止时间，一个不响应中断的任务可能让调用线程一直等下去。
限定为显式超时或继承预算能让漏写预算在编译期暴露，`unbounded()` 会削弱这层保护。

长任务可以设宽松的运维上界，例如 `par.batch("nightly-rebuild", Duration.ofHours(6))`。
嵌套批次可用 `par.batchInheriting(name)` 共享这一截止时间。
`ChronoUnit.FOREVER.getDuration()` 也会解析为有限时间，默认清理等待却可能长得近乎无限。
取消后无需等待执行退出时设 `closeGrace(Duration.ZERO)`。

只有出现任何有限上界都会造成伤害的具体用例，并同时给出无截止时间的活性方案，才重开讨论。

## 任务组合与 Future <a id="composition"></a>

### 异构任务组合（invokeAll for Different Callables）

[类型化任务组](../user-guide.md#task-group)已能用 `TaskKey<T>` 声明独立的异构 `Callable`，
按原键读取结果，也能在全部成功后通过 `GroupValues` 做一次汇合。
无类型的 `invokeAll` 重载丢失类型信息，任意依赖图则引入另一套编排机制。

### 任务编排 / 链式组合（thenApply, thenCompose, exceptionally...）

批次和任务组管理并发、上下文、取消和结果。全成功后的一次汇合可用 `combine`。
再引入 Future 链和通用依赖图会重复 Guava `Futures.transform`、`CompletableFuture`
或 [cffu](https://github.com/foldright/cffu) 的编排、变换和恢复能力。需要这些能力时，
在应用边界把整个批次作为一个步骤。

### 内置受检异常映射接口（ThrowingFunction）

`BatchStart.map` 接收 JDK `Function`，其 `apply` 不能声明受检异常。
内核已经把任务包装成 `Callable`，更改签名不会改善取消、截止时间或失败归因。
替换 `Function` 会破坏二进制兼容和持有 `Function` 变量的调用点，
新增同名重载又会让隐式类型的 lambda 产生二义性。

调用方按自己的错误、重试和告警策略包装成非受检异常，或返回领域结果。
需要直接抛受检异常时用收 `Callable` 的组成员，单个任务也可建组，汇合可用 `Combiner`。
只有用户明确提出时，才重新讨论内置受检异常映射接口。

### CompletableFuture 作为返回类型

Guava `ListenableFuture.addListener` 要求显式指定执行器，`thenApplyAsync` 省略执行器时
可能把阻塞 I/O 放入公共池。内核已经用 Guava 原语处理完成和取消。
再提供一套 Future 返回类型就要维护两套语义。需要互操作时，在[应用边界](../recipes.md#futures)
用 `FutureCallback` 或专用适配库桥接。

### Streaming / Reactive 输入（Flux, Stream, Iterator）

`map` 接收有限的 `Collection`。调用 `runAll()` 或 `raceK(k)` 时，库按输入快照的大小限制窗口、创建全部执行 future 并绑定取消，
提交和最终统计都依赖这份有序快照。惰性输入和响应式背压另有自己的需求和取消协议。
有限流先用 `stream.collect(Collectors.toList())` 收集，持续输入交给 Reactor 等流式框架。

## 并发上限与执行器（Executor） <a id="concurrency"></a>

### 动态并发调整（Adaptive Concurrency）

`parallelism(10)` 给出可排查的上限。Vegas、Gradient、AIMD 等算法需要按环境调参，
区分排队和执行延迟，还要识别上游限流。应用可用 Netflix `concurrency-limits` 等工具
独立采样，在每个批次开始前传入新上限。

```java
httpPar.batch("fetch", Duration.ofSeconds(30))
        .parallelism(adaptiveLimiter.currentLimit())
        .map(urls, this::fetch)
        .runAll()
        .orThrow();
```

### 任务优先级（Intra-Batch Priority）

批次内按输入顺序提交，同一映射函数的结果按输入索引定位。
优先队列会打乱提交顺序，可能让低优先级任务饥饿，快速失败时它们甚至来不及提交。
有先后要求时先排序，紧急程度不同的请求可拆成多个批次。

### 提交期 caller-thread 回退选项（`runOnCallerThread`）

在执行器上选择是否让调用线程执行任务。逐次调用设置回退策略，既可能让任务
意外占用提交线程，也可能与执行器的拒绝策略冲突。直接执行器会当场执行任务。
`ThreadPoolExecutor.CallerRunsPolicy` 在饱和时让提交线程执行普通任务，
但在线程池关闭后可能静默丢弃任务。[汇总任务有额外的内联限制](../reference/diagnostics.md#executor-registration)。
两种路径都会隔离借用线程的中断标志，
代价是任务执行期间发给调用线程本身的中断也可能丢失。

### 自动清理已取消任务（Automatic Purge）

已取消的 future 可能留在 `ThreadPoolExecutor` 队列里，直到工作线程取走。
自动清扫需要在取消路径上维护每池的合并延迟、准入阈值和顺序保证，成本高于清除过期引用的收益。
0.3.0 移除该功能，由池所有者在维护时调用 `ThreadPoolExecutor.purge()`。
若重新评估，先考虑将同一池的多次清理请求合并。

## 监控与诊断（Metrics） <a id="observability"></a>

### 任务进度上报（Progress Reporting）

`runAll()` 和 `raceK(k)` 返回时只提供冻结的终态，进度流需要另一个线程旁观。
进度上报需要区分最新快照、事件流和活性证据，
还要规定观察者线程、订阅、回放、缓冲与合并、背压以及重试次数的含义。

“已处理 42/100 个 SKU”是否包括跳过或重试，只有业务知道。任务代码可直接发布计数。
成员终态读 `TaskExitObservation`，卡住时查[执行器依赖报告](../reference/diagnostics.md#nested-observation)
和池指标，取消响应看检查点。只有用户明确提出时，才重新讨论进度上报。

### 任务负载声明与阻塞检测（`TaskType`）

0.4 的 `COMPUTE`、`BLOCKING` 和 `UNKNOWN` 声明以及线程 CPU 时间筛查在 0.5.0 移除。

- 比对只能抓到明知会阻塞却接错池的任务，发现不了深层 JDBC、同步日志或后来新增的 RPC。
  直接拒绝还会误伤如实声明的任务，例如计算过程中等待嵌套批次也算阻塞。
- GC、安全点和 CPU 配额限流都会干扰 CPU 时间与实际耗时的比值。阈值未经负载校准，
  每次筛查还要在任务执行前后分别读取线程 CPU 时间和实际时间，再更新两项累计值。

用应用自己的 `IoPar`、`CpuPar` 类型在编译期防止接错池。测试或预发环境可用 BlockHound
查找计算线程上的阻塞调用。只有出现足够轻量、可常开又无需按环境校准的可靠信号才重新评估。

### 线程池饥饿采样（Starvation Observation）

0.4 的 `ParRuntime.openThreadPoolStarvationObservation(Duration)` 用于检测直接提交给池的工作。
它需要独立控制线程和多个采样间隔，只在关闭时报告 `POTENTIAL_STARVATION`。
提前关闭可能得到 `NO_ISSUE`，采样可能失败，忘记关闭还会让运行时服务在 `close()` 后存活。
0.5.0 移除了这项能力。

Micrometer `ExecutorServiceMetrics`、JMX 或 APM 可持续采集池大小、活跃数、队列深度和完成数。
线程全忙、队列积压且完成数不前进时即可告警。库内工作继续用 `executorDependencyReport()` 查依赖关系。

## Spring 与其他框架 <a id="integrations"></a>

### Spring Boot Starter 集成 <a id="spring-wiring"></a>

`@Parallel` 会隐藏执行器、并行度和超时。维护 Spring Boot 2.x/3.x 的自动装配和条件配置，
只省去一小段显式注册代码。核心保持框架独立，应用在 `@Configuration` 中提供
[`ParRuntime`](../user-guide.md#build-the-execution-topology) 和按用途绑定的 `Par`。

### 其他系统的职责 <a id="不会有的东西"></a>

以下特性与 parallel-in-scope 的定位有根本冲突，不会被考虑：

| 特性 | 理由 |
|---|---|
| **分布式任务调度** | parallel-in-scope 是 JVM 内工具，不是 Temporal / Airflow |
| **持久化 / 断点续传** | 批量执行是瞬时的，没有状态持久化的需求 |
| **跨进程 Deadline 传播** | 需要 RPC 框架级集成（gRPC deadline），超出作用域 |
| **Work-Stealing 调度** | 用 `ForkJoinPool` 作为底层 executor 即可，不需要重新实现 |
| **Kotlin Coroutine 集成** | Kotlin 有自己的结构化并发（`coroutineScope`），不需要 Java 方案 |
