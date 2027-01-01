# 使用指南

本指南跟随开发分支。使用 `0.6.0` 请看[稳定版指南](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/user-guide.md)。

| 需求 | 从这里开始 |
|---|---|
| 跑通第一次调用 | [快速上手](#quickstart) |
| 对多个输入执行同一操作 | [`batch` → `map` → `runAll`](#batch) → [限制提交](#submission-window) → [处理部分失败](#join-policy) |
| 在同一截止时间内将整批结果汇总为一个值 | [`combine` → `runAll`](#batch-combine) |
| 从多个副本中取得最先成功的 *k* 个响应 | [`raceK`](#race-k) |
| 执行返回类型不同的操作 | [`ParRuntime.group`](#task-group)或[收养已有的 future](#adopted-futures) |
| 读取部分结果 | [处理单项结果](#read-outcome) → [判断整个作用域的结局](#scope-termination) |
| 请求断开时停止任务 | [设置信号](#request-cancellation) → [查明取消来源](reference/cooperative-cancellation.md#cancellation-sources) |
| 处理超时 | [释放资源前确认退出](#resource-release) → [测试清理逻辑](testing/testing-your-code.md) |
| 向任务传递请求数据 | [绑定输入](#scope-inputs) → [选择继承范围](#input-inheritance) → [限制读取期限](#binding-lifetime) |
| 管理服务的线程池 | [用 `ParRuntime` 注册线程池](#build-the-execution-topology) → [安全停机](#shutdown) |
| 与其他库配合使用 | [作用域输入](#scope-inputs) · [MDC](#mdc) · [集成配方](recipes.md) |

## 5 分钟快速上手 <a id="quickstart"></a>

本例使用 **0.7.0-SNAPSHOT**。如果从 Maven Central 安装了稳定版，请看
[0.6.0 快速上手](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/quickstart.md)。

试用当前源码时，先用 JDK 25 和 Maven 3.9.x 在仓库根目录执行
`mvn install -DskipTests -Dmaven.javadoc.skip=true`，再把本地安装的库加入
Java 8 及以上应用的 `<dependencies>`。

```xml
<dependency>
  <groupId>io.github.monadrome</groupId>
  <artifactId>parallel-in-scope</artifactId>
  <version>0.7.0-SNAPSHOT</version>
</dependency>
```

导入 `io.github.monadrome.parallelinscope.*`、`java.time.Duration`、`java.util.Arrays`
和 `java.util.concurrent.*`，在 `main` 中运行以下代码。

```java
ExecutorService pool = Executors.newFixedThreadPool(4);
ParRuntime runtime = ParRuntime.builder()
    .register(ParId.of("io"), pool)
    .defaultPar(ParId.of("io"))
    .build();
try {
    TaskBatchResult<Integer> result = runtime.defaultPar()
        .batch("squares", Duration.ofSeconds(5))
        .parallelism(2)
        .map(Arrays.asList(1, 2, 3, 4), n -> n * n)
        .runAll();
    System.out.println(result.valuesOrThrow());
} finally {
    runtime.close();
    pool.shutdownNow();
}
```

预期输出为 `[1, 4, 9, 16]`。最多同时有两个在途任务。`runAll()` 等待结果确定，
`valuesOrThrow()` 按输入顺序读出值。映射函数首次抛出异常时会取消其余未完成任务。
在映射函数里处理受检异常，例如将 `IOException` 包装为 `UncheckedIOException`。

顶层批次必须指定超时。嵌套调用可以用 `par.batchInheriting("squares")` 继承外层截止时间。
在应用中复用运行时，停机时再关闭。

要同时加载用户和账户等不同数据，见[一次性任务组](#task-group)。
[交互演示](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)（英文）可观察失败、超时和滑动窗口如何相互影响。

重载、默认值和异常以所用版本的 Javadoc 为准。下文的 API 链接指向开发版源码。

## 用 `ParRuntime` 绑定执行器 <a id="build-the-execution-topology"></a>

启动时创建一个 [ParRuntime](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/ParRuntime.java)，按下游服务注入 `Par`。同一线程池即使注册两个名字，仍然共用工作线程。先[选择线程池和拒绝策略](reference/diagnostics.md#executor-registration)，再设置单次请求的并发上限。

默认在构建运行时时尝试启动一个诊断线程。启动失败后，该运行时会丢弃异步诊断消息。
首次设置截止时间时启动定时线程，按需创建超时动作线程。
定时线程常驻到运行时关闭，动作线程空闲后可以退出。

- 在构建器上设置 `prestartDeadlineThreads(true)`，可在 `build()` 时启动定时线程和一个动作线程。
  任一启动失败，构建就会失败。默认按需启动时，定时线程首次启动失败后，下次请求可以重试。
  对已接收的超时任务，动作线程创建失败后会继续重试，直到交付成功或任务取消。
- 用 `serviceThreadFactory(factory)` 自定义诊断、定时和动作线程，包括关闭后为已接收的超时任务创建的线程。
  工厂必须支持并发调用，及时返回新建且尚未启动的线程。请避免在工厂内等待任务组完成，该组的定时器可能正等着这个线程启动。
  运行时保留工厂设置，包括线程是否为守护线程。
  默认工厂在构建者所属的非守护线程组中创建有名称的守护线程。旧版 JDK 如启用安全管理器，需允许 `modifyThread`。
  已注册的业务执行器继续使用自己的线程工厂，由应用负责关闭。

创建定时线程时，工厂返回 `null` 会使调用抛出 `IllegalStateException`。
按需启动时，如果工厂抛出 `RejectedExecutionException`，则沿用调度器拒绝任务时的处理规则。
继承的调度器拒绝任务后，嵌套作用域可以改用自身运行时的调度器。
如果此时已经到期，作用域可以直接超时，无需再安排定时任务。
最终仍被拒绝时，除非取消已覆盖相关任务，否则调用者会收到拒绝异常。

请在处理请求前构建运行时。内部线程可能继承创建者的线程局部变量，包括首次请求携带的数据。
请保证继承回调安全且及时返回。PIS 不保证隔离这些值，也不会主动向内部线程传递业务 TTL。
Java Agent 仍可能自行传递上下文。`Checkpoints.onCancellation` 回调可能在任意线程执行，请在注册时显式捕获所需数据。
每个业务任务仍有独立的 TTL 快照，不受提交线程变化影响。

```java
ParRuntime global = ParRuntime.builder()
        .register(ParId.of("database"), databaseExecutor)
        .register(ParId.of("http"), httpExecutor)
        .defaultPar(ParId.of("http"))
        .build();

Par httpPar = global.par(ParId.of("http"));
Par databasePar = global.par(ParId.of("database"));
```

## 用 `Par.batch` 声明批次 <a id="batch"></a><a id="map"></a><a id="用-map-执行批次"></a>

在负责映射的 `Par` 上声明批次。用 `par.batch(name, timeout)` 指定超时，
或用 `par.batchInheriting(name)` 继承外层任务的截止时间。
要复用不可变的 [BatchOptions](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/BatchOptions.java)，
每次执行都用 `par.batch(options)` 新建批次。

1. 调用 `map` 之前，在 `BatchStart` 上按需设置 `parallelism`、`joinPolicy`、`closeGrace`、
   `cancelOn` 和[作用域输入](#scope-inputs)。
2. 调用 `map(inputs, function)` 声明映射，得到 `MappedBatch<R>`。
3. 用 `runAll()` 取按输入排列的结果，或用 [`raceK(k)`](#race-k) 取最先成功的 *k* 项。
   要在全部成功后[汇总](#batch-combine)，就在映射后调用 `combine(combinePar, combiner)`。
   返回的 `CombinedBatch<R, C>` 只能用 `runAll()` 执行。

**只有 `runAll()` 和 `raceK(k)` 才启动执行。** 此前 `map` 只保存集合引用，
不读取大小，也不遍历元素。执行前对集合的修改会反映在结果中。若声明了继承截止时间，
即使输入为空，终结调用也会检查是否有父任务。输入非空时，批次自身的超时从首次检查
集合大小之后开始计算，包含复制[输入快照](#nullability)的时间。检查大小时，继承的截止时间仍然有效。
快照中仍有元素时，批次会在提交前统一解析一次作用域输入，
为每个任务分别捕获 TTL，并建立取消关联。

整条调用链只能在创建它的线程上使用一次。请接着使用每一步返回的对象。
调用 `map` 后起始阶段失效，调用 `combine` 后映射阶段失效。
有效的终结调用会消耗整条声明，即使准入失败（例如没有外层截止时间可继承）也无法重用。
跨线程调用或使用已失效的阶段会抛出 `IllegalStateException`。
声明时就会检查映射函数和汇总函数是否为 null，以及汇总用的 `Par` 是否来自同一运行时。

### `parallelism` 与滑动窗口 <a id="submission-window"></a><a id="submission-window#_1"></a>

100 个输入设置 `parallelism(8)`，最多有八项已提交但尚未完成，排队也占名额。完成一项才补一项。十个并发批次可能同时提交 80 项，保护下游还需共享限额。

### 用 `AWAIT_ALL` 等待每个元素 <a id="join-policy"></a>

```java
TaskBatchResult<Quote> quotes = quotePar.batch("quotes", Duration.ofSeconds(5))
        .parallelism(8)
        .joinPolicy(JoinPolicy.AWAIT_ALL)
        .map(skus, this::quote)
        .runAll();
Map<TaskTermination.Kind, Integer> counts = quotes.terminationKindCounts();
```

如果缺一个结果就无法继续，用 `valuesOrThrow()`。报价页可以展示部分结果，因此按输入顺序读取 `quotes.results()`。
映射函数失败时，默认策略会取消其余未完成项。正在运行的任务和仍在等待提交的任务都会记为
`ABORTED_BY_FAIL_FAST`。`AWAIT_ALL` 则会继续提交。捕获映射异常后返回兜底值可能把失败记为成功。
如果任务已经取消，随后返回的值无法改变取消结果。

例如，六项查询中，线程池已满，第二次提交触发 `AbortPolicy`，`execute()` 在任务开始前
抛出 `RejectedExecutionException`。批次随即停止提交。
没有并发取消时，第二至第六项都记为 `SUBMISSION_REJECTED`。
如果第一项还未完成，`AWAIT_ALL` 允许它继续，默认的 `FAIL_FAST` 会请求取消它。

执行器处理提交时可能先发生超时或请求取消。如果最后一个映射函数已返回，工作线程仍阻塞在
`execute()` 内，取消可以让等待提交的调用方继续执行。已确定的结果保持不变。
调用方自己阻塞在 `execute()` 内时，仍需等它返回。

先被取消的项仍然保留取消结果。
重试前请逐项检查结果。用 `FailureCause.kind()` 判断是否被拒绝，
内部包装异常 `SubmissionException` 仅在包内可见。

使用 [`CallerRunsPolicy`](reference/diagnostics.md#executor-registration) 时，饱和的线程池
可以在提交线程上执行映射函数。如果 `execute()` 正常返回，批次按通常的规则处理映射结果。

### 取前 k 个成功 <a id="race-k"></a>

任意两个副本成功即可时，用竞速。第二个成功结果会触发取消其余未完成的任务。只要还可能凑齐两个成功结果，单个副本失败也能继续。

```java
BatchRaceResult<Reply> race = replicaPar.batch("read", Duration.ofMillis(200))
        .map(replicas, this::readReplica)
        .raceK(2);
List<Reply> replies = race.winnerValuesOrThrow();   // 恰好两个
```

只需一个响应时用 `raceK(1)`。竞速自行决定何时结束。
指定了 `JoinPolicy.AWAIT_ALL` 或 `k < 1` 时，`raceK(k)` 抛出 `IllegalArgumentException`，
仍可在该映射阶段调用 `runAll()`。若执行时复制到的候选项少于 `k` 个，
准入会抛出同一异常，此时批次已被消耗。

成功时 `winnerValuesOrThrow()` 按接纳顺序返回胜出的值。`results()` 按输入排序，可能包含额外的成功项。竞速已确认取消后，如果某个候选任务处理了超时并正常返回，它的值仍可能出现在 `results()` 中，但其位置不会再加入 `winnerIndices()`。成功返回 null 也算一次。参见 [BatchRaceResult](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/main/java/io/github/monadrome/parallelinscope/BatchRaceResult.java)。

### 用 `combine` 汇总批次 <a id="batch-combine"></a><a id="mapandcombine"></a><a id="用-mapandcombine-汇总批次"></a>

对非空批次，在 `runAll()` 前用 `combine` 声明汇总。只有每一项都成功，汇总函数才会收到
按输入顺序排列的值。映射、排队和生成报表共用同一个截止时间。

```java
BatchCombinedResult<Price, Report> run = ioPar.batch("prices", Duration.ofSeconds(3))
        .parallelism(8)
        .map(ids, this::loadPrice)
        .combine(cpuPar, this::buildReport)
        .runAll();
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

不同操作返回不同类型时，用任务组。在同一线程声明并执行一次，`runAll()` 才开始计时并提交任务。
记得给[汇总预留线程池容量](#batch-combine)。

### 用 `GroupStart` 配置任务组 <a id="group-options"></a>

`ParRuntime.group(...)` 返回 `GroupStart`，在这里设置 `cancelOn`、`closeGrace` 和 `joinPolicy`。
第一次调用 `par` 或 `adopt` 后得到 `GroupStep`，此时可以继续添加成员，组设置已经固定。

成员互相独立时，在首个成员前设置 `.joinPolicy(JoinPolicy.AWAIT_ALL)`。
成员超时仍会停止整组。两种策略下只要有成员失败，就不会执行汇总。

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

`executionExitConfirmed()` 返回 true 时，所有收养的 future 都已结束。即使 future 已取消，生产者仍可能在运行。如果前面的同步监听器抛出 `Error`，Guava 可能跳过任务组的监听器。此时即使源 future 已成功，任务组也可能超时。

<a id="read-task-attribution-from-a-future"></a>

## 即时结果 `ImmediateResult` <a id="task-future-attribution"></a>

批次中第 `i` 项的结果用 `batch.results().get(i)` 读取。任务组成员的结果用原来的键调用 `groupResult.resultOf(key)` 读取。
判断整体结果要看[作用域终止状态](#scope-termination)，释放共享资源前还要[确认执行已经退出](#resource-release)。

### 区分 null 和失败 <a id="nullability"></a>

终结调用会浅复制非空输入集合，复制耗时计入超时预算。若并发集合在准入时发生变化，
批次大小和提交窗口上限由快照中的实际元素数决定。元素为 null 会在任何任务执行前抛出
`NullPointerException`。映射函数**可以成功返回 null**。

集合为 null 或初始为空时会跳过复制。其他情况下，以复制得到的快照判断批次是否为空。
当输入为空且其他校验通过时，普通批次的 `runAll()` 返回空结果，不监听 `cancelOn`。带汇总的 `runAll()` 和 `raceK(k)`
会抛出 `IllegalArgumentException`。竞速要求快照中至少有 `k` 个候选项。

核心包用 JSpecify `@NullMarked` 默认声明非空，`@Nullable` 标记例外。
注解供静态工具使用，不增加运行时检查。

### 用 `fold` 处理单项结果 <a id="read-outcome"></a>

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

### 作用域终止 `ScopeTermination` 与失败优先级 <a id="scope-termination"></a>

普通批次和任务组中，失败优先于取消。首个失败按输入或声明顺序确定，汇总排最后。`failedTaskResult()` 为空只表示没有记录失败，超时仍可能留下取消项。报告成功前要检查 `termination()`。[竞速](#race-k)按成功数判定。

## 中断与清理 <a id="cleanup"></a>

`runAll()` 和 `raceK(k)` 等待期间即使调用线程被中断也会继续等待，返回时恢复中断标志。直接执行器或 `CallerRunsPolicy` 内联执行任务时会恢复进入任务前的标志，可能丢失执行期间收到的中断。要停止作用域，请用[取消信号](#request-cancellation)。阻塞提交、内联执行或缓慢清理都可能超过截止时间。

如果自定义工作线程的 `interrupt()` 抛出异常，框架仍会尝试取消其余任务和待完成的提交。拒绝中断的线程可能仍在执行已结算为取消的任务。释放共享资源前，请先确认执行已退出。

### 超时后用 `executionExitConfirmed()` 检查退出情况 <a id="resource-release"></a>

等所有使用者都退出后才能释放连接。`executionExitConfirmed()` 只记录返回时已知的直接执行退出情况，包括 `finally`。嵌套任务可能比父任务活得更久，嵌套调用和收养的生产者要单独确认。任务私有资源在任务内关闭。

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

默认用剩余预算等待退出。确认期限已到后，默认等待时间为零。用 `closeGrace` 额外留出时间。若 `unexitedExecutions()` 仍列出任务，安排后续清理，重试前核对副作用。[让阻塞调用响应取消](reference/cooperative-cancellation.md)。

清理等待超时时，运行时会尝试记录一条警告，包含作用域名称和两项等待的结果。
任务可能已经退出，但最终观察尚未发布。预算耗尽后，最终观察也可能在两次检查之间到达。
如果[诊断日志](reference/diagnostics.md#library-logging)
正在处理上一条记录、日志后端出错或运行时已停机，警告可能丢失。即使没有看到警告，也要检查返回结果。

### 应用停机 <a id="shutdown"></a>

如果嵌套作用域在另一个运行时中执行，即使设置期限的运行时先关闭，子作用域继承的期限仍然有效。若原运行时拒绝设置新定时器，子作用域所在的运行时只会使用被拒绝后剩余的时间。

如果超时处理线程启动失败，运行时会重试派发，截止时间保持不变。检查点仍能发现到期，其他任务可能要等到线程启动后才收到取消通知。请为阻塞 I/O 单独设置超时。

如果任务组在接管外部 Future 后准备失败，运行时仍会等待该 Future 完成。外部任务若拒绝取消，运行时可能一直无法确认清理完成。

关闭运行时以停止准入。只有线程池所有者负责关池。`inFlight()` 归零时任务可能还在清理，因此要等待静默。传播 `InterruptedException` 或恢复中断标志。超时或中断后仍需负责清理。

对所有批次和任务组，`snapshot().activeAdmissions()` 统计启动到首次提交阶段结束的调用，
包括执行器在提交线程上内联执行的工作。进入结果等待或清理阶段后，竞速和带汇总的批次也已结束准入。
`inFlight()` 会把准入数和结果尚未全部确定的运行数相加，同一次运行在启动期间可能计入两次。

运行时还要确认所有内部服务都接受了关闭请求，才能报告静默。如果某个服务阻塞或拒绝关闭，
等待超时后仍需处理未完成的清理。`close()` 执行期间的关闭异常可能直接抛给调用方。
之后在完成回调中发生的关闭异常不会改写任务结果。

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

嵌套调用继承取消信号并受最早截止时间约束。任务组还剩 100 毫秒时，内层批次即使请求
200 毫秒，也最多只能用 100 毫秒。即使外层结果已确定，仍在运行的代码此时才启动内层批次，
原截止时间也不变。要查看嵌套任务组实际生效的截止时间，请在该组返回的 `TaskGroupResult`
上调用 `deadlineNanos()`。外层期限已到时也可以这样查看。
阻塞适配器用完这份预算后不会重新开始等待。如果限时等待没有取得结果，且请求已取消作用域，
即使等待本身也已超时，适配器仍会抛出取消异常。
如果其他成员的较短期限到期导致整组取消，而当前任务还有剩余时间，
即使定时器回调延迟，未取得结果的等待和 `Checkpoints.checkSleep` 也会抛出取消异常。
不要让阻塞等待的父任务占满子任务所需的线程池。

两种等待策略下，**更短的超时设在哪里**都会影响结果。

- 用 `TaskOptions.timeout` 给组成员设 30 毫秒。成员超时会停止整组。在 `AWAIT_ALL` 下，即使成员先失败，也会解除自己的计时器，其他成员保留原预算。
  若组已确认超时，成员正常返回的值仍可保留，但组会跳过汇总。
- 给**成员内部调用的批次**设 30 毫秒。批次超时后，成员可以处理这个结果，在剩余预算内继续执行。

要区分请求信号、继承的超时和同伴失败，请查[取消来源表](reference/cooperative-cancellation.md#cancellation-sources)。

### 用 `cancelOn` 在请求完成时取消执行 <a id="request-cancellation"></a>

```java
SettableFuture<Void> disconnect = SettableFuture.create();
onClientDisconnect(() -> disconnect.set(null));
TaskBatchResult<Price> prices = par.batch("prices", Duration.ofSeconds(3))
        .cancelOn(disconnect)
        .map(skus, this::fetchPrice)
        .runAll();
```

信号以**任何方式完成**都会请求取消整个作用域，包括汇总。如果只希望断连触发取消，给每个请求单独建一个信号。批次要在 `map` 前设置 `cancelOn`，任务组要在首个成员前设置。

如果注册信号时抛出异常，调用会清理已准备的工作并原样抛出该异常。信号仍由调用方管理。

如果自定义工作线程的 `interrupt()` 抛出 `SecurityException`，触发信号的调用仍可能正常返回。
请检查[取消日志](reference/diagnostics.md#library-logging)。同一任务结算时，直接执行的监听器如果又抛出 `Error`，
框架会尝试单独记录这次失败。作用域会分别处理其他工作线程的异常。

作用域会先尝试其余取消操作，再原样抛出取消投递中需要向外报告的首个 `Error` 或受检异常。
框架会尽力为后续失败分别记录日志。信号的实现决定哪些监听器异常会传到触发信号的调用方。

嵌套任务内联执行时，取消操作会先尝试执行中止阶段开始前已完成登记且仍有效的资源回调，再通过外层等待中断共用的工作线程。登记与取消并发时，中断可能先到。
如果取消期间启动失败，提交线程可能在中断工作线程前执行剩余的 `Checkpoints.onCancellation` 回调。
每次注册的回调最多执行一次。回调应尽快返回，避免等待提交线程。

### 在任务中读取嵌套批次的 `runAll()` 结果 <a id="nested-reads"></a><a id="map_1"></a><a id="在任务中读取嵌套-map-的结果"></a>

```java
TaskBatchResult<Report> reports = cpuPar.batch("reports", Duration.ofSeconds(5))
        .map(customers, customer -> {
            List<Order> orders = dbPar.batchInheriting("orders")
                    .map(customer.orderIds(), this::loadOrder)
                    .runAll()
                    .valuesOrThrow();
            return Report.of(customer, orders);
        })
        .runAll();
```

如果 `orders` 的检查点最先发现共享期限已到，检查点抛出异常时，`reports` 已能识别这次超时。
若内层批次独立取消，抛到 `reports` 的异常仍可能算作业务失败。若允许部分成功，请[逐项处理结果](#task-future-attribution)。

## 诊断问题 <a id="diagnose"></a>

请求卡住时，检查[执行器依赖与完成日志](reference/diagnostics.md)。

## 清理已取消的排队任务

已取消的任务仍可能占用队列。物理 `ThreadPoolExecutor` 的所有者可调用 `purge()`。包装器自行管理入队对象。清理队列无法停止正在运行的任务。

## 通用阻塞队列

`DrainingBlockingQueue` 和 `ResizableBlockingQueue` 由独立依赖 [blocking-queues](https://github.com/monadrome/blocking-queues) 提供。

## 给作用域绑定输入 <a id="scope-inputs"></a>

[绑定键](#scope-keys) · [配置组成员](#group-bindings) · [选择继承范围](#input-inheritance) · [撤销绑定](#binding-lifetime) · [保存快照](#capture-inputs)

**优先显式传递，推荐作用域绑定，兼容透明传播。**

- 查询单个账户时，把账户 ID 直接传给查询函数。
- 多个任务及其调用的服务都需要同一个租户 ID 时，用 [`ScopeLocal`](#scope-keys)
  绑定一次，还可以[选择子作用域继承哪些键](#input-inheritance)。
- 如果现有组件已经从 `TransmittableThreadLocal`（TTL）读取链路号，可以沿用这种方式。
  框架在准备每个任务时分别捕获 TTL。用 `inheritOnly` 或 `inheritNone` 筛选作用域输入不会改变 TTL 的传播。

声明任务之前，可以用同一个函数给任务组和批次配置请求参数。只修改设置时，参数用
`ScopeStart<?>` 即可。要继续链式调用，就像下面这样返回原来的阶段类型。批次依然可以
调用 `parallelism`，任务组依然可以调用 `par` 和 `adopt`。

```java
static <S extends ScopeStart<S>> S forRequest(S start, ScopeContext request) {
    return start.baseContext(request).closeGrace(Duration.ofMillis(50));
}
```

### 绑定和读取 `ScopeLocal` <a id="scope-keys"></a>

从 0.7.0-SNAPSHOT 起，用同一个键声明和读取输入。下例的所有窗口共享一个租户。
竞速的候选任务和批次的汇总函数也能读取这些绑定。

```java
static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
static final ScopeLocal<String> CURRENCY = ScopeLocal.named("currency");

TaskBatchResult<String> load(Par par, List<String> ids, String tenant) {
    return par.batch("accounts", Duration.ofSeconds(3))
            .binding(TENANT, tenant)
            .parallelism(8)
            .map(ids, id -> TENANT.get() + "/" + id)
            .runAll();
}
```

键名不能为空或全是空白字符，要选可以出现在异常里的名字。两次调用 `ScopeLocal.named("tenant")`
会得到两个独立的键。键未绑定时（包括在任务外），`TENANT.get()` 抛出 `NoSuchElementException`，
`TENANT.find()` 返回 `Optional.empty()`。

### 用 `TaskOptions` 为组成员指定不同输入 <a id="group-bindings"></a>

任务组在声明首个成员前绑定输入。下例让审计只继承组的链路号，汇合仍能读取组的租户。
请选择已注册且有余量运行[汇合](#batch-combine)的 `par`。

```java
TaskKey<String> price = TaskKey.named("price");
TaskKey<String> audit = TaskKey.named("audit");
TaskKey<String> receipt = TaskKey.named("receipt");
TaskOptions traceOnly = TaskOptions.inheritTimeout().inheritOnly(TRACE);
ScopeContext order = ScopeContext.empty()
        .with(TENANT, "shop-A").with(TRACE, "incoming").with(CURRENCY, "USD");

TaskGroupResult<String> result = forRequest(runtime.group("checkout", Duration.ofSeconds(3)), order)
        .binding(TRACE, "r42")
        .par(price, par, TENANT::get)
        .par(audit, par, traceOnly, () -> TRACE.get() + "/" + TENANT.find().orElse("-"))
        .combine(receipt, par, values -> TENANT.get() + "/" + values.valueOf(audit))
        .runAll();
String label = result.terminalValueOrThrow();  // "shop-A/r42/-"
```

### 选择继承范围与 `binding` 的优先级 <a id="input-inheritance"></a>

在任务组或批次的起始阶段、`BatchOptions` 和 `TaskOptions` 上，
都以最后一次选择的来源为准。成员和汇合分别对组的输入应用各自的选项。
上例中，给成员指定不同选项会得到以下结果。

| 成员的输入声明 | 链路号 | 租户 | 币种 |
|---|---|---|---|
| `inheritAll()`（默认） | `r42` | `shop-A` | `USD` |
| `inheritNone()` | 无 | 无 | 无 |
| `inheritOnly(TRACE)` | `r42` | 无 | 无 |
| `inheritExcept(TENANT)` | `r42` | 无 | `USD` |
| `baseContext(order.without(TENANT))` | `incoming` | 无 | `USD` |

`inheritExcept(TENANT)` 也会继承将来新增的键。键列表在声明时就会复制。
连续调用 `inheritOnly(TRACE).inheritExcept(TENANT)` 仍然能读到币种。
要筛选保存的快照，请先在快照上调用 `select` 或 `without`。

**显式绑定优先。** 同一个键以最后一次 `binding` 的值为准，与选择来源的先后顺序无关。
`binding(TRACE, "r42").inheritNone()` 和 `inheritNone().binding(TRACE, "r42")`
都会只留下链路号。即使再调用 `baseContext(order)`，显式绑定也会保留。

嵌套的任务组或批次在调用 `runAll()` 或 `raceK(k)` 时继承当前任务的输入，
即使单独指定了超时，也不会越过当前任务去查找它已排除的键。
收养已有 future 不改变其运行环境。输入设置不影响截止时间、取消或 TTL 传递，
外部执行器不会自动捕获这些绑定。

### 用 `revokeBindingsOnClose` 限制读取期限 <a id="binding-lifetime"></a>

默认情况下，即使[作用域先于任务返回](#cleanup)，
任务在自己的清理代码里仍能读取绑定。若要在作用域关闭时停止后续读取，
可在声明首个成员或调用 `map` 前调用 `revokeBindingsOnClose()`，也可以在 `BatchOptions` 上设置。
每次运行都只撤销自己建立的绑定，时机是有界清理结束后、终结方法返回或抛出异常前。
单是取消或结果确定不会触发撤销。

本次运行通过 `binding` 或 `baseContext` 建立的绑定都在撤销范围内，包括组成员和汇合各自声明的绑定。
继承的绑定仍由原作用域控制。原作用域撤销绑定后，即使在后代任务中，`get()` 和 `find()`
也都会抛出 `IllegalStateException`，既不会读到被覆盖的值，也不会使用备用值。
读取与撤销并发时，可能读到值，也可能抛出异常。即使用同一个对象重新绑定，也会建立新的绑定。

### 用 `ScopeContext.capture` 保存快照 <a id="capture-inputs"></a>

`ScopeContext.capture()` 为同一时刻仍有效的输入生成浅快照，
略过已撤销的绑定，在任务外返回空快照。撤销前保存的快照在作用域关闭后仍可读取。
`order.get(TRACE)`、`order.orElse(TRACE, "-")` 和 `order.contains(TRACE)` 只读这份快照。
`with`、`without` 和 `select` 不改变原快照。键、值和快照的备用值都不能为 null。

撤销无法收回已经读到的对象引用。等所有使用者退出后再释放资源，避免缓存持有请求值的选项或快照。

即使全程在同一线程上，`CompletableFuture` 的回调也可能读到另一个任务的输入。
假设 A 注册 `thenApply`，B 完成 future。如果回调在 B 内直接执行，`TRACE.get()` 读到 B 的链路号。
如果注册时 future 已经完成，回调可能立即在 A 内执行，读到 A 的链路号。
要让两种情况都读到 A 的链路号，可以在 A 调用 `tag` 时只保存这一项。读取快照不会改变当前任务的绑定。

```java
CompletableFuture<String> tag(CompletableFuture<String> source) {
    ScopeContext registered = ScopeContext.capture().select(TRACE);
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
        () -> httpPar.batch("accounts", Duration.ofSeconds(3))
                .map(accountIds, id -> MdcBridge.inExecution(() -> fetchAccount(id)))
                .runAll());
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

[统计结果、作用域规模和任务耗时，用 `recordScopeLifecycleMetrics()` 排查未交付结果的调用，并绑定 Micrometer](recipes.md#metrics)。

### 从 `ListenableFuture` 到 `CompletableFuture` <a id="guava-completablefuture"></a>

[决定保留完整结果还是只传递值和异常](recipes.md#futures)。

### 与 Resilience4j、Sentinel、Spring 协作

[在工作线程控制单次调用，在停机时按顺序释放资源](recipes.md#frameworks)。

## 运行规则

上线前[测试实际线程池与客户端](testing/testing-your-code.md)，包括超时之后的行为。
