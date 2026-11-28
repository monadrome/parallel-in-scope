# Idea Graveyard

> 本文部分示例保留历史 API。当前应用装配使用 `ParRuntime.builder()`、`BatchOptions`/`TaskOptions` 和 `TaskKey<T>`，请以[使用指南](../user-guide.md)和 [v0.4 迁移指南](../migration-v0.4.md) 为准。


> 本页记录了我们**认真考虑过但最终决定不实现**的特性，以及拒绝的理由。
>
> 如果你打算为 parallel-in-scope 提一个 feature request，建议先看看这里——你的想法可能已经被讨论过了。

---

## 可配置的失败策略（Failure Policy）

**请求：** 提供 `failFast(false)` 或 `FailurePolicy.CONTINUE` 选项，让某些子任务失败后其余任务继续执行。

**现状（0.5.0 起）：** 每个批次或组在准入时声明一个 `JoinPolicy`，只有两个取值：默认的
`FAIL_FAST`，以及 `AWAIT_ALL`（全部成员落定时才决定作用域结局，失败或被直接取消的成员只结束它自己）。
用法见[使用指南](../user-guide.md#join-policy)。下面列出的其余形式仍然不做。

**曾经的拒绝与这次的不同：** 我们曾经实现过 `failFast` 开关，后来主动删除了它，理由有三条。
`AWAIT_ALL` 是在逐条回答这些理由之后才加入的：

1. **结果模型爆炸。** `AWAIT_ALL` 不新增任何结果状态。每个成员本来就有自己的 `TaskTermination`，
   fail-fast 下失败的批次也已经是"1 个 FAILED + 若干 SUCCESS + 其余 ABORTED_BY_FAIL_FAST"；作用域终止
   仍是 SUCCESS / FAILED / CANCELLED 三态，有一个失败就是 `FAILED`，`orThrow()` 的门槛不变。
2. **取消语义模糊。** 变化的只是"何时决定结局"，不是取消本身。deadline、`cancelOn`、外层作用域和
   `close()` 在两种策略下以同样方式取消并中断；`bind()` 只按策略选择用哪个聚合来判定结局，
   之后的提交、级联、中断、归因、冻结都是同一条路径。
3. **隐藏了真正的问题。** 失败仍是 `FAILED` 并保留 `FailureCause`，作用域仍报告第一个失败，
   `orThrow()` 仍抛出它；默认仍是 fail-fast。

在任务函数里 catch 业务异常、返回包装类型的做法依然可用，但它要求每个调用点都写包装类型、
在降级前调用 `Checkpoints.checkpoint()`，降级的元素算作成功，失败计数要业务自己维护；
宽泛的 `catch (Exception e)` 还会把 deadline 或 `cancelOn` 投递的取消当成下游失败、清掉中断标志。
当每个元素都是独立的工作单元时，`AWAIT_ALL` 让框架记录失败，而不是让业务把失败伪装成成功。

**仍然不做的：**

- **`IGNORE`、`COLLECT` 或 `PARTIAL` 作用域状态。** 部分结果已经由 `results()` 中每个成员的
  `TaskTermination` 表达，第三种作用域状态只会重复它并削弱 `orThrow()`。
- **开放的取消策略接口或用户谓词。** 它要么暴露包私有的 token，要么公开镜像其状态机，还会让用户代码
  跑在收敛线程上。`AWAIT_ALL` 加 `cancelOn(signal)` 已能表达"按我的规则取消"，归因为
  `CANCELLED_BY_CALLER`。
- **"先到 k 个成功"作为第三种策略。** 它返回 k 个赢家而不是按输入对齐的结果，属于单独的入口
  （提案 P0040）。
- **成员级 optional 标记与运行时级默认策略。** 前者与 `GroupValues` 中 null 即成功冲突，可降级的
  成员自己返回降级值；后者会悄悄改变所有现有 `map` 调用点的含义。

---

## 任务编排 / 链式组合（thenApply, thenCompose, exceptionally...）

**请求：** 像 `CompletableFuture` 那样支持链式编排：`map(...).thenApply(...)`, `exceptionally(...)`, 或者更高级的 DAG 编排（A 和 B 并行，C 依赖 A+B）。

**为什么不做：**

parallel-in-scope 是一个**批量并行执行器**，不是通用异步编排框架。这两者的设计目标是正交的：

- **批量执行器**关注的是：并发控制、取消传播、上下文传递、监控。输入是同构列表，输出是同构结果。
- **异步编排框架**关注的是：任务间的依赖关系、异常恢复、结果变换。输入是异构任务图。

Java 生态已经有成熟的编排方案：`CompletableFuture`、Guava `FluentFuture`/`Futures.transform()`、[cffu](https://github.com/foldright/cffu)。我们没有理由重新造这些轮子。如果 parallel-in-scope 也提供 `thenApply`，用户面对的是两套风格不同的 Future 链，反而增加心智负担。

**替代方案：** 把 parallel-in-scope 当作编排链中的一个"节点"——它负责批量执行，编排交给 Guava 或 CF：

```java
// 阶段 1：批量获取
TaskBatchResult<Price> prices = par.map("io-pool", skuList, this::fetchPrice, opts);

// 阶段 2：用 Guava 编排后续逻辑
ListenableFuture<List<Price>> allPrices = Futures.allAsList(prices.getResults());
ListenableFuture<Report> report = Futures.transform(allPrices, this::buildReport, executor);
```

---

## 重试（Retry）

**请求：** 内置重试机制（示意：`retry(3).backoff(100, MILLISECONDS)`）。

**为什么不做：**

重试看起来简单，但它是一个**策略密集型**问题——每个决策点都是业务相关的：

| 决策点 | 选项 |
|---|---|
| 重试哪些异常？ | 所有异常？仅 IOException？排除 IllegalArgumentException？ |
| 退避策略？ | 固定间隔？指数退避？抖动？ |
| 幂等性？ | 重试一个 HTTP POST 安全吗？ |
| 重试时是否占用并发窗口？ | 占用则降低吞吐，不占用则可能超出并发限制 |
| 重试的结果算成功还是另一种状态？ | 影响批次结果 `terminationKindCounts()` 的统计语义 |

把这些策略内置到框架中，要么做得太简单（覆盖不了实际场景），要么做得太复杂（变成了 Resilience4j）。无论哪种，都偏离了 parallel-in-scope 的定位。

更根本的问题是：**重试和 fail-fast 存在语义冲突。** parallel-in-scope 承诺"任一任务失败立即取消整批"。如果引入重试，一个任务失败后到底是立即取消同伴还是先重试？这两个语义会打架。

**替代方案：** 在任务函数内部实现重试，或者使用专门的重试库（Resilience4j、Failsafe、Spring Retry）：

```java
par.map("io-pool", urls, url -> {
    return retryPolicy.execute(() -> httpClient.fetch(url));
}, options);
```

---

## 任务优先级（Intra-Batch Priority）

**请求：** 支持批次内任务的优先级排序，让重要的任务先执行。

**为什么不做：**

`ParOptions` 曾经有一个 `priority` 字段（已移除），原本设想用于 `SubmissionAwareBlockingQueue` 的**批次间调度**（多个 `map` 调用竞争同一个线程池时，高优先级批次的任务先出队），但从未实际使用，因此被清理掉了。

批次内优先级不实现的原因：

1. **同构假设。** `map(list, function)` 对列表的每个元素应用同一个函数——这些任务在语义上是等价的，谁先谁后不应该影响最终结果。如果某些元素确实比其他重要，说明它们不该在同一个批次里。
2. **滑动窗口语义冲突。** 当前的滑动窗口按列表顺序提交，简单可预测。引入优先级需要一个 PriorityQueue，增加复杂度，而且在 fail-fast 语义下意义有限——整个批次要么全成功，要么在第一个失败时取消。
3. **调试困难。** 按列表顺序执行，出问题时 `index=42 的任务失败了` 很容易定位。引入优先级后，执行顺序不再与输入顺序对应，排查难度上升。

**替代方案：** 如果不同元素有不同的紧急程度，拆成多个批次分别调用；或者在提交前对列表排序。

---

## Spring Boot Starter 集成

**请求：** 提供 `parallel-in-scope-spring-boot-starter`，自动注入线程池、通过 `@Parallel` 注解声明并行任务。

**为什么不做：**

1. **依赖独立性。** parallel-in-scope 的核心价值之一是**不依赖应用框架**（运行时依赖仅为 Guava 和 TTL）。引入 Spring 依赖意味着一个 `spring-boot-starter` 模块需要 Spring Boot 2.x/3.x 兼容矩阵、autoconfiguration、条件装配——维护成本远高于核心功能。
2. **注册机制已经够简单。** `ParConfig.builder().executor("name", executor)` 可在构建配置时完成注册。在 Spring 项目中，写一个 `@Configuration` 类即可，不需要框架级集成。
3. **注解魔法的危害。** `@Parallel` 注解看起来很酷，但它隐藏了关键的并发参数（并行度、超时、执行器），让开发者在不理解底层行为的情况下使用并发工具——这与 parallel-in-scope "显式优于隐式"的设计哲学相悖。

**替代方案：** 在 Spring 项目中手动配置（约 10 行代码）：

```java
@Configuration
public class ParallelInScopeConfig {
    @Bean
    public Par parallelExecutor(
            @Qualifier("ioPool") ExecutorService ioPool,
            @Qualifier("cpuPool") ExecutorService cpuPool) {
        ParConfig config = ParConfig.builder()
            .executor("io-pool", ioPool)
            .executor("cpu-pool", cpuPool)
            .build();
        return new Par(config);
    }
}
```

---

## 批次元素的独立 deadline

**请求：** 为 Par.map 中每个元素分别设置 timeout。

**为什么不做：**

Par.map 的同构元素共享批 deadline，不为每个元素新增 timer。组成员与 combine 已支持
TaskOptions.timeout(Duration)，有效 deadline 被组预算封顶；紧成员预算到期使整组 TIMEOUT。
需要独立预算时使用类型化组，阻塞操作仍配置客户端 timeout。

```java
httpPar.map(urls, url -> {
    return httpClient.fetch(url, /* requestTimeout = */ Duration.ofSeconds(2));
}, BatchOptions.timeout("fetch", Duration.ofSeconds(5)));
```

---

## CompletableFuture 作为返回类型

**请求：** 用 `CompletableFuture` 替代 Guava `ListenableFuture` 作为 API 返回类型，或者至少提供 CF 适配。

**为什么不做：**

1. **`ListenableFuture` 是更好的并发原语。** 它的 `addListener(Runnable, Executor)` 强制指定回调执行的线程池，避免了 `CompletableFuture` 中臭名昭著的 `ForkJoinPool.commonPool()` 默认行为和 `thenApply` vs `thenApplyAsync` 的混淆。
2. **内部基础设施绑定。** `SlidingWindowSubmitter` 使用内部 `ListenableCompletionService`、`SettableFuture`、`FluentFuture.withTimeout()`、`Futures.allAsList()` 等 Guava 原语构建——这些是核心机制，不是可替换的表面 API。提供 CF 适配层意味着维护两套 Future 语义。
3. **互操作可以显式完成。** Guava 没有内置 `ListenableFuture` 到 `CompletableFuture` 的转换 API；如果调用方确实需要 CF，可以在应用边界通过 `FutureCallback` 完成一个小型适配器，或选用专门维护的互操作库。

---

## Streaming / Reactive 输入（Flux, Stream, Iterator）

**请求：** 支持 `Stream<T>` 或 `Flux<T>` 作为输入，实现惰性加载 + 并行执行。

**为什么不做：**

parallel-in-scope 要求输入是一个**已物化的 `List<T>`**，这是刻意的：

1. **总量必须提前已知。** 库会将并行度 clamp 到 `min(parallelism, taskSize)`——如果不知道总量，无法做这个优化。批次结果的状态统计也依赖于预知总任务数。
2. **滑动窗口需要随机访问。** `SlidingWindowSubmitter.submitAll()` 按索引提交 prepared tasks，全部执行 future 在提交前就已准备并绑定。流式输入无法提供这种随机访问模式。
3. **背压语义冲突。** 响应式流的背压机制和滑动窗口是两种不同的流控范式。让它们共存在同一个执行模型中会互相干扰，语义变得不可预测。

**替代方案：** 先收集再提交。如果数据源是流式的，在入口处物化为列表：

```java
List<Item> items = stream.collect(Collectors.toList());
par.map("io-pool", items, this::process, options);
```

---

## 异构任务组合（invokeAll for Different Callables）

**请求：** 用无类型 invokeAll 重载族协调不同返回类型，或支持任意依赖图。

**为什么不做：**

TaskGroup 已按名称、声明类型和 `GroupValues` key 快照支持独立异构 Callable；各成员有自己的最终观测。
被拒绝的是无类型 invokeAll 重载族与任意依赖图，不是异构组本身。独立任务使用现有组，
全成功后的单一末端汇合使用可选 combine：

```java
TaskKey<User> user = TaskKey.named("user");
TaskKey<Order> order = TaskKey.named("order");
TaskGroupResult<Void> result = runtime.group("load", Duration.ofSeconds(3))
        .par(user, ioPar, () -> fetchUser(id))
        .par(order, ioPar, () -> fetchOrder(id))
        .runAll();
```

---

## 动态并发调整（Adaptive Concurrency）

**请求：** 根据任务延迟、错误率、系统负载自动调整并发窗口大小。

**为什么不做：**

自适应并发（如 Netflix 的 `concurrency-limits` 库）是一个独立的、复杂的领域：

1. **算法选择困难。** Vegas、Gradient、AIMD……每种算法都有适用场景和调参需求。内置任何一种都意味着为所有用户做了选择。
2. **可观测性要求高。** 自适应算法需要持续采样延迟百分位、区分排队延迟和执行延迟、识别上游限流——这些超出了 parallel-in-scope 的职责范围。
3. **可预测性优先。** parallel-in-scope 的定位是"你设了 `parallelism(10)`，它就严格跑 10 个"。这种确定性在排查线上问题时非常宝贵。自适应系统在出问题时，你首先得排查"此刻的并发度是多少、为什么是这个值"——调试难度显著上升。

**替代方案：** 在 parallel-in-scope 外部实现自适应逻辑，动态传入不同的 `parallelism` 值：

```java
int concurrency = adaptiveLimiter.currentLimit();
BatchOptions opts = BatchOptions.timeout("fetch", Duration.ofSeconds(30)).parallelism(concurrency);
```

---

## 内置受检异常映射接口（ThrowingFunction）

**请求：** 让 `Par.map` 的元素函数可以直接声明受检异常。现状是它收标准 `java.util.function.Function`，其 `apply` 不能声明 `throws`，因此元素体里做 HTTP、JDBC、文件这类 IO 时必须自己 try/catch 包成非受检异常；而同一份工作写在 group 成员或 combine 上就不必，因为那些入口本来就收 `Callable` / `Combiner`。

**为什么不做：**

1. **换不来任何结构化并发保证。** 执行内核本来就以 `Callable` 形态运行每个任务代码（`map` 内部只是把 `Function` 包一层 `Callable`），取消、deadline 与失败归因在两种签名下完全相同。改签名只是把"包装"这个动作从调用方挪到签名里，库的能力一点没变。
2. **公共表面积与迁移成本不成比例。** 新增一个公开函数式接口 `ThrowingFunction<T, R>`，同时替换 `Par.map` 的参数类型：对持有 `Function` 变量的调用点是源码级破坏，二进制同样不兼容，还要配一篇迁移文档。为省一次 try/catch 付这些代价，不划算。
3. **"新增重载"这条折中路本来就堵死。** `map(Collection, Function, ...)` 与 `map(Collection, ThrowingFunction, ...)` 对无显式类型的 lambda 调用点会产生二义性，两个函数式接口无法共存于同名重载——所以只能在"改签名"和"不改"之间二选一。
4. **包装策略属于调用方。** 是改抛非受检异常、还是返回领域结果类型，取决于应用的错误模型以及调用链上的重试/告警策略；库替你决定，等于把策略焊死在公开 API 上。标准 JDK `Function` 也更小、更熟悉，调用方不必再学一个词根相同的库内类型。

**替代方案：** 在元素函数体内完成包装——捕获受检异常后改抛非受检异常，或返回显式领域结果。需要更强表达力时，把会抛的工作交给 group 成员（收 `Callable`，可直接声明 `throws`）；单任务用单成员组，把纯映射留给 `map`。

**状态：** 该方向已由用户**明确否决并关闭**（2026-09-25），不是"暂缓"。结论与每种备选签名的否决理由见 `design/decision-log.md` 对应条目；除非用户明确重启该决策，后续不再重开。

---

## 提交期 caller-thread 回退选项（`runOnCallerThread`）

**曾经存在：** `TaskOptions`/`BatchOptions` 上的提交期选项，在绑定的 executor 拒绝任务时把任务代码借到提交线程上 inline 执行。0.3.0 发布前被**主动删除**，从未进入任何已发布版本。

**为什么删除：**

1. **安全优先于表达力。** 它让用户代码跑在调用方未必预期的线程上：提交线程可能是调用方的请求线程、库的 submitter 线程或任何拒绝处理器所在线程，每一处都需要单独的隔离论证才能不出 bug。
2. **贴近 JDK 习语。** 拒绝时如何处置是 `RejectedExecutionHandler` 的职责，在注册 executor 时声明一次即可。再加一个逐次提交的选项表达同一个决策，是职责重复——两份声明还可能互相矛盾。

**承认的能力缺口：**

1. **覆盖面变窄。** 该选项对任意 `ExecutorService` 都生效；`CallerRunsPolicy` 只对 `ThreadPoolExecutor` 生效。使用其他池实现的用户失去这条回退，需要自己包一层"拒绝即 `run()`"的装饰器（写法见迁移指南）。
2. **背压语义补不回来。** 库内建的回退会把提交线程占在提交机制内部，池饱和时后续元素的提交自然变慢；执行器侧的处理器能复现执行本身，复现不了批次提交内部的这种节流时序。

**替代方案：** `MoreExecutors.newDirectExecutorService()`（每个任务都 inline，契约即如此）或 `ThreadPoolExecutor` + `CallerRunsPolicy`（饱和时 inline）。被借用线程的中断标志与 `SubmissionScope` 隔离由内核的 `run()` 承担，与走哪条路径无关。

---

## 无 deadline 工厂（`unbounded()`）

**请求：** 为 `BatchOptions`/`TaskOptions`/`ParRuntime.group` 补一个「不设上限」的工厂，作为 `timeout(...)` 与 `inheritTimeout(...)` 之外的第三种选择。

**为什么不做：**

1. **deadline 是同步作用域唯一的活性来源。** `map`/`runAll` 不可中断地等待，调用方中断不取消执行，公开面也没有运行句柄。无 deadline 的顶层作用域里，一个不配合中断的任务代码会让调用线程永远挂住，没有任何出口。
2. **「二选一、无第三态」是刻意的。** 漏写 timeout 编译不过；`unbounded()` 不消除任何遗漏，只是给「不设上限」一个被认可的名字，削弱这层刻意保留的摩擦。
3. **表达力已经够了。** 「长」任务写一个宽松的运维上界即可，它同时是生产防护；代价只是每个作用域一个定时器，作用域落定即移除。「永远」几乎从来不是真实需求。

**替代方案：**

```java
TaskBatchResult<Report> reports = par.map(shards, this::rebuild,
        BatchOptions.timeout("nightly-rebuild", Duration.ofHours(6)));
```

嵌套调用用 `inheritTimeout(...)` 继承外层预算。`ChronoUnit.FOREVER` 这类天文数字也会被接受并解析为有限 deadline，但执行永远不退出时，取消后的清理等待也近乎无限；需要「取消后不等」就显式写 `closeGrace(Duration.ZERO)`。

**重开条件：** 出现「任何有限上界都有害，而不只是不便」的具体用例，并同时给出无 deadline 作用域的活性方案。

---

## 任务进度上报（Progress Reporting）

**请求：** 提供任务/批次级进度 API——已处理计数、百分比、事件流或心跳，让调用方能实时看到批次跑到哪了。

**为什么不做：**

1. **与同步作用域模型不匹配。** `map`/`runAll` 在调用线程上同步执行到完成或失败，公开面没有运行句柄；调用方拿到结果的唯一时刻是作用域返回，此时已是终态。活进度流只对"另一个线程旁观运行中的批次"有意义，而异步旁观正是结构化并发刻意消除的交互形态。
2. **真实需求已被观测分层覆盖。** 终态观测（`TaskExitObservation`/`TaskGroupResult`）随作用域出口冻结返回；"是不是卡住了"由执行器等待图和监控体系的执行器指标承担；取消的推进由检查点取消确认表达。进度流会成为又一套观测机制，拖着订阅、回放、背压、观察者 executor 一整套新契约。
3. **进度是业务语义。** "已处理 42/100 个 SKU"里 total 与计数的含义只有业务代码知道；框架内的通用计数器表达不了"跳过的算不算""重试的算不算第二遍"。库的唯一用户扩展点就是任务代码本身——在任务体内向自己的监控发布计数，语义最准确。
4. **契约成本与收益不成比例。** 对 12+ 系统的一手调研（2026-11-12）表明，一个诚实的进度 API 必须区分最新快照、事件流、活性证据三层，并定义观察者线程模型、缓冲/合并策略与重试 attempt 语义。为一个自助包装即可满足的需求引入这套表面，违背项目的减法哲学。

**替代方案：**

```java
AtomicLong done = new AtomicLong();
par.map("io-pool", urls, url -> {
    try {
        return httpClient.fetch(url);
    } finally {
        metrics.gauge("fetch.done", done.incrementAndGet());
    }
}, options);
```

诊断"批次是不是卡住了"用执行器等待报告和池的执行器指标；成员级终态用组返回的 `TaskExitObservation`。

**状态：** 该方向已由用户**明确否决并关闭**（2026-11-15），不是"暂缓"。调研结论与否决理由的归档见 `design/decision-log.md`；后续不再重开。

---

## 自动清理已取消任务（Automatic Purge）

**请求：** 任务取消后，由库自动从用户 executor 队列里清除已取消的 Future。

**为什么不做：** 已取消的 Future 在 worker 消费前会一直留在 `ThreadPoolExecutor` 队列里，但让库来清扫，就要在取消这条延迟敏感路径上挂一套每池维护协议——合并延迟、准入阈值和顺序保证的成本超过它清除的过期引用。该能力曾实现过，于 0.3.0 移除：队列清理归 executor 所有者。

**替代方案：** 应用在自己的维护边界调用 `ThreadPoolExecutor.purge()`；取消路径保持常数时间。

**状态：** 0.3.0 移除。事件合并 purge 的设计保留在 `dev/experimental` 分支，若未来恢复自动 purge，从该设计起步。

---

## 任务负载声明与阻塞检测（`TaskType`）

**请求：** 让任务和条目声明负载类型（`COMPUTE`/`BLOCKING`），由库比对两侧声明，或用线程 CPU 时间筛查计算池里的阻塞任务。

**为什么不做：** 0.4 提供过这套能力，0.5.0 将其删除（ADR 0016）。

1. **比对只能抓到接线错误。** 只有作者明知任务会阻塞、标了 `BLOCKING`、却把它交给计算池时才会告警。常见的事故是作者不知道任务会阻塞（藏在深处的 JDBC、同步日志、后来加的 RPC），这类任务不会有声明。
2. **CPU 时间筛查只是启发式。** GC、safepoint、CPU 配额限流都会让 CPU 时间与执行时间之比失真，阈值没有经过真实负载校准，被筛查的每次执行还要额外读线程 CPU 时间和墙钟时间。
3. **改成拦截更糟。** 等待嵌套批次也算 `BLOCKING`，如实声明的计算任务会被拒绝；类型要到提交时才知道，标错一次就是一次失败的生产请求。

**替代方案：**

- 防接线错误：给每个池的 `Par` 包一层应用自己的类型（例如 `IoPar`、`CpuPar`），需要 IO 池的服务只接收 `IoPar`，接错池直接编译失败。
- 防"不知道会阻塞"：在测试或预发环境运行 BlockHound 这类阻塞调用检测工具，把计算池线程标记为不允许阻塞。

**重开条件：** 出现一种在支持的 JVM 上开销低到可以常开、且不需要按环境校准就可靠的阻塞信号。

---

## 线程池饥饿采样（Starvation Observation）

**请求：** 由库定期采样注册池的计数器，在 worker 全忙、队列积压且完成数不前进时报告 `POTENTIAL_STARVATION`。

**为什么不做：** 0.4 提供过 `ParRuntime.openThreadPoolStarvationObservation(Duration)`，0.5.0 将其删除。

1. **它看的是库不运行的工作。** 目标是直接 `pool.execute(...)` 的任务；经由 `Par`、`TaskGroup`、`TaskBatch` 准入的工作已有精确的执行器等待图。
2. **监控体系已经做得更好。** Micrometer 的 `ExecutorServiceMetrics`、JMX 或 APM agent 持续导出同样的计数器并能告警；该 scope 只在关闭时发布报告，请求卡住时无法告警。
3. **正确使用成本高。** 需要独立的控制线程、跨越多个采样间隔的窗口，还要处理采样失败和提前关闭得到的 `NO_ISSUE`；忘记关闭会让 runtime 在 `close()` 后继续保留服务。

**替代方案：** 在监控体系里观察注册池的池大小、活跃数、队列深度和完成任务数；经由本库准入的工作继续用 `executorWaitReport()` 查看等待环。

---

## 不会有的东西

以下特性与 parallel-in-scope 的定位有根本冲突，不会被考虑：

| 特性 | 理由 |
|---|---|
| **分布式任务调度** | parallel-in-scope 是 JVM 内工具，不是 Temporal / Airflow |
| **持久化 / 断点续传** | 批量执行是瞬时的，没有状态持久化的需求 |
| **跨进程 Deadline 传播** | 需要 RPC 框架级集成（gRPC deadline），超出作用域 |
| **Work-Stealing 调度** | 用 `ForkJoinPool` 作为底层 executor 即可，不需要重新实现 |
| **Kotlin Coroutine 集成** | Kotlin 有自己的结构化并发（`coroutineScope`），不需要 Java 方案 |
