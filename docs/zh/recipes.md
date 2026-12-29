# 应用集成配方

以下示例跟随开发分支。0.6.0 用户请看[对应版本的集成示例](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/user-guide.md#integration-recipes)。
先[注册执行器](user-guide.md#build-the-execution-topology)。日志上下文的完整实现见 [MDC](user-guide.md#mdc)。

## 共享查询，隔离取消 <a id="shared-futures"></a>

[收养 future](user-guide.md#adopted-futures) 会把取消权交给任务组。下例沿用该节的运行时和用户资料键。

**共享 future**　多个请求共用一次缓存查询时，若直接收养共享的 future，任一请求超时都可能取消整次查询。
可以用 Guava 为每个组单独包装这个 future。

```java
ListenableFuture<Profile> shared = profileCache.getOrLoad(userId);
TaskGroupResult<Void> request = global.group("profile", Duration.ofSeconds(2))
        .adopt(profileKey, Futures.nonCancellationPropagating(shared))
        .runAll();
```

查询期间如果组超时，组只会取消自己的那份 future，其他调用方仍可收到结果。
取消 `shared` 则会取消各组尚未完成的那份 future。组只跟踪包装后的 future，
所以即使 `request.executionExitConfirmed()` 为 true，缓存查询也可能仍在进行。

**定时任务**　周期调度留给应用，每次触发单独构组。`ListenableScheduledFuture` 重载总是抛
`UnsupportedOperationException`。一次性定时结果可用 `ListenableFuture` 类型的引用传入。
通用重载检测到周期性的 `RunnableScheduledFuture` 时，在修改草稿或取消来源前就会拒绝。
用包装或类型转换隐藏周期性同样不受支持。

**资源**　返回值由来源或接收方关闭，即使其他成员失败或取消后才返回也一样。
对于收养成员，`executionExitConfirmed()` 只确认来源已结束，外部清理仍可能继续。
返回时尚未结束的来源列在 `unexitedExecutions()` 中。

在 `ClosingFuture` 管道登记中间资源，再收养 `finishToFuture()`，即可在成功、失败或取消时启动清理。

```java
ListenableFuture<Profile> profile = ClosingFuture.from(client.get("/profile"))
        .transform((closer, response) -> {
            closer.eventuallyClose(response, closingExecutor);
            return response.readProfile();
        }, executor)
        .finishToFuture();
```

仅调用 `ClosingFuture.from(future)` 不会关闭返回值。每份资源只指定一个关闭方。

**执行器依赖**　只有确定哪个执行器完成该 future 时才用 `adopt(key, producerPar, future)`。
嵌套组在准入时把对所声明生产者的依赖记入[执行器依赖报告](reference/diagnostics.md#nested-observation)。
如果调用方和生产者使用同一个执行器对象，即便注册的 ID 不同、future 已经完成，图中也会出现自环。
包装器和底层执行器各占一个节点。不声明生产者就不记录这条依赖。

## 让直接回调携带上下文 <a id="callbacks"></a>

Guava 的 `MoreExecutors.directExecutor()` 可能在完成线程执行监听器，无法保留注册时的上下文。
按需要选择 TTL 捕获时机。

| `ContextExecutors` 工厂 | 捕获时机 | 复用范围 |
|---|---|---|
| `directContextExecutor()` | 每次 `execute` 时捕获，配置的复制器每条命令执行一次 | 可跨请求 |
| `registrationContextExecutor()` | 创建时捕获一次 | 仅限同一注册上下文 |

```java
Executor direct = ContextExecutors.directContextExecutor();
direct.execute(callback);
future.addListener(listener, ContextExecutors.registrationContextExecutor());
```

二者都内联执行并恢复执行线程原有的绑定。浅拷贝仍可能共享可变内容，需要隔离时使用不可变值、写时复制或深拷贝。
加载 TTL Java agent 后，`TtlExecutors.getTtlExecutor(MoreExecutors.directExecutor())` 可能原样返回直接执行器，
复制器不会运行，`remove()` 等修改会留在调用线程上。

## 与 OpenTelemetry 协作 <a id="tracing"></a>

在调用线程捕获含 baggage 和自定义键的完整上下文，在任务内设为当前上下文。

```java
Context parent = Context.current();
TaskBatchResult<String> batch = databasePar.batch("load", Duration.ofSeconds(3))
        .map(ids, id -> {
            Span span = tracer.spanBuilder("load").setParent(parent).startSpan();
            try (Scope ignored = parent.with(span).makeCurrent()) {
                return load(id);
            } finally {
                span.end();
            }
        })
        .runAll();
```

OTel API 由应用提供。只设置父 span 会遗漏 baggage 和自定义键。关闭 `Scope` 恢复原上下文，
`span.end()` 只结束 span。仅为实际进入的任务创建 span，在任务退出时结束，取消或同步返回都可能更早发生。
嵌套调用要在当前作用域内重新捕获 `Context.current()`。库不创建 span，OTel agent 也未必覆盖补窗、汇总或自定义执行器。

## 客户端超时 <a id="timeouts"></a>

中断未必能唤醒阻塞中的 socket 读取。下例分别设置固定的连接和读取超时。
要把排队消耗的时间算进去，请在调用前[读取剩余预算](reference/cooperative-cancellation.md#client-budget)。

```java
String fetch(String url) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    connection.setConnectTimeout(1_000);      // 客户端 connect 预算
    connection.setReadTimeout(2_000);         // 客户端 read 预算
    try (InputStream in = connection.getInputStream()) {
        return new String(ByteStreams.toByteArray(in), StandardCharsets.UTF_8);
    } finally {
        connection.disconnect();
    }
}

TaskBatchResult<String> executions = httpPar.batch("fetch", Duration.ofSeconds(5))
        .map(urls, url -> {
            try {
                return fetch(url);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        })
        .runAll();
```

读取超时只限制单次等待。即便触发快速失败、`cancelOn` 或竞速结束，读完整个响应或关闭资源仍可能超出清理预算。
若需尽早终止，见[登记可中止的资源](reference/cooperative-cancellation.md#on-cancellation)。

运行[回环 HTTP 测试](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.md#http-abort)，比较读取超时和接收响应期间取消的结果。

## 在编译期发现被丢弃的结果 <a id="discarded-results"></a>

直接调用 `par.batch(options).map(ids, this::load).runAll();` 可能漏掉返回结果里的失败。
如果应用已经启用 Error Prone，在现有的 `-Xplugin:ErrorProne` 参数内追加以下选项。

```text
-Xep:CheckReturnValue:ERROR -XepOpt:CheckReturnValue:Packages=io.github.monadrome.parallelinscope
```

这项检查对整个包生效，覆盖 `map`、`raceK` 和 `runAll`。只调用到 `map`，批次不会执行。
如果批次只执行副作用且需要传播失败，
可写成 `par.batch(options).map(ids, this::load).runAll().orThrow();`。如果需要部分结果，请检查返回的快照。
检查能发现直接丢弃结果的调用。赋值给变量之后，仍需自行处理结果。

## 诊断单个批次 <a id="batch-summary"></a>

假设 `batch` 的类型是 `TaskBatchResult<?>`。即使缺少退出观测，任务也可能已有结果。
按取消原因统计时，应遍历冻结的结果。

```java
java.util.Map<CancellationReason.Kind, Integer> reasons =
        new java.util.EnumMap<>(CancellationReason.Kind.class);
for (ImmediateResult<?> result : batch.results()) {
    CancellationReason reason = result.cancellationReason();
    if (reason != null) reasons.merge(reason.kind(), 1, Integer::sum);
}
int unconfirmed = batch.unexitedExecutions().values().stream()
        .mapToInt(Integer::intValue).sum();
System.out.printf("%s tasks=%s cancellations=%s unconfirmed=%d%n",
        batch.termination().kind(), batch.terminationKindCounts(), reasons, unconfirmed);
```

取消原因只是任务计数的细分。多个执行可能同名，所以要把各项的值相加。
总数表示返回时仍未确认退出的执行数。竞速时把循环改为遍历 `race.results()`。
即使竞速成功，落选任务也可能因 `QUORUM_REACHED` 被取消。

## 运行时指标 <a id="metrics"></a>

[启用统计](#metrics-setup) · [解读计数](#metrics-counts) · [分析耗时](#metrics-timing) · [排查卡顿](#metrics-stalls) · [查看单项任务](#metrics-tasks)

### 用 `recordStats` 启用统计并接入 Micrometer <a id="metrics-setup"></a>

在应用启动时启用统计。即使没有 Micrometer，也可以直接读取
`runtime.stats().completedScopes()` 和 `runtime.stats().failedScopes()`。
默认关闭统计，此时调用 `stats()` 会抛出 `IllegalStateException`。

使用 Micrometer 时，先安装[本地适配器](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/micrometer/README.md)，添加
`io.github.monadrome:parallel-in-scope-micrometer` 依赖并导入
`io.github.monadrome.parallelinscope.micrometer.ParRuntimeMetrics`。
使用应用自己的 `MeterRegistry`，在服务期间保持运行时和注册表存活。

```java
ParRuntime runtime = ParRuntime.builder()
        .register(HTTP, httpPool)
        .recordStats("accounts")
        .recordTimings()
        .build();
new ParRuntimeMetrics(runtime).bindTo(registry);
```

### 用 `runtime.stats()` 读懂作用域和任务计数 <a id="metrics-counts"></a>

业务代码照常使用 `par.batch("accounts", timeout)` 并读取结果。
每个返回结果的公开作用域调用自动计数一次，取值抛异常也不会漏记。
外层批次和每个内层任务组分别计数。竞速成功时也可能有候选失败。
参见[报价示例](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.md)和
[带 Prometheus 抓取结果的 HTTP 示例](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/e2e/README.md)。

只需汇总时用 `recordStats()`。按操作区分时，传入少量固定的批次名和任务组名，
其余名称统一归入 `operation="other"`。不要配置请求 ID。
一个注册表绑定多个运行时时，使用 `new ParRuntimeMetrics(runtime, "background")`
指定不同名称。省略名称时使用 `runtime="default"`。

默认绑定器分别汇总失败和取消，原因标签均为 `reason="all"`。
需要区分具体原因时用 `new ParRuntimeMetrics(runtime).withReasons().bindTo(registry)`。
耗时指标提供样本数和总耗时，可据此计算平均值。按时间步长上报的注册表给出区间增量，
需要累计值时直接读取 `runtime.stats()`。

从 `runtime.stats()` 读取所有操作的累计值。作用域有 `successfulScopes()`、`failedScopes()`、
`cancelledScopes()` 和 `completedScopes()`，任务有 `successfulTasks()`、`failedTasks()`、
`cancelledTasks()` 和 `totalTasks()`。已声明的合并任务即使跳过也计入总数。
`unconfirmedScopes()` 统计返回时仍有执行未确认退出的作用域数，`unconfirmedExits()` 统计这些直接执行的总数。

定期查询某个操作时，可以复用该操作的计数对象，按需读取最新值。
每次查询运行时总数都会遍历所有已配置的操作和作用域类型。

```java
ParRuntimeStats.Counts batches = runtime.stats().scope("accounts", ParRuntimeStats.Kind.BATCH);
long failedElements = batches.tasks().failed();
long smallBatches = batches.size(ParRuntimeStats.SizeBucket.TWO_TO_FOUR);
ParRuntimeStats.Timings timings = batches.timings();
long skipped = timings.tasks().neverStarted();
long missing = timings.tasks().missingObservations();
ParRuntimeStats.Timer duration = timings.scopeDuration();
long n = duration.count();
double meanMillis = n == 0 ? Double.NaN : duration.totalNanos() / n / 1_000_000;
```

### 解读 `recordTimings()` 的耗时样本 <a id="metrics-timing"></a>

按逻辑任务数统计作用域规模。只需计数和规模分布时可省略 `recordTimings()`。
单独调用 `recordTimings()` 会同时开启计数，操作名归入 `other`。并发更新期间读数为近似值。

上例用 `Kind.BATCH` 查询普通批次。`timings.tasks()` 统计批次元素、竞速候选或任务组成员。
要看合并任务，请在 `scope(name, kind)` 中选择 `ParRuntimeStats.Kind.COMBINED_BATCH`
或 `ParRuntimeStats.Kind.GROUP`，再读取相应的 `timings.combine()`。

| 计时器 | 统计范围 |
|---|---|
| `scopeDuration()` | 从进入作用域到冻结结果，包括清理阶段。 |
| `cleanupDuration()` | 有界等待执行退出和观测发布的耗时。 |
| `TaskTimings.preSubmissionDuration()` | 从准备任务到调用执行器。批次元素等待窗口空位的时间包含在 `timings.tasks().preSubmissionDuration()` 中，合并任务等候输入的时间包含在 `timings.combine().preSubmissionDuration()` 中。 |
| `TaskTimings.dispatchDuration()` | 从调用执行器到执行开始，包括内联调度和上下文安装。判断是否排队还需查看线程池指标。 |

同一个 `TaskTimings` 对象中的后两个计时器统计同一批有最终观测的执行器任务。接管的外部 future 不经过执行器，
仅计入 `waitDuration()` 和 `executionDuration()`。

只有已启动且返回时有观测的任务才贡献等待和执行耗时。开始和结束时间戳都为零时表示没有执行区间。
两个时间戳相同且非零时，计入一次零耗时样本。`untimed()` 是已确认未启动和缺少最终观测两类任务的总数。
仅凭观测缺失无法判断执行是否退出。跳过的合并任务归入 `timings.combine()`。

### 用 `recordScopeLifecycleMetrics()` 排查迟迟不返回的调用 <a id="metrics-stalls"></a>

在上面的构建器中加上 `recordScopeLifecycleMetrics()`。
它会同时开启结果计数和计时。生命周期指标按作用域类型汇总所有操作名，运行时关闭后仍能读取。
未开启时读取会抛出 `IllegalStateException`。

```java
ScopeLifecycleMetrics.Counts calls = runtime.scopeLifecycleMetrics().scope(ParRuntimeStats.Kind.BATCH);
long refused = calls.undelivered(ScopeLifecycleMetrics.Stage.ADMISSION);
long recoveredWithErrors = calls.cleanupFailures();
long outstanding = calls.started() - calls.delivered();
for (ScopeLifecycleMetrics.Stage stage : ScopeLifecycleMetrics.Stage.values()) {
    outstanding -= calls.undelivered(stage);
}
```

若开始次数持续增长，两个出口的计数却都停滞，调用可能卡住了。
`outstanding` 只是估算，并发读取时可能短暂为负。返回失败或取消结果也算已交付。
若调用直接抛错，`undeliveredDuration(stage)` 统计包含异常回收的调用总耗时。
单纯清理超时不算回收失败。用 `cleanupWaits(path, outcome)` 区分检查时尚未确认执行退出、
观测发布或两者。若执行随后退出，冻结结果里仍可能看到它已退出。

需要导出时，使用同一适配器包里的 `new ScopeLifecycleMetricsBinder(runtime).bindTo(registry)`。
两个绑定器可以单独使用，也可以用同一运行时和名称分别绑定一次。

### 用 `TaskExitObservation` 查看单项任务 <a id="metrics-tasks"></a>

需要单个任务的明细时，在调用线程读取[冻结的观测数据](reference/diagnostics.md#completion-snapshots)。任务名应限定在有限集合内。

```java
TaskBatchResult<Account> batch = httpPar.batch("accounts", Duration.ofSeconds(3))
        .map(accountIds, this::fetchAccount)
        .runAll();
for (TaskExitObservation<Account> completion : batch.completions()) {
    if (completion == null) continue;         // 返回前未确认发布
    metrics.record(
            completion.taskName(),
            completion.termination(),
            completion.waitTime(),
            completion.executionTime());
}
```

组用 `members()` 按名称读取成员观测，用 `terminal()` 读汇总观测。`waitTime()` 从准备任务开始计时，
含等候窗口空位或汇总输入的时间。队列深度应读执行器指标。

## 从 `ListenableFuture` 到 `CompletableFuture` <a id="futures"></a>

`ImmediateResult.asFuture()` 返回已完成的 `ListenableFuture`。`cancel` 和 `isCancelled` 恒为 false。
两个 `get` 都立即读取并保留中断标志，限时版本校验 `TimeUnit` 且不会超时。静态签名仍声明受检异常。

失败和取消都会让 `get()` 抛出以所存异常为原因的 `ExecutionException`，也都会进入 Guava 的
`onFailure` 回调。仅凭这个适配器无法区分两者，也无法还原归因。外部 future 的取消标志
也无法说明是哪个作用域或截止时间触发了取消。

**保留任务结局**　把整个快照作为 future 的值传递。即使任务被取消，这个 future 也会成功，
接收方仍可用 `fold` 分别处理三种结局。

```java
ImmediateResult<Account> result = batch.results().get(0);
ListenableFuture<ImmediateResult<Account>> snapshot = Futures.immediateFuture(result);
ListenableFuture<String> label = Futures.transform(snapshot, r -> r.fold(
        value -> value == null ? "No account" : value.displayName(),
        failure -> failure.kind().name(),
        reason -> reason.kind().name()), executor);
```

使用 `CompletableFuture` 时，可以用 `CompletableFuture.completedFuture(result)` 保留快照。
注意下面的桥接示例。即使任务因业务代码抛出 `CancellationException` 而失败，
`completeExceptionally` 也会使目标 future 的 `isCancelled()` 返回 true。
这个标志仅表示目标 future 的状态。判断任务结局要看快照。

**只传递值或异常**　用监听器把 `asFuture()` 桥接到 `CompletableFuture`。
组的 `valuesResult()` 会保留已记录的成员或汇总失败。监听器由调用方指定的执行器执行，
处于原作用域及资源生命周期之外。

```java
ListenableFuture<Account> account = result.asFuture();
CompletableFuture<Account> future = new CompletableFuture<>();
account.addListener(() -> {
    try {
        future.complete(Futures.getDone(account));
    } catch (ExecutionException failure) {
        future.completeExceptionally(failure.getCause());
    }
}, executor);
```

因为 `runAll()` 和 `raceK(k)` 都是同步的，结果以已经冻结的 `ImmediateResult` 返回，没有运行中的库 future 可组合。
其他库产出的 future 以[收养成员](user-guide.md#adopted-futures)加入组。

## 与 Resilience4j、Sentinel、Spring 协作 <a id="frameworks"></a>

独立的[集成样例](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.md)
演示了这些库与批次、任务组的配合。以下三条规则适用于任何容错或流控库：

- 在任务代码内围绕一次下游调用获取许可。在调用方围绕 `runAll()` 或 `raceK(k)` 获取的熔断许可或 Sentinel 入口会把整个扇出算成一次调用。
- 不要把取消计为下游故障。fail-fast、截止时间和 `cancelOn` 会中断任务代码；记录这些失败的熔断器或降级规则会因为兄弟任务被取消而打开。
- 时间和并发限制交给批次或任务组。时间限制器或线程池隔离会把调用移到作用域取消信号到不了的线程上。

Resilience4j 1.7 的重试在退避被中断时会以未声明的 `InterruptedException` 抛出并清除中断标志；样例会恢复中断标志并报告取消。
在 Spring 中注册物理 `ThreadPoolExecutor` Bean，并在 lifecycle 的 stop 阶段关闭运行时、等待静默，再销毁线程池 Bean。
