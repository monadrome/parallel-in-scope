# 使用指南

本指南跟随开发分支。使用 `0.6.0` 请看[稳定版指南](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/user-guide.md)。

同一操作处理一批输入用 [`map`](#batch)，多个结果可互换时用 [`raceK`](#race-k)，
不同的具名操作用[任务组](#task-group)。调用会阻塞，返回的结果已冻结，无需关闭。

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

## 用 `ParRuntime` 绑定执行器 <a id="build-the-execution-topology"></a>

应用启动时创建 `ParRuntime`，将它或绑定到执行器的 `Par` 传给需要的组件。库不保存全局实例。

```java
ParRuntime global = ParRuntime.builder()
        .register(ParId.of("database"), databaseExecutor)
        .register(ParId.of("http"), httpExecutor)
        .defaultPar(ParId.of("http"))
        .build();

Par httpPar = global.par(ParId.of("http"));
Par databasePar = global.par(ParId.of("database"));
```

`ParId` 不可变，拒绝 null 和空白名称，保留大小写和首尾空格。`Par.id()` 返回查询键。
多个键可共享同一个执行器，物理池按对象引用区分。`build()` 后绑定和策略固定，`par(id)` 拒绝未知键。

[注册物理线程池](reference/executor-registration.md)可让运行时检查拒绝策略。避免静默丢弃任务的拒绝策略。
应用负责清理队列和关闭线程池。

## 用 `map` 执行批次 <a id="batch"></a>

```java
TaskBatchResult<Account> batch = httpPar.map(
        accountIds, this::fetchAccount,
        BatchOptions.timeout("accounts", Duration.ofSeconds(3))
                .parallelism(8)
                .closeGrace(Duration.ofSeconds(1)));
List<Account> accounts = batch.valuesOrThrow();
```

- **输入**　映射函数和选项都不能为 null，截止时间来源必须有效，运行时必须开放。
  满足这些条件时，null 集合或空集合返回成功的空结果。含 null 元素会在执行前被拒绝。
  `map` 对输入做不可变浅拷贝，拷贝期间不要修改非并发集合。
- **映射**　JDK `Function` 可以返回 null。受检异常需在函数内处理，需要 `Callable` 的单个任务可用单成员组。
- **超时**　用 `BatchOptions.timeout(name, positiveDuration)`。嵌套调用也可用
  `BatchOptions.inheritTimeout(name)`。两者都受父级截止时间限制。
- **结果**　`valuesOrThrow()` 调用 `orThrow()` 检查各元素。全部成功时按输入顺序返回各项值。
  有失败则按输入顺序抛出[首个失败](#scope-termination)。没有失败但有元素被取消时，抛出
  `CancellationException`。
  部分结果读 `results()`，计数和首个失败分别读 `terminationKindCounts()` 和 `failedTaskResult()`。

### `parallelism` 与滑动窗口 <a id="submission-window"></a><a id="submission-window#_1"></a>

100 个输入设置 `parallelism(8)`，最多有 8 个已提交但未完成的任务，含正在运行和排队的任务。
每完成一项才有空位补交，处理变慢时提交自然放慢。窗口外的任务尚未占用队列，但已绑定取消关系。
父级取消、超时或快速失败都能阻止后续提交，无需从队列清除这些任务。

窗口限制单个批次的在途任务数。信号量适合在多个调用间共享连接、文件句柄等资源的额度。
如果在线程池内才获取许可，任务仍会排队，等待许可也会占用线程。

按下游容量选择窗口。默认 `Integer.MAX_VALUE` 以批次大小为上限，允许一次提交整批。
显式传入非正值会抛出 `IllegalArgumentException`。

执行器交接失败记为 `SUBMISSION_REJECTED`，`SubmissionException` 保留原始原因，包括 `Error`。
如果执行器先给任务添加完成监听器再拒绝任务，即使监听器抛出 `Error`，批次也会保留原始拒绝原因，
其余尚未提交的元素也会报告同一原因。参数错误、运行时已关闭等准入错误直接抛出。

在[注册的执行器](reference/executor-registration.md)上选择队列和拒绝策略。下面的池子能为所有调用方
合计缓冲 64 个任务，窗口则把本批次已提交但尚未完成的元素数限制在 4 个以内。

```java
ThreadPoolExecutor cpuPool = new ThreadPoolExecutor(
        4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64));

ParRuntime global = ParRuntime.builder()
        .register(ParId.of("cpu"), cpuPool)
        .build();

TaskBatchResult<Score> scores = global.par(ParId.of("cpu")).map(
        records, this::score,
        BatchOptions.timeout("score", Duration.ofSeconds(5)).parallelism(4));
```

如果要直接交接任务，可以用 `SynchronousQueue`。没有线程在等着接手时，线程池会尝试扩容或调用拒绝处理器。
这个选择对池子的每次提交都生效，包括窗口补位。执行完上一项的线程可能还没回到队列就提交了下一项，
所以单线程池即使设了 `parallelism(1)` 也可能拒绝补位。

让池外的调用方等待，给子任务留出执行线程。如果整批成功后只需做一次汇总，可以从池外调用
[`mapAndCombine`](#batch-combine)，把汇总任务交给另一个带缓冲队列的线程池。
最后一个元素所在的线程可能还没回到池里就提交了汇总任务。若两者共用一个单线程直接交接池，
即使所有元素都已成功，汇总任务仍可能得到 `SUBMISSION_REJECTED`。
即使配置了 `CallerRunsPolicy`，汇总任务的保护机制也会拒绝在提交线程上直接执行。
集成测试里可检查[依赖报告](reference/diagnostics.md)。

### 用 `AWAIT_ALL` 等待每个元素 <a id="join-policy"></a>

默认的 `JoinPolicy.FAIL_FAST` 在首个失败时取消其余未完成任务，包括窗口外尚未提交的元素。
每项需要独立结果时（如逐个 SKU 报价），使用 `AWAIT_ALL`。

```java
TaskBatchResult<Quote> quotes = quotePar.map(
        skus, this::quote,
        BatchOptions.timeout("quotes", Duration.ofSeconds(5))
                .parallelism(8)
                .joinPolicy(JoinPolicy.AWAIT_ALL));
Map<TaskTermination.Kind, Integer> counts = quotes.terminationKindCounts();
```

失败项仍为 `FAILED` 并保留 `FailureCause`，窗口继续推进。用宽泛的 `catch` 返回降级值会把失败记成成功，
也可能吞掉取消。超时、`cancelOn` 或外层取消仍会停止剩余任务。例如失败后又超时，剩余任务记为
`DEADLINE_EXCEEDED`，作用域和 `orThrow()` 仍报告输入顺序上的首个失败。嵌套作用域独立选择策略。

### 取前 k 个成功 <a id="race-k"></a>

只需要任意 `k` 个答复时可用 `Par.raceK`。第 `k` 个成功会触发其余任务的取消，
正在运行的任务会收到中断请求。

```java
BatchRaceResult<Reply> race = replicaPar.raceK(
        2, replicas, this::readReplica,
        BatchOptions.timeout("read", Duration.ofMillis(200)));
List<Reply> replies = race.winnerValuesOrThrow();   // 恰好两个，按被接受的顺序
```

- `1 <= k <= inputs.size()`。每个位置独立计数，重复值和成功返回的 null 都算。
  `parallelism` 可以小于 `k`。需要错开请求时由客户端控制。竞速自行决定何时结束，拒绝 `JoinPolicy.AWAIT_ALL`。
- 失败、拒绝和取消都算未命中。首次使 `k` 不可达的未命中以自身原因决定结果。
  超时、`cancelOn` 或外层取消先发生时，竞速以 `CANCELLED` 结束。
- 获胜后竞速为 `SUCCESS`，其余未完成的元素以 `QUORUM_REACHED` 取消。
  即使首批任务尚未提交完，竞速一旦有了结果，就会停止提交新任务。已经开始提交的任务仍可能到达执行器。
  按接受顺序读 `winnerIndices()`。`results()` 按输入排序，可能包含赶在取消前成功的其他元素。
  释放共享资源前检查 `executionExitConfirmed()`。

### 用 `mapAndCombine` 汇总批次 <a id="batch-combine"></a>

`mapAndCombine` 让非空批次及其汇总任务共享同一次准入、截止时间和取消策略。

```java
BatchCombinedResult<Price, Report> run = ioPar.mapAndCombine(
        ids, this::loadPrice,
        BatchOptions.timeout("prices", Duration.ofSeconds(3)).parallelism(8),
        cpuPar, this::buildReport);
TaskBatchResult<Price> elements = run.batchResult();
Report report = run.terminalValueOrThrow();
```

准备批次时，调用线程同时捕获汇总任务的 Alibaba TransmittableThreadLocal（TTL）上下文并绑定截止时间。
所有元素成功后，汇总任务才会向同一运行时中指定的 `Par` 提交一次。
`Combiner<List<@Nullable E>, C>` 按输入顺序接收各项值（可含 null），可以抛受检异常。

`terminalResult()` 记录未运行的汇总任务的取消原因（如 `DEADLINE_EXCEEDED`）或提交拒绝
（`SUBMISSION_REJECTED`）。使用 `AWAIT_ALL` 时，若有元素失败，等元素全部结束后才以
`ABORTED_BY_FAIL_FAST` 取消汇总。`terminalValueOrThrow()` 先检查元素，避免汇总取消掩盖原始失败。
汇总结果上的 `executionExitConfirmed()` 和 `unexitedExecutions()` 覆盖两个阶段。

假设各项价格查询都已成功，`cancelOn` 信号在汇总期间才首次触发。若该信号取消了汇总任务，
`elements.termination()` 报告 `CANCELLED`，原因为 `CANCELLED_BY_CALLER`，但 `elements.orThrow()`
正常返回，`elements.valuesOrThrow()` 仍可读取所有价格。要同时检查汇总结果，请调用
`run.orThrow()` 或 `run.terminalValueOrThrow()`。若请求更早取消，请用 `elements.results()` 查看各项任务的结果。

## 用 `TaskKey` 声明异构任务组 <a id="task-group"></a>

任务组须由同一线程声明并执行。调用 `runAll()` 时才开始计时、捕获 TTL、设置定时器并提交任务。
重复执行、复用旧阶段、使用其他运行时的 `Par` 或重名（包括汇总任务）都会被拒绝。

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

声明和查询要用**同一个 key 对象**。另建同名同类型的 key 仍是未知键，查询会抛
`IllegalArgumentException`，空组和成员值为 null 时也一样。key 可存为 `static final` 跨次复用，
每次的结果和执行 ID 独立。编译器检查 `T`（如 `TaskKey<List<Order>>`），运行时不再检查类型。
使用原始类型或未经检查的强制转换会绕过保护。

| 读取方式 | 返回内容 |
|---|---|
| `result.resultOf(key)` | 成员或汇总的 `ImmediateResult<T>`，含失败或取消 |
| `result.resultOf(name)`、`result.resultAt(index)` | 按名称或从零开始的声明位置读取成员 `ImmediateResult<?>` |
| `result.valuesOrThrow()` | 组成功时返回不可变的 `GroupValues`。`valueOf(key)` 返回类型化成员值，可为 null。`valueOf(name)` 和 `valueAt(index)` 返回 `Object` |
| `result.terminalResult()` | 汇总结果。仅在未声明汇总时为 null，成功返回 null 仍有结果容器 |

没有汇总时，`runAll()` 返回 `TaskGroupResult<Void>`。空组也有大小为零的成员快照。
`terminalValueOrThrow()` 要求声明汇总。汇总失败会使聚合读取抛异常，仍可单独读取成功成员。

**超时与失败**　`groupInheriting(name)` 要求执行时处于外层任务中。
`TaskOptions` 可缩短成员或汇总的截止时间。无论选择哪种策略，组或成员超时、`cancelOn` 和外层取消
都会停止所有未完成的成员。

默认策略 `FAIL_FAST` 下，成员失败或被直接取消都会取消其余未完成成员。各成员独立时（如停机时逐个关闭子系统），
在首个成员前设置 `.joinPolicy(JoinPolicy.AWAIT_ALL)`。`results()` 保留各自结果。
只要有成员未成功，最后一个成员结束时就以 `ABORTED_BY_FAIL_FAST` 取消汇总。

### 三个及以上成员

在 `combineValues` 前加 `.par(orderKey, httpPar, () -> loadOrder(userId))`，
汇总时用 `values.valueOf(orderKey)` 取值。增加成员或调整顺序不改变结果类型。
`GroupValues` 保留声明顺序和 key 身份。

`combine` 与 `combineValues` 等价，后者点明按键取值。二者接收非 null 的成员快照，快照中不含汇总任务。
汇总仅在所有成员成功后执行，有独立的作用域和 TTL 快照。可以使用直接执行器，
但 `ThreadPoolExecutor` 的拒绝处理器不能内联执行汇总任务。

### 收养已在途的 future <a id="adopted-futures"></a>

用 `adopt(key, future)` 接入一次性 Guava future，如 HTTP 调用、`ListeningExecutorService`
已提交的任务或 `FluentFuture` 链。它共享组策略和类型化读取。组不会为它提交任务或回放 TTL。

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

**所有权**　同一个 future 在组内只能收养一次。从 `runAll()` 起，组接管取消。
如果准入失败，组会请求取消所有被收养的 future，并重新抛出原来的准入异常。
清理期间的其他异常可通过该异常的 `getSuppressed()` 查看。调用来源的 `cancel` 时抛出的异常单独记入日志。
阶段过期或线程不符时，组不会触碰这些来源。组取消时对未完成的来源调用
`cancel(true)`。自行取消来源属于直接取消成员，默认触发快速失败。成功值原样传递，失败时 `FailureCause` 保留原异常。

如果组注册完成监听器时 future 抛出异常，该成员已发布的结果或取消状态保持不变。否则，该成员以
`SUBMISSION_REJECTED` 失败，组会对该来源调用 `cancel(true)`。通过成员异常的
`getCause()` 可查看原始异常。使用 `AWAIT_ALL` 时，其他成员仍会执行。
如果来源拒绝取消，也拒绝所有完成监听器，运行时可能一直无法确认所有工作都已结束。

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

**等待诊断**　只有确定哪个执行器完成该 future 时才用 `adopt(key, producerPar, future)`。
嵌套组会把这条等待记入[执行器依赖报告](reference/diagnostics.md#nested-observation)。
例如 `io` 上的任务等待同一池中排在它之后的任务，可能形成自环并超时。不声明生产者就不记录这条等待。

<a id="read-task-attribution-from-a-future"></a>

## 即时结果 `ImmediateResult` <a id="task-future-attribution"></a>

`ImmediateResult<T>` 保存值或异常，浅不可变，读取时不等待、不消耗中断标志。
`termination()` 给出每个任务的独立结论。

| `TaskTermination.Kind` | `fold` 处理器收到的参数 |
|---|---|
| `SUCCESS` | 成功值，可为 null。仅此分支的 `successful()` 为 true |
| `FAILED` | `FailureCause`，区分用户代码失败和提交拒绝，保留原始异常 |
| `CANCELLED` | `CancellationReason`，如快速失败导致的 `ABORTED_BY_FAIL_FAST` |

`fold` 需要三个处理器，返回所选处理器的结果。

```java
Price price = batch.results().get(i).fold(
        value -> value,
        failure -> {
            LOGGER.warn("price failed for {}", sku, failure.cause());
            return Price.UNKNOWN;
        },
        reason -> Price.UNKNOWN);
```

统计失败时用 `result.failureCause() != null`，取消原因看 `result.cancellationReason()`。
例如[竞速](#race-k)成功后，其余因此被取消的请求会报告 `QUORUM_REACHED`。

成功时 `throwable()` 返回 null。失败和取消都携带异常，`valueOrThrow()` 抛出的
`ExecutionException` 会保留该异常作为原因。`failed` 和 `cancelled` 工厂都保留传入的异常对象。
任务自行抛出 `CancellationException` 可能属于用户代码失败，取消结果也可能携带其他类型的异常。

**升级到 0.7 时**，把 `ImmediateResult.failure()` 改为 `throwable()` 后重新编译。
[0.4 迁移指南](migration-v0.4.md) 中的方法引用要改用 `ImmediateResult::throwable`。
`ScopeTermination.failure()` 和 `TaskExitObservation.failure()` 保持不变。

**补偿前先确认退出。** 未成功的任务也可能执行过，用幂等键或对账跟踪副作用。
直接任务整体看 `executionExitConfirmed()`，单个任务看[退出观测](reference/diagnostics.md#completion-snapshots)
是否非 null（`completions().get(i)` 或 `members().get(name)`）。

### 作用域终止 `ScopeTermination` <a id="scope-termination"></a>

`ScopeTermination` 描述整次运行。`SUCCESS` 无载荷，只有此时 `successful()` 为 true。
`FAILED` 携带 `failureCause()`、原始异常 `failure()` 以及已知时的 `failedTask()`。
`CANCELLED` 携带 `cancellationReason()`。访问其他分支的字段会得到 null。

`map` 和任务组都优先报告已记录的失败。按输入或声明顺序选择首个失败，汇总排在成员之后，
与完成先后无关。`failedTaskResult()`、组的 `failedTaskName()` 和 `orThrow()` 选择一致。
组的首个失败可能来自汇总，`results()` 只含成员。没有失败时，直接取消成员可使组记为
`CANCELLED_BY_MEMBER`，否则以已生效的取消来源为准。[竞速](#race-k)另有判定规则。

`orThrow()`、`valuesOrThrow()` 和 `terminalValueOrThrow()` 原样抛出非受检异常，
把受检异常包装为 `CompletionException`。若本次读取检查的任务中有取消且无失败，
则抛出 `CancellationException`。参见[批次汇总示例](#batch-combine)。

```java
ScopeTermination termination = batch.termination();
if (termination.kind() == ScopeTermination.Kind.FAILED) {
    LOGGER.warn("批次失败于 {}", termination.failedTask(), termination.failure());
} else if (termination.kind() == ScopeTermination.Kind.CANCELLED) {
    LOGGER.info("批次以 {} 结束", termination.cancellationReason().kind());
}
```

Guava 监听器可使用[已完成的适配器](#guava-completablefuture)。

## 中断与清理

`map` 和 `runAll` 在等待结果及清理时不因调用线程中断而退出，返回时恢复标志。
已有中断标志也会照常执行。若中断表示停止，可在调用前后检查 `Thread.currentThread().isInterrupted()`。
超时、快速失败、父级取消、工作线程中断和检查点仍然生效。

外部事件通过 [`cancelOn`](#request-cancellation) 停止任务。若只关心外层 future 被取消，可仅转发这一个事件。

```java
SettableFuture<Void> stop = SettableFuture.create();
outerFuture.addListener(() -> {
    if (outerFuture.isCancelled()) {
        stop.set(null);
    }
}, MoreExecutors.directExecutor());
par.map(ids, this::fetch, BatchOptions.timeout("fetch", timeout).cancelOn(stop));
```

取消中断投递结束后，工作线程才能归还线程池，避免后续任务收到迟到的中断。
执行退出不代表线程交接已完成。直接执行器或 `CallerRunsPolicy` 可能让任务在调用线程开始等待前内联执行。
退出时恢复进入任务时的标志，其间新收到的外部中断可能丢失。执行器交接、任务代码或资源关闭阻塞时，
实际耗时可能超过截止时间。

**清理预算**　结果全部确定后，最多再等 `closeGrace`。零表示不等待。默认用剩余执行预算，
超时时已经为零。若需在超时后等待退出，显式设置宽限期。中断既不重置也不跳过预算。

**资源归属**　`executionExitConfirmed()` 在返回时冻结，确认直接元素、成员及汇总已执行完
`finally` 或已确定永远不会启动。[收养的来源](#adopted-futures)有单独的确认语义，嵌套调用需分别检查。
`unexitedExecutions()` 列出未确认退出的任务名和数量，不另发告警。

任务独占的资源在任务内关闭。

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

**所有使用者退出后**才能释放共享资源。嵌套任务可能比父任务晚退出，未确认时由应用安排后续清理。
库不会关闭捕获或返回的对象，也无法管理外部线程、异步操作或强制任务退出。关闭失败遵循 Java 主异常和
抑制异常规则。[迟到的异常](reference/cooperative-cancellation.md#logging-after-cancellation)会随任务身份记录，
不改写已确定的取消结果。

### 应用停机

`close()` 幂等，立即拒绝新工作，已准入的运行排空后释放内部定时器和超时服务。
它不等待执行退出，也不关闭注册的线程池。

```java
runtime.close();
if (runtime.awaitQuiescence(Duration.ofSeconds(30))) {
    httpExecutor.shutdown();
    databaseExecutor.shutdown();
} else {
    LOGGER.warn("Still draining {}", runtime.snapshot());
}
```

- 先调用 `close()`。`awaitQuiescence` 等待运行时关闭、准入和 future 排空、执行退出以及内部服务关闭。
  超时返回 false，非正超时只检查一次。即使已经静止，中断检查也先于状态检查。
  传播 `InterruptedException`，或恢复标志并按应用策略继续停机。
- 超时或中断后，应用仍负责收尾，可继续等待或按策略调用 `shutdownNow()`。中断不能保证执行已经退出。
- `inFlight()` 统计正在准备的准入和尚未排空的批次，归零时被取消的任务可能仍在运行。
  `snapshot()` 还包括关闭标志和未退出的执行信号数。各项独立采样，只用于诊断日志。

## 取消与嵌套批次

嵌套 `map` 和 `runAll` 继承取消和最早的适用截止时间。准备任务时捕获 TTL 绑定，工作线程回放后恢复原绑定。
普通 `ThreadLocal` 不传播。需并行的工作放在同一组中。库不提供运行中的成员句柄，
取消应用自行包装的 future 不能证明内部执行已退出。

### 用 `cancelOn` 在请求完成时取消执行 <a id="request-cancellation"></a>

用调用方持有的 `ListenableFuture<?>` 表示请求断开等外部事件。来源以成功、失败或取消中的任一方式
完成，都会取消整个批次或任务组，包括 `mapAndCombine` 的终端汇总，并像 deadline、fail-fast 一样中断
正在运行的执行；没有不中断的变体。库不会完成或反向取消来源。

```java
SettableFuture<Void> disconnect = SettableFuture.create();
onClientDisconnect(() -> disconnect.set(null));
TaskBatchResult<Price> prices = par.map(
        skus,
        this::fetchPrice,
        BatchOptions.timeout("prices", Duration.ofSeconds(3)).cancelOn(disconnect));
```

组的取消输入在 `GroupStart` 上声明一次，必须位于首个成员之前。`TaskOptions` 刻意不提供成员级
`cancelOn`：请求取消属于整个作用域，而不是一套独立的成员政策。

```java
TaskGroupResult<Void> prices = runtime.group("prices", Duration.ofSeconds(3))
        .cancelOn(disconnect)
        .par(TaskKey.<Price>named("price"), par, () -> fetchPrice(sku))
        .runAll();
```

- 请求、祖先和截止时间中最先提交的取消生效。请求取消决定作用域的最终结果时，`termination()`
  报告 `CANCELLED_BY_CALLER`。由该作用域取消的批次元素、组成员和终端汇总任务报告
  `CANCELLED_BY_PARENT_SCOPE`。`map` 和组优先报告已记录的失败。若某个组成员先被直接取消，
  之后请求才取消，组会优先报告 `CANCELLED_BY_MEMBER`。
- 准备成功后、绑定和提交前才注册来源。已完成的来源能阻止内联执行。空批次和空组无需注册就成功，
  `mapAndCombine` 拒绝空输入。
- 同一来源可供多次运行使用，每次正常结束时断开自己的监听连接。选项会保留来源，应随请求释放。有界清理照常进行。

### 在任务中读取嵌套 `map` 的结果 <a id="nested-reads"></a>

`valuesOrThrow()` 直接读取已冻结的批次或组结果，无需等待或处理受检异常。

```java
TaskBatchResult<Report> reports = cpuPar.map(customers, customer -> {
    List<Order> orders = dbPar.map(customer.orderIds(), this::loadOrder, BatchOptions.inheritTimeout("orders"))
            .valuesOrThrow();
    return Report.of(customer, orders);
}, BatchOptions.timeout("reports", Duration.ofSeconds(5)));
```

让内层异常直接向外传播。包装 `CancellationException` 可能让取消被归为用户代码失败。
外层元素已被取消时保留原归因。外层作用域已提交取消、而执行随后抛出取消异常先结束时，
按外层原因（如 `DEADLINE_EXCEEDED` 或 `ABORTED_BY_FAIL_FAST`）归因。
若仅内层取消、外层仍在运行，外层元素会将该异常记为用户代码失败。

检查点提交继承的超时时，组与观察到超时的成员或汇总同记 `DEADLINE_EXCEEDED`。
仅时间流逝不会改变业务代码主动抛出的取消异常的归因。需要部分结果时可[逐项用 fold 处理](#task-future-attribution)。
组成员是 `Callable`，也可抛受检异常。

## 诊断问题

用 `runtime.executorDependencyReport()` 查看[嵌套调用选中的执行器](reference/diagnostics.md#nested-observation)。
同一个自环可能对应子任务直接执行、由另一个线程完成，或在队列中超时。查看任务耗时和结果用
[完成观测](reference/diagnostics.md#completion-snapshots)。要接收告警，请[配置日志后端](reference/diagnostics.md#library-logging)。
记录依赖失败时，`io.github.monadrome.parallelinscope.ExecutorDependencyGraph` 会发出告警。

## 清理已取消的排队任务

执行前取消会释放任务捕获的对象和执行位置。队列项仍可能占用容量，导致后续提交被拒绝。
物理 `ThreadPoolExecutor` 队列中存放的就是已准备的 `RunnableFuture`，所有者可调用 `pool.purge()`。
包装任务的执行器要管理实际入队的对象。清理队列无法终止运行中的任务。定期清理及其停机由应用负责。

## 通用阻塞队列

`DrainingBlockingQueue` 和 `ResizableBlockingQueue` 不属于本库，它们位于独立的
[blocking-queues](https://github.com/monadrome/blocking-queues) 项目
（`io.github.monadrome:blocking-queues`，包名 `io.github.monadrome.queues`），使用时请显式声明该依赖，用法与契约见该项目文档。

## Java 应用集成 <a id="integration-recipes"></a>

### 与 MDC（SLF4J）协作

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

### 与 OpenTelemetry 协作

在调用线程捕获含 baggage 和自定义键的完整上下文，在任务内设为当前上下文。

```java
Context parent = Context.current();
TaskBatchResult<String> batch = databasePar.map(ids, id -> {
    Span span = tracer.spanBuilder("load").setParent(parent).startSpan();
    try (Scope ignored = parent.with(span).makeCurrent()) {
        return load(id);
    } finally {
        span.end();
    }
}, BatchOptions.timeout("load", Duration.ofSeconds(3)));
```

OTel API 由应用提供。只设置父 span 会遗漏 baggage 和自定义键。关闭 `Scope` 恢复原上下文，
`span.end()` 只结束 span。仅为实际进入的任务创建 span，在任务退出时结束，取消或同步返回都可能更早发生。
嵌套调用要在当前作用域内重新捕获 `Context.current()`。库不创建 span，OTel agent 也未必覆盖补窗、汇总或自定义执行器。

### 客户端超时

中断未必能唤醒阻塞中的 socket 读取。每次调用都应设置连接和读取超时。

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

TaskBatchResult<String> executions = httpPar.map(urls, url -> {
    try {
        return fetch(url);
    } catch (IOException failure) {
        throw new UncheckedIOException(failure);
    }
}, BatchOptions.timeout("fetch", Duration.ofSeconds(5)));
```

读取超时只限制单次等待。即便触发快速失败、`cancelOn` 或竞速结束，读完整个响应或关闭资源仍可能超出清理预算。
若需尽早终止，见[登记可中止的资源](reference/cooperative-cancellation.md#on-cancellation)。

### 指标回调

在调用线程汇总[冻结的观测数据](reference/diagnostics.md#completion-snapshots)。

```java
TaskBatchResult<Account> batch = httpPar.map(accountIds, this::fetchAccount,
        BatchOptions.timeout("accounts", Duration.ofSeconds(3)));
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

### 从 `ListenableFuture` 到 `CompletableFuture` <a id="guava-completablefuture"></a>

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

因为 `map`/`runAll` 是同步的，结果以已经冻结的 `ImmediateResult` 返回，没有运行中的库 future 可组合。
其他库产出的 future 以[收养成员](#adopted-futures)加入组。

### 与 Resilience4j、Sentinel、Spring 协作

独立的[集成样例](https://github.com/monadrome/parallel-in-scope/blob/main/integrations/README.md)
演示了这些库与批次、任务组的配合。以下三条规则适用于任何容错或流控库：

- 在任务代码内围绕一次下游调用获取许可。在调用方围绕 `map` 获取的熔断许可或 Sentinel 入口会把整个扇出算成一次调用。
- 不要把取消计为下游故障。fail-fast、截止时间和 `cancelOn` 会中断任务代码；记录这些失败的熔断器或降级规则会因为兄弟任务被取消而打开。
- 时间和并发限制交给批次或任务组。时间限制器或线程池隔离会把调用移到作用域取消信号到不了的线程上。

Resilience4j 1.7 的重试在退避被中断时会以未声明的 `InterruptedException` 抛出并清除中断标志；样例会恢复中断标志并报告取消。
在 Spring 中注册物理 `ThreadPoolExecutor` Bean，并在 lifecycle 的 stop 阶段关闭运行时、等待静默，再销毁线程池 Bean。

## 运行规则

- `ParRuntime` 应覆盖应用生命周期，并在应用关闭时关闭它。
- 注册执行器的所有权在库外；由拥有它的组件负责关闭。
- 为每批任务提供稳定 task name，并在长 CPU 任务中设置 checkpoint。
- 需要隔离的资源应使用不同 `Par`，即使它们同为 IO。
- `MultiTaskContext`、`ExecutorRuntime` 和 `ExecutorIdentity` 是运行时/内部概念，不应由应用构造或缓存。
