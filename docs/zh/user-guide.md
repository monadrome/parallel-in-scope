# 使用指南

本指南跟随开发分支。使用 `0.6.0` 请看[稳定版指南](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/user-guide.md)。

| 需求 | 从这里开始 |
|---|---|
| 跑通第一次调用 | [快速上手](#quickstart) |
| 对多个输入执行同一操作 | [`map`](#batch) → [限制提交](#submission-window) → [处理部分失败](#join-policy) |
| 在同一截止时间内将整批结果汇总为一个值 | [`mapAndCombine`](#batch-combine) |
| 从多个副本中取得最先成功的 *k* 个响应 | [`raceK`](#race-k) |
| 执行返回类型不同的操作 | [`ParRuntime.group`](#task-group)或[收养已有的 future](#adopted-futures) |
| 处理超时 | [读取结果](#task-future-attribution) → [确认退出](#cleanup) → [编写测试](testing/testing-your-code.md) |
| 管理服务的线程池 | [用 `ParRuntime` 注册线程池](#build-the-execution-topology) → [安全停机](#shutdown) |
| 与其他库配合使用 | [作用域输入](#scope-inputs) · [MDC](#mdc) · [集成配方](recipes.md) |

## 5 分钟快速上手 <a id="quickstart"></a>

在 Java 8 及以上的 Maven 项目中，将稳定版依赖放入 `<dependencies>`。

```xml
<dependency>
  <groupId>io.github.monadrome</groupId>
  <artifactId>parallel-in-scope</artifactId>
  <version>0.6.0</version>
</dependency>
```

在 `main` 中运行以下代码。[含 import 的完整程序](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/README.zh-CN.md#快速示例)
还会在输出前加上成功标记。

```java
ExecutorService pool = Executors.newFixedThreadPool(4);
ParRuntime runtime = ParRuntime.builder()
    .register(ParId.of("io"), pool)
    .defaultPar(ParId.of("io"))
    .build();
try {
    TaskBatchResult<Integer> result = runtime.defaultPar().map(
        Arrays.asList(1, 2, 3, 4), n -> n * n,
        BatchOptions.timeout("squares", Duration.ofSeconds(5)).parallelism(2));
    System.out.println(result.valuesOrThrow());
} finally {
    runtime.close();
    pool.shutdownNow();
}
```

预期输出为 `[1, 4, 9, 16]`。最多同时有两个在途任务。`map` 等待结果确定，
`valuesOrThrow()` 按输入顺序读出值。首个失败会取消其余未完成任务。
在映射函数里处理受检异常，例如将 `IOException` 包装为 `UncheckedIOException`。

顶层批次必须指定超时。嵌套调用可以用 `BatchOptions.inheritTimeout("squares")` 继承外层截止时间。
在应用中复用运行时，停机时再关闭。

要同时加载用户和账户等不同数据，见[一次性任务组](#task-group)。
[交互演示](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)（英文）可观察失败、超时和滑动窗口如何相互影响。

以下示例面向开发版。重载、默认值和异常以所用版本的 Javadoc 为准。下文的 API 链接指向开发版源码。

## 先声明再运行批次

从 0.7.0-SNAPSHOT 起，`par.batch("prices", timeout).parallelism(8).map(ids, this::price).runAll()`
在终结调用时才复制输入、解析继承的上下文、启动计时并提交任务。整个声明链在同一线程上使用一次。
`batchInheriting("prices")` 继承执行时所在任务的截止时间。
在 `map` 后选择 `runAll()`、`raceK(k)` 或 `combine(combinePar, combiner).runAll()`。汇合共享批次截止时间和取消信号。竞速不能使用 `AWAIT_ALL`。

## 用 `ParRuntime` 绑定执行器 <a id="build-the-execution-topology"></a>

启动时创建一个 [ParRuntime](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/ParRuntime.java)，按下游服务注入 `Par`。同一线程池即使注册两个名字，仍然共用工作线程。先[选择线程池和拒绝策略](reference/diagnostics.md#executor-registration)，再设置单次请求的并发上限。

```java
ParRuntime global = ParRuntime.builder()
        .register(ParId.of("database"), databaseExecutor)
        .register(ParId.of("http"), httpExecutor)
        .defaultPar(ParId.of("http"))
        .build();

Par httpPar = global.par(ParId.of("http"));
Par databasePar = global.par(ParId.of("database"));
```

## 用 `map` 执行批次 <a id="batch"></a>

如果缺一个结果就无法继续，用 `valuesOrThrow()`。报价页可以展示部分结果，因此要保留每一项的状态。

### `parallelism` 与滑动窗口 <a id="submission-window"></a><a id="submission-window#_1"></a>

100 个输入设置 `parallelism(8)`，最多有八项已提交但尚未完成，排队也占名额。完成一项才补一项。十个并发批次可能同时提交 80 项，保护下游还需共享限额。参见 [BatchOptions](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/BatchOptions.java)。

### 用 `AWAIT_ALL` 等待每个元素 <a id="join-policy"></a>

```java
TaskBatchResult<Quote> quotes = quotePar.map(
        skus, this::quote,
        BatchOptions.timeout("quotes", Duration.ofSeconds(5))
                .parallelism(8)
                .joinPolicy(JoinPolicy.AWAIT_ALL));
Map<TaskTermination.Kind, Integer> counts = quotes.terminationKindCounts();
```

按输入顺序读取 `quotes.results()`。默认情况下，失败会取消其余未完成项。映射函数失败后，`AWAIT_ALL` 会继续提交。若线程池拒绝提交，批次会停止提交。部分任务可能已被取消，重试前请逐项检查结果。截止时间和外部取消仍然有效。如果捕获所有异常并返回兜底值，失败就会被记成成功。

### 取前 k 个成功 <a id="race-k"></a>

任意两个副本成功即可时，用竞速。第二个成功结果会触发取消其余未完成的任务。只要还可能凑齐两个成功结果，单个副本失败也能继续。

```java
BatchRaceResult<Reply> race = replicaPar.raceK(
        2, replicas, this::readReplica,
        BatchOptions.timeout("read", Duration.ofMillis(200)));
List<Reply> replies = race.winnerValuesOrThrow();   // 恰好两个，按被接受的顺序
```

成功时 `winnerValuesOrThrow()` 按接纳顺序恰好返回两个值。`results()` 按输入排序，可能包含取消生效前额外完成的成功项。成功返回 null 也算一次。参见 [BatchRaceResult](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/BatchRaceResult.java)。

### 用 `mapAndCombine` 汇总批次 <a id="batch-combine"></a>

非空批次需要在同一截止时间内完成汇总时，用 [Par.mapAndCombine](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/Par.java)。只有每一项都成功才会执行汇总。

```java
BatchCombinedResult<Price, Report> run = ioPar.mapAndCombine(
        ids, this::loadPrice,
        BatchOptions.timeout("prices", Duration.ofSeconds(3)).parallelism(8),
        cpuPar, this::buildReport);
TaskBatchResult<Price> elements = run.batchResult();
Report report = run.terminalValueOrThrow();
```

如果取消钩子关闭了响应，映射函数仍返回了部分数据，该项会被判为取消，两种等待策略都会跳过汇总。
如果请求取消时生成报表的任务已记录失败，`run.termination()` 报告这次失败，
`elements.valuesOrThrow()` 仍可读取全部价格。

即使价格全部取到，也要检查汇总结果。生成报表仍可能超时，或因 `SUBMISSION_REJECTED` 失败。
[线程池诊断](reference/diagnostics.md#executor-registration)说明了取消如何在提交期间先确定结果。
请从工作池外发起调用，并在同一运行时为汇总配置独立的缓冲线程池。最后一个工作线程提交汇总时，自己还不能接活。单线程 `SynchronousQueue` 池此时可能拒绝汇总，补交下一项时也有同样风险。

## 用 `TaskKey` 声明异构任务组 <a id="task-group"></a>

不同操作返回不同类型时，用任务组。在同一线程声明并执行一次，`runAll()` 才开始计时并提交任务。汇总同样需要[预留线程池容量](#batch-combine)。

```java
TaskKey<User> userKey = TaskKey.named("user");
TaskKey<Account> accountKey = TaskKey.named("account");
TaskKey<Profile> profileKey = TaskKey.named("profile");

TaskGroupResult<Profile> result = global
        .group("profile", Duration.ofSeconds(3))
        .closeGrace(Duration.ofSeconds(1))
        .par(userKey, databasePar, () -> loadUser(userId))
        .par(accountKey, httpPar, () -> loadAccount(userId))
        .combineValues(profileKey, httpPar, values -> buildProfile(
                values.valueOf(userKey), values.valueOf(accountKey)))
        .runAll();
ImmediateResult<User> user = result.resultOf(userKey);
Profile profile = result.terminalValueOrThrow();
```

### 三个及以上成员

在 `combineValues` 前追加 `.par(...)`。声明和读取必须用**同一个键对象**，新建的同名键无法读取结果。汇总失败时，仍能用 [TaskGroupResult.resultOf](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/TaskGroupResult.java) 查看各成员的结果。

成员互相独立时，在首个成员前设置 `.joinPolicy(JoinPolicy.AWAIT_ALL)`。成员超时仍会停止整组。两种策略下只要有成员失败，就不会执行汇总。

### 收养已在途的 future <a id="adopted-futures"></a>

```java
TaskKey<Profile> profileKey = TaskKey.named("profile");
TaskKey<Orders> ordersKey = TaskKey.named("orders");
TaskKey<Page> pageKey = TaskKey.named("page");

TaskGroupResult<Page> result = global
        .group("page", Duration.ofSeconds(2))
        .adopt(profileKey, client.getProfile())
        .adopt(ordersKey, client.getOrders())
        .combineValues(pageKey, cpuPar, values -> render(
                values.valueOf(profileKey), values.valueOf(ordersKey)))
        .runAll();
```

有效的 `runAll()` 消耗草稿后，即使准入失败，组也会负责取消。使用过期阶段或跨线程调用会被拒绝，不改变已有的取消权归属。共享查询应为每个请求单独包装 `Futures.nonCancellationPropagating(shared)` 再收养，否则一次超时可能取消其他读者的查询。[单独确认生产者何时退出](recipes.md#shared-futures)。

<a id="read-task-attribution-from-a-future"></a>

## 即时结果 `ImmediateResult` <a id="task-future-attribution"></a>

### 区分 null 和失败 <a id="nullability"></a>

[Par.map](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/Par.java) 校验通过后，输入集合为 null 或空集合都无需执行。元素不能为 null，但映射函数**可以成功返回 null**。核心包用 JSpecify `@NullMarked` 默认声明非空，`@Nullable` 标记例外。注解供静态工具使用，不增加运行时检查。

如果并发集合在批次接收输入时发生变化，实际复制到的元素数量决定可并行执行的任务数上限。复制耗时计入超时预算。若快照为空，`map` 成功返回空结果，不会监听 `cancelOn`，而 `mapAndCombine` 和 `raceK` 会拒绝该输入。`raceK` 还要求快照中至少有 `k` 个候选项。

用 [ImmediateResult.fold](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/ImmediateResult.java) 分别处理成功、失败和取消。仅看异常类型可能误判，例如任务主动抛出的 `CancellationException` 可能是业务失败。

```java
Quote quote = quotes.results().get(i).fold(
        value -> value,
        failure -> {
            LOGGER.warn("quote failed for {}", sku, failure.cause());
            return Quote.UNKNOWN;
        },
        reason -> Quote.UNKNOWN);
```

升级到 0.7 时，把 `ImmediateResult.failure()` 改为 `throwable()` 并重新编译。失败和取消都有异常，用 `termination()` 区分。

对库执行的任务，即使异常的 `toString()` 抛出异常，结果也会保留原始异常对象。
接管外部 future 时，库只能保留源对象提供的异常。如果包装器在读取结果时出错，
库可能只能获得这个读取错误。确认任务失败后，可以用 `throwable().getClass()` 查看异常类型。

批次的 `reportString()` 将首个失败消息中的每个换行符替换为空格。
如果读取消息抛出异常，报告会显示异常类名。

### 作用域终止 `ScopeTermination` <a id="scope-termination"></a>

普通批次和任务组中，失败优先于取消。首个失败按输入或声明顺序确定，汇总排最后。`failedTaskResult()` 为空只表示没有记录失败，超时仍可能留下取消项。报告成功前要检查 `termination()`。[竞速](#race-k)按成功数判定。

## 中断与清理 <a id="cleanup"></a>

`map` 和 `runAll` 等待期间即使调用线程被中断也会继续等待，返回时恢复中断标志。直接执行器或 `CallerRunsPolicy` 内联执行任务时会恢复进入任务前的标志，可能丢失执行期间收到的中断。要停止作用域，请用[取消信号](#request-cancellation)。阻塞提交、内联执行或缓慢清理都可能超过截止时间。

**超时后可以释放连接吗？** 要等所有使用者都退出。`executionExitConfirmed()` 只记录返回时已知的直接执行退出情况，包括 `finally`。嵌套任务可能比父任务活得更久，嵌套调用和收养的生产者要单独确认。任务私有资源在任务内关闭。

```java
TaskGroupResult<Void> result = global.group("read", Duration.ofSeconds(2))
        .closeGrace(Duration.ofSeconds(1))
        .par(TaskKey.<String>named("read"), databasePar, () -> {
            try (Reader reader = openReader()) {
                return readAll(reader);
            }
        })
        .runAll();
```

默认用剩余预算等待退出，超时时通常已耗尽。用 `closeGrace` 额外留出时间。若 `unexitedExecutions()` 仍列出任务，安排后续清理，重试前核对副作用。[让阻塞调用响应取消](reference/cooperative-cancellation.md)。

### 应用停机 <a id="shutdown"></a>

关闭运行时以停止准入。只有线程池所有者负责关池。`inFlight()` 归零时任务可能还在清理，因此要等待静默。传播 `InterruptedException` 或恢复中断标志。超时或中断后仍需负责清理。

```java
global.close();
if (global.awaitQuiescence(Duration.ofSeconds(30))) {
    httpExecutor.shutdown();
    databaseExecutor.shutdown();
} else {
    LOGGER.warn("Still draining {}", global.snapshot());
}
```

## 取消与嵌套批次 <a id="nested"></a>

嵌套调用继承取消信号并受最早截止时间约束。子任务可以缩短预算。不要让阻塞等待的父任务占满子任务所需的线程池。

### 用 `cancelOn` 在请求完成时取消执行 <a id="request-cancellation"></a>

```java
SettableFuture<Void> disconnect = SettableFuture.create();
onClientDisconnect(() -> disconnect.set(null));
TaskBatchResult<Price> prices = par.map(
        skus,
        this::fetchPrice,
        BatchOptions.timeout("prices", Duration.ofSeconds(3)).cancelOn(disconnect));
```

信号以**任何方式完成**都会请求取消整个作用域，包括汇总。如果只希望断连触发取消，给每个请求单独建一个信号。任务组要在首个成员前设置 `cancelOn`。

### 在任务中读取嵌套 `map` 的结果 <a id="nested-reads"></a>

```java
TaskBatchResult<Report> reports = cpuPar.map(customers, customer -> {
    List<Order> orders = dbPar.map(customer.orderIds(), this::loadOrder, BatchOptions.inheritTimeout("orders"))
            .valuesOrThrow();
    return Report.of(customer, orders);
}, BatchOptions.timeout("reports", Duration.ofSeconds(5)));
```

让内层异常自然传播。外层仍在运行时，内层取消在外层可能算作失败。若允许部分成功，请[逐项处理结果](#task-future-attribution)。

## 诊断问题 <a id="diagnose"></a>

请求卡住时，检查[执行器依赖与完成日志](reference/diagnostics.md)。

## 清理已取消的排队任务

已取消的任务仍可能占用队列。物理 `ThreadPoolExecutor` 的所有者可调用 `purge()`。包装器自行管理入队对象。清理队列无法停止正在运行的任务。

## 通用阻塞队列

`DrainingBlockingQueue` 和 `ResizableBlockingQueue` 由独立依赖 [blocking-queues](https://github.com/monadrome/blocking-queues) 提供。

## 给作用域绑定输入 <a id="scope-inputs"></a>

从 0.7.0-SNAPSHOT 起，用同一个键声明和读取输入。下例的所有窗口共享一个租户。
`raceK` 和 `mapAndCombine` 的汇合也能读取批次绑定。

```java
static final ScopeLocal<String> TENANT = ScopeLocal.create();
static final ScopeLocal<String> TRACE = ScopeLocal.create();

TaskBatchResult<String> load(Par par, List<String> ids, String tenant) {
    return par.map(ids, id -> TENANT.get() + "/" + id,
            BatchOptions.timeout("accounts", Duration.ofSeconds(3))
                    .where(TENANT, tenant).parallelism(8));
}
```

任务组在声明首个成员前绑定输入。下例让审计只拿链路号，汇合仍能读取组的租户。
复用上面的两个输入键，`PRICE`、`AUDIT` 和 `RECEIPT` 都是 `TaskKey<String>`。

```java
ScopeContext order = ScopeContext.empty().with(TENANT, "shop-A").with(TRACE, "r42");
TaskOptions audit = TaskOptions.inheritTimeout().context(order.select(TRACE));

TaskGroupResult<String> result = runtime.group("checkout", Duration.ofSeconds(3))
        .context(order)
        .par(PRICE, par, () -> TENANT.get() + "/price")
        .par(AUDIT, par, audit, () -> TRACE.get() + "/" + TENANT.orElse("-"))
        .combine(RECEIPT, par, values -> TENANT.get() + "/" + values.valueOf(AUDIT))
        .runAll();
// result.terminalValueOrThrow() returns "shop-A/r42/-"
```

`runAll()` 接纳任务组时确定组的默认输入。成员和汇合分别应用各自的 `TaskOptions`，
最后完成的成员不会改变汇合的绑定。收养已有 future 不改变其运行环境。

嵌套提交会在接纳时继承当前任务的输入，即使指定了独立超时。按声明顺序处理，
`where` 覆盖单个键，`context` 替换此前所有绑定，包括刚刚设置的值。
传入 `ScopeContext.empty()` 可以清空继承的业务输入。

`ScopeContext.current()` 返回当前任务的绑定，在任务外返回空环境。
`TENANT.bound()` 检查是否有绑定。未绑定时 `get()` 抛出 `NoSuchElementException`，
`orElse("guest")` 返回备用值且不建立绑定。键、值和备用值都不能为 null。
快照的 `with`、`without` 和 `select` 会派生新环境，原有绑定保持不变。

值按引用共享。任务即使被取消，也要等实际使用者退出后再释放资源。
绑定不影响截止时间、取消或 TTL，外部执行器不会自动捕获它们。避免缓存持有请求值的选项和快照。

即使全程在同一线程上，`CompletableFuture` 的回调也可能读到另一个任务的输入。
假设 A 注册 `thenApply`，B 完成 future。如果回调在 B 内直接执行，`TRACE.get()` 读到 B 的链路号。
如果注册时 future 已经完成，回调可能立即在 A 内执行，读到 A 的链路号。
要让两种情况都读到 A 的链路号，可以在 A 调用 `tag` 时只保存这一项。读取快照不会改变当前任务的绑定。

```java
CompletableFuture<String> tag(CompletableFuture<String> source) {
    ScopeContext registered = ScopeContext.current().select(TRACE);
    return source.thenApply(value -> registered.get(TRACE) + "/" + value);
}
```

## Java 应用集成 <a id="integration-recipes"></a>

### 与 MDC（SLF4J）协作 <a id="mdc"></a>

MDC 使用线程本地存储。用 TTL 携带诊断字段，任务执行时写入 MDC，最后恢复两套绑定以保护嵌套和内联调用。

```java
import com.alibaba.ttl.TransmittableThreadLocal;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.MDC;

public final class MdcBridge {
    private static final TransmittableThreadLocal<Map<String, String>> FIELDS =
            new TransmittableThreadLocal<>();

    private MdcBridge() {}

    public static <R> R withFields(Map<String, String> fields, Supplier<R> submission) {
        Map<String, String> previous = FIELDS.get();
        FIELDS.set(fields);
        try {
            return submission.get();
        } finally {
            if (previous == null) FIELDS.remove();
            else FIELDS.set(previous);
        }
    }

    public static <R> R inExecution(Supplier<R> taskCode) {
        Map<String, String> fields = FIELDS.get();
        Map<String, String> previousMdc = MDC.getCopyOfContextMap();
        try {
            if (fields != null) fields.forEach(MDC::put);
            return taskCode.get();
        } finally {
            if (previousMdc == null) MDC.clear();
            else MDC.setContextMap(previousMdc);
        }
    }
}
```

```java
TaskBatchResult<Account> batch = MdcBridge.withFields(
        Collections.singletonMap("traceId", traceId),
        () -> httpPar.map(accountIds, id -> MdcBridge.inExecution(() -> fetchAccount(id)),
                BatchOptions.timeout("accounts", Duration.ofSeconds(3))));
```

如果过滤器已设置相同 TTL，执行时只用 `inExecution` 即可。库管理的任务无需 TTL agent。
绕过库直接向池提交任务时，需自行包装。

### 让直接回调携带上下文

[选择捕获和恢复回调上下文的时机](recipes.md#callbacks)。

### 与 OpenTelemetry 协作

[把跟踪上下文传到工作线程](recipes.md#tracing)。

### 客户端超时

[设置固定的连接和读取超时](recipes.md#timeouts)，或[按剩余预算限制等待](reference/cooperative-cancellation.md#client-budget)。

### 运行时指标

[用 `recordStats()` 统计结果和作用域规模，用 `recordTimings()` 分段查看提交前后的等待时间和计时缺失原因，并绑定 Micrometer](recipes.md#metrics)。

### 从 `ListenableFuture` 到 `CompletableFuture` <a id="guava-completablefuture"></a>

[决定保留完整结果还是只传递值和异常](recipes.md#futures)。

### 与 Resilience4j、Sentinel、Spring 协作

[在工作线程控制单次调用，在停机时按顺序释放资源](recipes.md#frameworks)。

## 运行规则

上线前[测试实际线程池与客户端](testing/testing-your-code.md)，包括超时之后的行为。
