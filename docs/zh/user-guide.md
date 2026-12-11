# 使用指南

> 本文档对应最新稳定版 `0.5.0`；`0.4.x` 以来的破坏性变更及其迁移方式见 [CHANGELOG](https://github.com/monadrome/parallel-in-scope/blob/main/CHANGELOG.md)；从 `0.3.x` 升级请按 [v0.4 迁移指南](migration-v0.4.md) 改用类型化 key；更早的迁移见 [v0.3 迁移指南](migration-v0.3.md) 与 [v0.2 迁移指南](migration-v0.2.md)。

`parallel-in-scope` 将一个有限列表作为可取消的批次执行。应用装配层负责长期资源，`Par` 负责一个已绑定的执行器，`MultiTaskContext` 负责单次调用的运行时状态。

它还把一小组固定的、名称各异的操作协调为 `TaskGroup`。任务组以一条一次性链式草稿声明并提交——`runtime.group(name, timeout).par(...).runAll()`——每个成员在同一个 `par(...)` 里同时写出类型化 key、`Par` 与本次运行的执行（已在途的 future 改用 `adopt` 加入）；它不是可动态增长的批次。

## 构建执行拓扑 {#build-the-execution-topology}

在 composition root 创建 `ParRuntime`。每个逻辑入口在注册时绑定应使用的执行器，并将取得的 `Par` 注入需要它的组件。

```java
ParRuntime global = ParRuntime.builder()
        .register(ParId.of("database"), databaseExecutor)
        .register(ParId.of("http"), httpExecutor)
        .defaultPar(ParId.of("http"))
        .build();

Par httpPar = global.par(ParId.of("http"));
Par databasePar = global.par(ParId.of("database"));
```

条目以 `ParId` 为键：`ParId` 是不可变值类型，构造时一次校验（非 null、非空白，按原样使用——不做 trim 或大小写规范化），可以声明为常量复用。id 是逻辑查找键，不是资源身份——物理线程池由 `ExecutorIdentity` 按对象引用判定，两个 id 可以有意共享同一个执行器。`Par.id()` 返回该条目的 id。

id 在构建期注册；`build()` 后其**拓扑**（id 到执行器的绑定和构建时的策略）不可变，未知 id 的 `par(id)` 会失败。注册的执行器属于调用方：关闭 `ParRuntime` 会在已准入运行排空后释放内部 timer 和 timeout-action 服务，绝不会关闭已注册执行器。队列清理由执行器所有者负责。

注册时还会校验每个执行器的契约并读取其结构用于阻塞风险检测：请注册物理池而非装饰器，并避免会静默丢弃任务的拒绝策略。具体规则见[执行器注册](reference/executor-registration.md)。

把运行时，或组件需要的具体 `Par` 条目，显式传给组件。库不保存进程级实例；需要全局入口的应用自行用字段持有运行时。

## 执行批次 {#batch}

`Par.map` 内部并行、调用同步等待后返回；结果对象无需 close。

```java
TaskBatchResult<Account> batch = httpPar.map(
        accountIds, this::fetchAccount,
        BatchOptions.timeout("accounts", Duration.ofSeconds(3))
                .parallelism(8)
                .closeGrace(Duration.ofSeconds(1)));
List<Account> accounts = batch.valuesOrThrow();
ImmediateResult<Account> first = batch.results().get(0);
```

输入顺序固定；null 或空输入返回成功的空结果。所有非空输入集合（包括 List）在准备任务前
浅复制为不可变快照；复制期间不要无同步地修改非并发集合。null 输入元素会在任何任务执行前
被拒绝，但 mapper 成功返回 null 仍然合法。映射使用 JDK `Function`，受检业务异常须在函数内
处理；需要 `Callable` 的单任务使用单成员组。

`.parallelism(n)` 的显式值必须为正，否则入口抛 IllegalArgumentException；缺省值为
Integer.MAX_VALUE，表示不设额外上限——解析时被任务总数封顶，即整批一次性提交。需要
有界窗口时显式取一个匹配下游容量的值。

timeout 必须二选一：`BatchOptions.timeout(name, positiveDuration)` 或 `inheritTimeout(name)`。
继承要求处于库管理的任务内，deadline 不超过父级。首个失败取消未完成的兄弟，包括滑窗外
尚未提交的元素。`valuesOrThrow()` 即时读取，先经过 `orThrow()`：按输入顺序首个已记录执行
失败优先，unchecked 原样抛、checked 包装为 CompletionException；纯取消抛 CancellationException。
成功值允许 null。`terminationKindCounts()` 统计各 outcome，`failedTaskResult()` 返回首个失败元素，
与 `TaskGroupResult` 同名。

executor handoff 失败记录为提交拒绝（`SUBMISSION_REJECTED`），内部 SubmissionException 保留原 cause，包括
Error。参数校验和关闭后的准入错误仍从入口抛出。

`rejectEnqueue` 是唯一改变入队准入的选项，也只有 `SubmissionAwareBlockingQueue` 读取它；换成其他任何队列
它都是惰性的，经某个 `Par` 的首次此类提交会在 runtime 自有线程上打一条告警。它默认是 false。把 SubmissionAwareBlockingQueue
装到物理池上，并按批次显式选择：

```java
ThreadPoolExecutor cpuPool = new ThreadPoolExecutor(
        4, 4, 0L, TimeUnit.MILLISECONDS, new SubmissionAwareBlockingQueue<>(64));

ParRuntime global = ParRuntime.builder()
        .register(ParId.of("cpu"), cpuPool)
        .build();

TaskBatchResult<Score> scores = global.par(ParId.of("cpu")).map(
        records, this::score,
        BatchOptions.timeout("score", Duration.ofSeconds(5)).rejectEnqueue(true));
```

offer 被拒绝时，池子要么开新线程、要么走拒绝处理器，而不是把任务缓冲起来。空闲 worker 只从
队列取任务，所以固定大小的池建满 worker 之后，每个被拒绝的任务都会走拒绝处理器，即使有 worker
空闲。

### 让每个元素都跑完 {#join-policy}

批次默认是 `JoinPolicy.FAIL_FAST`：首个失败取消未完成的兄弟。当每个元素是独立的工作单元，
例如每个 SKU 一次报价，声明 `JoinPolicy.AWAIT_ALL`，一个失败只结束它自己的元素：

```java
TaskBatchResult<Quote> quotes = quotePar.map(
        skus, this::quote,
        BatchOptions.timeout("quotes", Duration.ofSeconds(5))
                .parallelism(8)
                .joinPolicy(JoinPolicy.AWAIT_ALL));
for (ImmediateResult<Quote> quote : quotes.results()) {
    // 每个 SKU 自己的 SUCCESS、FAILED 或 CANCELLED 结果
}
```

每个元素都会运行完，包括滑窗尚未提交的元素；`results()` 保存每个元素自己的结果，失败元素保持
`FAILED` 并带 `FailureCause`。批次 deadline、`cancelOn` 和外层作用域的取消照样取消
所有未完成元素，因此失败之后到期的 deadline 会以 `DEADLINE_EXCEEDED` 结束剩余元素。作用域终止
与 `orThrow()` 指向输入顺序上的第一个失败，与 fail-fast 相同。优先用它，而不是在函数里捕获异常
并返回降级值：宽泛的 `catch` 也会捕获 deadline 或 `cancelOn` 投递给元素的取消，且降级值算作成功。

策略按作用域声明，不会被继承：嵌套的批次或组保持自己的策略，外层作用域被取消时照样取消它。

### 取前 k 个成功 {#race-k}

当若干元素可以互相替代（例如同一份数据的多个副本），而你只需要其中 `k` 个结果时，使用
`Par.raceK`。一旦有 `k` 个元素成功，竞速立即结束，并取消其余元素，正在运行的会被中断：

```java
BatchRaceResult<Reply> race = replicaPar.raceK(
        2, replicas, this::readReplica,
        BatchOptions.timeout("read", Duration.ofMillis(200)));
List<Reply> replies = race.winnerValuesOrThrow();   // 恰好两个，按被接受的顺序
```

失败、被拒绝或被取消的元素都算一次未命中。只要还可能凑够 `k` 个成功，竞速就继续；让 `k` 个成功
变得不可能的那次未命中会以它自己的失败或取消结束竞速，不再等待仍在运行的元素。deadline、`cancelOn`
和外层作用域的取消与 `map` 一样，以 `CANCELLED` 结束竞速。竞速获胜时 `termination()` 为 `SUCCESS`，
被取消的元素读作 `QUORUM_REACHED`。`winnerIndices()` 给出获胜元素的输入位置，`results()` 按输入顺序
保留每个元素自己的结果。在取消到达之前已经完成的元素会保留其结果，所以赢家要从 `winnerIndices()`
读取，而不是筛选成功的元素。

`k` 按位置计数，返回 `null` 也算成功。`parallelism` 限制同时运行的元素数，而不是赢家数；竞速自己
决定批次何时结束，因此拒绝 `JoinPolicy.AWAIT_ALL`。所有元素经滑动窗口一次性准入：如果客户端已经
按自己的时机做请求对冲（hedging），就留在客户端里做。与 `map` 一样，返回时每个结果都已终止；释放与
可能忽略中断的元素共享的资源之前，先检查 `executionExitConfirmed()`。

### 批次终端汇总 {#batch-combine}

`Par.mapAndCombine` 运行一个有限批次，并且仅当全部元素成功后才执行一次终端汇总——与批次共享
同一 deadline、取消生命周期和准入：

```java
BatchCombinedResult<Price, Report> run = ioPar.mapAndCombine(
        ids, this::loadPrice,
        BatchOptions.timeout("prices", Duration.ofSeconds(3)).parallelism(8),
        cpuPar, this::buildReport);
Report report = run.terminalValueOrThrow();
TaskBatchResult<Price> elements = run.batchResult();
```

`terminalValueOrThrow()` 先检查元素：失败的价格以它自己的异常抛出，不会被报成 combine 的
fail-fast 取消；combine 自身失败按同一规则处理。

汇总任务随批次一起准备（Alibaba TransmittableThreadLocal（TTL）捕获与 deadline 绑定都发生在调用线程），但只在全部元素成功后
才向它自己的 Par 恰好提交一次。任一元素失败或 deadline 先到，汇总不会运行，其
`terminalResult()` 记录批次的归因（`ABORTED_BY_FAIL_FAST` / `DEADLINE_EXCEEDED`）；汇总提交被拒则记
`SUBMISSION_REJECTED`。在 `JoinPolicy.AWAIT_ALL` 下元素先全部运行，全部落定且有元素未成功时，汇总以
`ABORTED_BY_FAIL_FAST` 取消。汇总体以 `Combiner<List<@Nullable E>, C>` 接收按输入顺序排列的元素值——因此
可以抛 checked 异常——成功但为 null 的元素以 null 条目出现，元素级可空直接写在签名上。输入必须非空：零元素的汇总没有
fan-out 可合并，与"空组带 combine"一样被拒绝。元素结果、`executionExitConfirmed()` 与
`unexitedExecutions()` 同样覆盖汇总任务代码。

## 执行异构任务组 {#task-group}

声明每个成员的类型化 key、Par 和执行。`runAll()` 消耗草稿、执行一次并返回有类型的终态
结果。声明期不提交、不计算 deadline、不创建 timer/TTL 快照，timeout 从执行边界起算。
草稿仅创建线程可使用；旧阶段、重复执行、外国 Par 和重名均被拒绝。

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
Profile profile = result.terminalValueOrThrow();
```

无 combine 时，`runAll().valuesOrThrow()` 返回按 key 读取的不可变成员快照；空组的
`values.size()` 为零。`groupInheriting(name)` 在执行时继承父
deadline，任务外调用失败。成员/combine 的 TaskOptions 可缩短预算；一个成员超时取消
整组。combine 仅在全部成员成功后执行，有自己的 scope 与 TTL；TPE 拒绝处理器不能让
combine 在提交线程 inline，明确注册的 direct executor 保持支持。

组默认是 `JoinPolicy.FAIL_FAST`：成员失败或直接取消的成员会取消所有未完成成员。当每个成员都必须
运行、不受兄弟影响时（例如停机时逐个停止子系统），在首个成员之前声明
`.joinPolicy(JoinPolicy.AWAIT_ALL)`：失败或被直接取消的成员只结束它自己，`results()` 保存每个成员
自己的结果。此时已声明的 combine 在最后一个成员落定且有成员未成功时以 `ABORTED_BY_FAIL_FAST`
取消。组 deadline、成员 deadline、`cancelOn` 和外层作用域在两种策略下都会取消所有未完成成员。

```java
TaskKey<User> userKey = TaskKey.named("user");
TaskGroupResult<Void> one = global.group("user", Duration.ofSeconds(2))
        .par(userKey, databasePar, () -> loadUser(userId))
        .runAll();
ImmediateResult<User> user = one.resultOf(userKey);
User value = user.valueOrThrow();
```

`resultOf(key)` 返回类型化结果；按名称/声明位置查询成员终态的 `resultOf(name)` 和
`resultAt(index)` 返回 `ImmediateResult<?>`，动态值查询返回 `Object`。
不再保存或检查运行期类型令牌。

也可以用 `TaskKey<T>` 将名称与类型集中声明一次，再按原 key 读取：

```java
TaskKey<User> userKey = TaskKey.named("user");
TaskKey<Account> accountKey = TaskKey.named("account");
TaskKey<Profile> profileKey = TaskKey.named("profile");

TaskGroupResult<Profile> result = global
        .group("profile", Duration.ofSeconds(3))
        .par(userKey, databasePar, () -> loadUser(userId))
        .par(accountKey, httpPar, () -> loadAccount(userId))
        .combineValues(profileKey, httpPar, values -> buildProfile(
                values.valueOf(userKey), values.valueOf(accountKey)))
        .runAll();
ImmediateResult<User> user = result.resultOf(userKey);
Profile profile = result.terminalValueOrThrow();
```

泛型结果用 `TaskKey<List<Order>> orders = TaskKey.named("orders")`。key 按对象身份区分，
同名同类型的新 key 不能读取旧槽位；应复用原对象，常用 key 可保存为 `static final`。
同一个 key 可跨运行复用，结果与执行 ID 逐次隔离。组内成员和终端的名称仍须唯一。
`valueOf(key)` 只读成功成员值，允许 null；未知 key 抛 `IllegalArgumentException`。
`resultOf(key)` 可读成员或终端的成功、失败、取消容器。key 不证明成员已经注册。

`combine` 和 `combineValues` 都接收 `GroupValues`，通过 key 读取成员，不能读取终端自己；它们复用
terminal 的 deadline、TTL、取消、成功门控和拒绝规则。`combineValues` 是把按 key 读取意图写在调用点的
显式拼法。声明和读取共享 `T`，错误的 lambda 体或赋值类型在正常泛型调用中不能编译；不做结果的运行期
类型校验，raw type 和 unchecked cast 造成的类型违规由调用方负责。

`terminalResult()` 为 null 仅表示未声明 combine；成功的 null combine 有容器。
组的 `valuesOrThrow/terminalValueOrThrow/orThrow` 遵循所有聚合结果共用的规则：unchecked 原样抛、
checked 包装为 CompletionException、纯取消抛 CancellationException。combine 失败也
使聚合成员值失败，但单独的成功成员结果仍可读。

`combineValues` 体内，`values` 对非空组始终非 null，但具体成员读取可以为 null。combine 返回
null 也是成功 combine，因此执行可以直接写 `values -> null`。

### 三个及以上成员

三个及以上成员时，优先用保存的 key 配合 `combineValues`：combine 体通过 key 读取每个成员，
嵌套形态不会进入你的代码。

```java
TaskKey<User> userKey = TaskKey.named("user");
TaskKey<Account> accountKey = TaskKey.named("account");
TaskKey<Order> orderKey = TaskKey.named("order");
TaskKey<Profile> profileKey = TaskKey.named("profile");

TaskGroupResult<Profile> result = global
        .group("profile", Duration.ofSeconds(3))
        .par(userKey, databasePar, () -> loadUser(userId))
        .par(accountKey, httpPar, () -> loadAccount(userId))
        .par(orderKey, httpPar, () -> loadOrder(userId))
        .combineValues(profileKey, httpPar, values -> new Profile(
                values.valueOf(userKey),
                values.valueOf(accountKey),
                values.valueOf(orderKey)))
        .runAll();
Profile profile = result.terminalValueOrThrow();
```

公共结果类型不再随成员数递归扩展。`GroupValues` 保留声明顺序和原始 key 身份，增加或调整成员
顺序不会改变声明链的类型：

```java
TaskGroupResult<Profile> result = global
        .group("profile", Duration.ofSeconds(3))
        .par(userKey, databasePar, () -> loadUser(userId))
        .par(accountKey, httpPar, () -> loadAccount(userId))
        .par(orderKey, httpPar, () -> loadOrder(userId))
        .combineValues(profileKey, httpPar, values -> new Profile(
                values.valueOf(userKey),
                values.valueOf(accountKey),
                values.valueOf(orderKey)))
        .runAll();
Profile profile = result.terminalValueOrThrow();
```

key 对象与按位置访问都不方便时，`GroupValues.valueOf(name)` 按成员名读取同一批槽位；它返回动态
`Object`，需要编译期类型安全时应保留声明时的 key。

### 收养已在途的 future {#adopted-futures}

已经在别处运行的工作——异步 HTTP/RPC 客户端、`ListeningExecutorService.submit`、`FluentFuture` 链、
`ClosingFuture.finishToFuture()`——通过 `adopt(key, future)` 加入组。成员结果就是该 future 的结果，并与
`par` 成员共用组 deadline、fail-fast、`cancelOn`、类型化读取与冻结结果。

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

- 从 `runAll()` 起组拥有每个被收养的 future。取消组内未完成成员的任何原因——失败、deadline、`cancelOn`、
  外层作用域——都以 `cancel(true)` 取消它；`runAll()` 准入失败时取消全部被收养的 future（阶段过期或
  线程不符的拒绝不触及它们）。不要自己取消它：那是直接成员取消，在 fail-fast 下会取消整组。每个 future 在一个组里只能收养一次。
- 组通过 source 调用已注册的监听器来观察完成。若先执行的监听器抛出 Error 并阻断后续通知，
  即使 source 已经成功，组仍可能超时，待完成成员记录为 `DEADLINE_EXCEEDED`。
  在 `AWAIT_ALL` 下，先前兄弟成员的失败仍可能成为组的主要结果。
- 由成功 source 完成的成员记录为 `SUCCESS`；由 source 普通失败完成的成员记录为 `FAILED`，
  以 `FailureCause` 保留原异常。若成员已经取消，后续观察到 source 完成仍保留该取消结果。
- 周期调度 future 不代表一次有限操作，禁止收养。静态类型为 `ListenableScheduledFuture` 的调用总是抛出
  `UnsupportedOperationException`；通用 future 重载也会拒绝运行类型为 `RunnableScheduledFuture` 且
  `isPeriodic()` 为 true 的 source，在修改 draft 或取消 source 之前立即抛出。一次性 scheduled 结果仍可通过
  `ListenableFuture` 类型的引用收养。任意包装都可能隐藏周期性，因此把周期 source 转换为 `ListenableFuture`
  后传入并不会使其获得支持：调度器应由应用持有，每个 tick 单独构组。
- 组从不关闭 source 的值，包括组失败时已成功的兄弟值和取消之后才产生的迟到值。资源生命周期由 source 自己的
  管道或读取该值的接收方管理。`executionExitConfirmed()` 只确认所有被收养的 future 已落定，不确认外部机制的
  生产者已退出或异步清理已经完成。忽略取消的 future 在落定前出现在 `unexitedExecutions()` 中。
- 需要在成功、失败或取消时自动关闭的中间资源，应登记到 `ClosingFuture` 管道，再收养 `finishToFuture()`：

  ```java
  ListenableFuture<Profile> profile = ClosingFuture.from(client.get("/profile"))
          .transform((closer, response) -> {
              closer.eventuallyClose(response, closingExecutor);
              return response.readProfile();
          }, executor)
          .finishToFuture();
  ```

  取消被收养的 future 会取消管道并触发其登记资源的关闭。不要再把同一资源交给第二个关闭所有者。
  仅用 `ClosingFuture.from(future)` 不会关闭普通 future 的返回值。
- `adopt(key, producerPar, future)` 声明完成该 future 的注册执行器。组由某个任务代码运行时，这次等待像 `par`
  成员一样进入[执行器等待报告](reference/diagnostics.md#nested-observation)：在 `io` 池上收养由 `io` 池完成的 future 是自环。只在该
  执行器确实完成这个 future 时声明生产者；不声明则不记录等待。因此排在等待者自己身后的
  future 会表现为等待环，组则在 deadline 处以 `TIMEOUT` 结束。

收养成员不运行任何执行：不提交任务，也不回放 TTL 上下文。

<a id="read-task-attribution-from-a-future"></a>

## 即时结果 {#task-future-attribution}

`ImmediateResult<T>` 类似 Either<Throwable,T>，浅不可变，不实现 Future。

这些术语回答不同问题：

| 术语 | 含义 |
|---|---|
| Future 完成 | 传输 Future 已进入终态，可以读取；不表示执行已经退出。 |
| 逻辑终止 | `ImmediateResult.termination()` 冻结成功、失败或取消原因。 |
| 执行退出 | `executionExitConfirmed()` 表示直接任务代码已经退出，或已原子确定不会启动。 |
| 退出观测 | `TaskExitObservation<T>` 在 Future 终态且确认执行退出后发布最终计时和 outcome 遥测。 |
| runtime 静止 | `ParRuntime.awaitQuiescence(...)` 等待已关闭 runtime 的已准入执行排空并退出。 |

因此 Future 完成本身不能授权释放与任务代码共享的资源；释放前使用
`executionExitConfirmed()`，需要最终计时或队列遥测时读取 `TaskExitObservation`。

每个冻结结果还通过 `termination()` 暴露三分支 `TaskTermination<T>`：`SUCCESS`、`FAILED` 和
`CANCELLED`。失败携带区分用户代码失败与提交拒绝的 `FailureCause`；取消携带
`CancellationReason`。终止值不说明任务代码是否运行过：没有成功的任务都按"可能已运行"处理。
副作用要紧的代码自己追踪副作用（例如幂等键或对账），补偿前先确认执行已经退出：整个作用域看
`executionExitConfirmed()`，单个任务看 `completions().get(i)` / `members().get(name)` 是否非 null。

逻辑终止与执行退出分开。取消可以先落定结果，而用户代码仍在响应中断并展开 finally。释放与直接任务
共享的资源前，检查 `executionExitConfirmed()` 和 `unexitedExecutions()`。
终止值由构造保证终态；SUCCESS 允许 null，其他分支保存非 null Throwable。
failure 读异常，valueOrThrow 以 ExecutionException 包装原 cause，包括取消。
读取不等待、不消费中断标志。

`asFuture()` 提供 Guava 适配：已完成、cancel 永远 false、isCancelled 为 false；
未记录成员/combine 失败的取消作为失败值，get 抛 ExecutionException，cause 是取消异常；
组一旦记录了成员或 combine 失败，即使组的终止是取消形状，cause 仍为该存储失败。
手动 `failed(FailureCause)` 与 `cancelled(CancellationReason, failure)` 保留传入异常；
分类是元数据，不转换异常类型。

`fold` 按三个终止分支消费结果；fail-fast 的兄弟读作 `CANCELLED`，不是 `FAILED`：

```java
Price price = batch.results().get(i).fold(
        value -> value,
        failure -> {
            LOGGER.warn("price failed for {}", sku, failure.cause());
            return Price.UNKNOWN;
        },
        reason -> Price.UNKNOWN);
```

第一个处理器接收可能为 null 的成功值；第二个接收 `FailureCause`，其 kind 区分用户代码失败与
提交拒绝，并保留原异常；第三个接收 `CancellationReason`，存储的异常——
经 `failure()` 可读——不一定是 `CancellationException`。三个处理器都必须提供，`fold` 返回被选
处理器的结果。`successful()` 只判断是否为 `SUCCESS`。
两个 get 都立即读并保留中断标志；带 timeout 的 get 校验 TimeUnit，不会超时。
Future 静态签名仍声明受检异常。listener 经消费者指定的 executor 执行，在已完成的业务
scope 及其资源生命周期之外。

### 作用域终止 {#scope-termination}

批次或组的结果还通过 `termination()` 暴露一个作用域级 `ScopeTermination`。
它记录作用域唯一的主结果，而不是成员细节：`SUCCESS` 没有负载；`FAILED`
携带主 `FailureCause`，`failure()` 按原对象返回原始异常；记录路径提供时，`failedTask()` 给出
失败任务名；`CANCELLED` 携带主 `CancellationReason`。每个访问器只在自己的分支上非 null，
`failedTask()` 在失败未记录任务身份时同样为 null，`successful()` 只判断 `SUCCESS`。

成员结果仍保留在各个成员上。作用域终止在作用域结束时由冻结结果推导，与成员完成的先后无关：
已记录的失败优先于任何取消；多个失败时，批次取输入顺序上的第一个，组取声明顺序上的第一个
（先成员，后 combine）。`failedTaskResult()`、`failedTaskName()` 与 `orThrow()` 使用同一选择，
因此总与作用域指向同一个失败。没有失败时，直接取消的成员决定组的终止（`CANCELLED_BY_MEMBER`）；
否则由调用方自己的取消，或已提交的 deadline、父级、fail-fast 状态决定。归因和诊断读作用域，
单个任务的结果读成员结果。

```java
ScopeTermination termination = batch.termination();
if (termination.kind() == ScopeTermination.Kind.FAILED) {
    LOGGER.warn("批次失败于 {}", termination.failedTask(), termination.failure());
} else if (termination.kind() == ScopeTermination.Kind.CANCELLED) {
    LOGGER.info("批次以 {} 结束", termination.cancellationReason().kind());
}
```

## 中断与清理

map/runAll 的结果等待与有界清理不响应中断退出，结束恢复标志。调用线程中断不取消执行。
deadline、fail-fast、祖先 token、worker 中断、Checkpoints 保持有效。
ParRuntime.awaitQuiescence 仍传播 InterruptedException。

库保管调用线程的中断标志，但不解释它：标志不记录是谁、为什么设置的。处理它是调用方的责任：

- `map`/`runAll` 返回后标志仍在，按你自己的线程政策处理，例如
  `Thread.currentThread().isInterrupted()` 为 true 时停止后续工作。
- 已带中断标志的线程照常执行；如果这个中断表示"停止"，请在开始执行之前自行检查。
- 要让外部事件提前结束工作，把它接入[请求取消](#request-cancellation)来源。只中断调用线程，
  工作会继续到完成、fail-fast 或 deadline。

```java
SettableFuture<Void> stop = SettableFuture.create();
outerFuture.addListener(() -> {
    if (outerFuture.isCancelled()) {
        stop.set(null);
    }
}, MoreExecutors.directExecutor());
par.map(ids, this::fetch, BatchOptions.timeout("fetch", timeout).cancelOn(stop));
```

取消中断投递与 runner 退出相互协调：取消中断尚在投递时，任务不会把线程交还 executor，
因此复用同一线程的后继任务不会收到前一任务的迟到取消中断。仅确认执行已结束，
不表示线程交接已经完成。

direct executor/CallerRuns 可能在进入等待前用调用线程执行执行；现有借用线程隔离恢复
执行入口的中断状态，不保证保留 inline 执行期间新收到的外部中断。阻塞或不合作的执行、
executor handoff 可使墙钟耗时超过 deadline。

结果全部终态后，按 closeGrace 等待退出；未配置则使用剩余执行预算，零预算不等待。
以 deadline 结束的运行剩余预算为零，未显式配置 closeGrace 时派生等待为零——要在超时后等待
执行退出，请显式声明 closeGrace。
中断不重置、不跳过预算。每次执行不关闭 executor；Java 无法强制停止任意执行或 close。

executionExitConfirmed 只确认直接 batch 元素、group 成员及 combine 已退出 finally，
或被原子阻止永远不启动；它是返回时冻结的事实，不是轮询。unexitedExecutions 列出未确认
退出的任务，是该事实的可靠诊断来源，不再额外发出 WARN。结果终态不等于资源已经释放。

任务局部资源写在执行内：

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

共享资源须保留到全部使用者退出。嵌套结果要分别确认：子调用预算更短或零 grace 时，
父执行可先退出，子执行仍运行。确认失败则由应用继续持有并安排后续清理；
runtime 关闭且 awaitQuiescence 成功后，全部已接纳执行才确认退出。关闭失败保持 Java
主异常/suppressed 规则；取消先落定后才抛出的异常按任务身份记录日志，不改写取消结果。
执行只是确认取消（经读到取消的 `Checkpoints` 调用退出，或经被内核取消中断唤醒的 JDK 阻塞调用退出）时
记 `DEBUG`；其他迟到失败（包括带 suppressed close 失败的）记 `WARN`。见
[取消之后的日志](reference/cooperative-cancellation.md#logging-after-cancellation)。
库不自动发现或关闭捕获/返回对象，也不管理用户额外启动的线程或外部异步操作。

### 应用停机

停机时有三方各自收尾：runtime 停止接纳新工作并释放自身服务，runtime 等待已接纳执行退出，
应用关闭自己注册的执行器。按这个顺序执行：

```java
runtime.close();                                      // 拒绝新工作；已准入运行排空后释放服务
try {
    runtime.awaitQuiescence(Duration.ofSeconds(30));  // 等待全部已接纳 taskCode 退出
} catch (InterruptedException interrupted) {
    Thread.currentThread().interrupt();               // 恢复标志；停机流程仍需走完
} finally {
    httpExecutor.shutdownNow();                       // 停止应用自己的线程池
    databaseExecutor.shutdown();                      // 池已静止时的优雅变体
}
```

`close()` 幂等，且绝不关闭已注册的执行器，也不等待在途执行。`awaitQuiescence(Duration)` 会同时
等待 future 排空和执行退出，但它必须先 `close()`：不先关闭就只是把超时等满，超时返回 false。非正的超时只做一次
检查、不等待，直接报告当前状态。它可被中断，被中断时恢复标志并继续停机。中断检查先于状态答复，
即使在已经静止的 runtime 上用非正超时调用也一样：已被中断的调用方看到的是 `InterruptedException`，
而不是 `true`。已注册执行器仍归应用，应在静止之后由应用用 `shutdown()`、`shutdownNow()` 或容器
自身的生命周期停止。

`inFlight()` 独立读取两个计数器。两次取样之间可能有新准入开始、旧批次排空，因此即使一直有工作也可能读到零。它统计正在装配批次的准入数和尚未排空的批次——
future 级跟踪，不是仍在用户代码里的执行。运行中被取消的任务会立即结束其 future，
而执行可能仍在回卷，因此 `inFlight()` 可能已经归零而某个执行仍在运行。真正同时等待 future
排空和执行退出的是 `awaitQuiescence`。

当 `awaitQuiescence` 返回 false 时，`ParRuntime.snapshot()` 可以解释原因：把 `closed`、进行中
准入数、未排空批次数和未退出执行信号数（四项）采样成一份诊断记录。各计数独立读取，快照不可线性化
——用于日志诊断，不要据此分支。

组失败时，`TaskGroupResult.failedTaskResult()` 直接返回被记录失败任务的 `ImmediateResult`
——成员或终端 combine 皆可——调用方不必再判断 `failedTaskName()` 是否在 `results()` 里。

## 取消与嵌套批次

嵌套 map/runAll 自动继承取消与最小 deadline。TTL 在准备任务时捕获、worker 上恢复；
普通 ThreadLocal 不传播。执行使用 checkpoint 与有限 IO 超时。没有运行句柄提供
成员直消或异步提交；需同时执行的业务放入同一组。应用自行包装的异步执行有自己的生命周期，
取消外层 future 不能证明内部同步调用已经退出。

### 请求完成时取消执行 {#request-cancellation}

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

请求来源先赢时，作用域记录 `CANCELLED_BY_CALLER`。在取消来源（请求来源、祖先取消、deadline）之间，先提交者决定作用域的归因；
已记录的成员失败仍优先于任何取消，作用域为 `FAILED`。
只有全部准备成功后才注册来源，随后立即 bind 和提交，因此预完成来源能阻止 inline 执行进入用户代码。
空批次与空组不注册来源，照常立即 `SUCCESS`；`mapAndCombine` 仍拒绝空输入。

执行正常到达终态时会确定性地切断监听到执行的连接，但不会完成来源。同一来源跨多次执行复用时，
每次都有独立连接；options 会持有来源本身，因此具有请求寿命。同步返回与有界清理不变。中断是协作
信号，不能证明任意 HTTP/JDBC IO 或用户代码已经停止；仍需有限 IO 超时，并检查执行退出结果。

### 在执行内读取嵌套结果 {#nested-reads}

嵌套的 `map` 或 `runAll` 返回时已经结束：结果是冻结数据，读取从不阻塞，不需要
`asFuture().get()`。批次与组的 `valuesOrThrow()` 都是非受检的，批次执行内的嵌套读取不需要
try/catch：

```java
TaskBatchResult<Report> reports = cpuPar.map(customers, customer -> {
    List<Order> orders = dbPar.map(customer.orderIds(), this::loadOrder, BatchOptions.inheritTimeout("orders"))
            .valuesOrThrow();
    return Report.of(customer, orders);
}, BatchOptions.timeout("reports", Duration.ofSeconds(5)));
```

内层失败原样到达外层元素，内层的 `CancellationException` 也原样穿过，这正是归因正确的前提。
外层作用域先取消该元素时（deadline、fail-fast 或祖先取消），无论执行之后抛什么，元素都按那次
取消归因。外层已提交取消、而元素自己的执行先结束时，取消异常经外层归因（`DEADLINE_EXCEEDED`、
`ABORTED_BY_FAIL_FAST`）。内层批次自己走到的取消（外层仍在运行）使外层元素以用户代码失败结束，
并携带该异常。只有调用方需要额外上下文时才把内层失败包装成业务异常；不要包装
`CancellationException`，否则它会读作用户代码失败。

想保留部分结果而不让元素失败，就逐个读 `results()`：`termination()` 给出每个元素的归类，
`failure()` 携带它的异常，也可以用 `fold` 在一个表达式里处理三个终止分支。执行内的 `runAll` 遵循
同一规则，而组成员执行是 `Callable`，还可以抛受检异常。

## 诊断问题

运行时的诊断能力只观测、不改变行为；完整契约见[诊断与观测](reference/diagnostics.md)：

- [执行器等待报告](reference/diagnostics.md#nested-observation)——记录注册池之间的同步等待，成环时告警。
- [完成观测](reference/diagnostics.md#completion-snapshots)——冻结在批次与组结果中的每任务计时与结果遥测。

## 清理已取消的排队任务

库不再自动 purge 注册的执行器。取消项可能留在物理队列里，直到 worker 取出或执行器所有者主动移除。有界队列里的取消项仍占用容量，可能使后续提交被拒绝。执行前取消仍会释放任务的 Callable 捕获和执行 slot。

```java
ioThreadPool.purge(); // 执行器所有者的维护流程
```

对物理 `ThreadPoolExecutor`，prepared future 就是排队的 RunnableFuture，JDK `purge()` 可以移除这些取消项。自行包装 runnable 的执行器需管理实际排队对象。purge 无法停止忽略中断的任务代码。需要周期清理的应用自行管理维护调度及其关闭；原取消驱动 purger 保存在 `dev/experimental` 分支。

## 通用阻塞队列

`DrainingBlockingQueue` 和 `ResizableBlockingQueue` 不属于本库，它们位于独立的
[blocking-queues](https://github.com/monadrome/blocking-queues) 项目
（`io.github.monadrome:blocking-queues`，包名 `io.github.monadrome.queues`），用法与契约见该项目文档。

## 集成配方 {#integration-recipes}

Par.map 在准入前拒绝 null mapping function，即使输入为空或 null。已带中断标志的调用方
仍得到原 cause 的冻结失败结果并保留标志。checkpoint 提交继承 deadline 时，组与观察到超时
的成员/combine 都报告 TIMEOUT；仅时间经过不会把业务自抛取消异常重新分类。

### 与 MDC（SLF4J）协作

库的上下文传播基于 Alibaba TransmittableThreadLocal：准备任务时捕获，worker 上恢复。MDC 是
普通 ThreadLocal，既不跨池传播，也不会被库自动捕获。用一个 TTL 持有诊断 Map，在执行入口
写入 MDC、在 finally 恢复原值。与其在每个调用点重写保存/恢复样板，不如把下面的应用侧助手
复制一份：

```java
import com.alibaba.ttl.TransmittableThreadLocal;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.MDC;

/** 用 TTL 携带本次调用的诊断字段，并在每个 taskCode 内桥接进 MDC。 */
public final class MdcBridge {
    private static final TransmittableThreadLocal<Map<String, String>> FIELDS =
            new TransmittableThreadLocal<>();

    private MdcBridge() {}

    /** 在提交外围声明本次调用的字段；结束后恢复原字段。 */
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

    /** 在 MDC 已桥接的前提下运行一个 taskCode；退出时恢复 MDC。 */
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

提交用 `withFields` 包裹，执行用 `inExecution` 包裹：

```java
TaskBatchResult<Account> batch = MdcBridge.withFields(
        Collections.singletonMap("traceId", traceId),
        () -> httpPar.map(accountIds, id -> MdcBridge.inExecution(() -> fetchAccount(id)),
                BatchOptions.timeout("accounts", Duration.ofSeconds(3))));
```

如果字段本来就存放在应用自己设置的 TTL 里（例如在本库介入之前的过滤器中），捕获是自动的，
执行内只需要 `inExecution`。

这只覆盖经本库管理的任务：库在每次任务前后自行做 TTL 捕获与恢复，因此这些执行无需 TTL agent；
同一线程池上绕过本库直接投递的代码仍需自行包装 TTL。保存并恢复两者的原值，才能在
direct/CallerRuns 或嵌套调用时保留外层上下文。

### 让直接回调携带上下文

Guava 的 `MoreExecutors.directExecutor()` 会在 future 完成线程上执行 listener，不会保存注册线程的 TTL。
通用的 `ContextExecutors.directContextExecutor()` 在每次 `execute` 调用点捕获当前上下文，适合同一个 executor
被不同调用方复用：

```java
Executor activeContextExecutor = ContextExecutors.directContextExecutor();
activeContextExecutor.execute(callback);
```

它每次 command 执行前 capture 当前 TTL，再 replay、inline 执行并 restore 调用线程原有的绑定。executor
本身不持有创建线程的上下文；配置的 copier 也会每次 command 执行一次。Capture、Replay、Restore（CRR）
恢复的是绑定关系，不保证
绑定值深拷贝。使用浅 copier 时，`Map`、`List` 或上下文对象的内部值仍可能共享；需要隔离时应使用不可变、
写时复制或明确的深拷贝值。

不要用 TTL 自带的 `TtlExecutors.getTtlExecutor(MoreExecutors.directExecutor())` 代替它：加载 TTL Java agent
时，该调用原样返回 direct executor，回调对 TTL 的修改（包括 `remove()`）会在回调结束后留在调用线程上，
配置的 copier 也不会运行。

如果 listener 属于注册者，而不是完成线程，使用专门保存注册上下文的 executor：

```java
Executor listenerExecutor = ContextExecutors.registrationContextExecutor();
future.addListener(listener, listenerExecutor);
```

`registrationContextExecutor()` 在创建时 capture 一次，之后每次 inline 执行前 replay 这份固定快照，
执行结束后恢复完成线程原有的绑定。每个请求上下文应创建独立实例，同一请求的多个 listener 可以复用。
不要把它做成持有请求状态的全局单例。

两者的区别是上下文归属：`directContextExecutor()` 属于每次 `execute` 调用，
`registrationContextExecutor()` 属于创建或注册动作。注册时上下文需要保留时，不能用前者替代后者。

### 与 OpenTelemetry 协作

在本次调用线程上捕获完整 OTel `Context`，然后在每个执行内将它设为当前上下文。
捕获值包含父 span、baggage 与自定义 context key：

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

应用自己提供 OTel API，库没有 OTel 运行时依赖。关闭 `Scope` 才会在该执行线程上恢复原
context；`span.end()` 只结束执行的 span，不恢复 context。嵌套调用应在外层执行的 Scope
仍生效时重新捕获 `Context.current()`，不要复用请求根的旧快照。仅设置 span 父级不会让
baggage 或自定义 key 成为当前值。

包装器只为实际进入它的执行建 span。取消或同步返回可能早于忽略中断的执行退出，
因此不能据此提前结束该执行的 span。库不自动建任务 span，也不承诺传播任意 ThreadLocal。
OTel Java agent 可能为支持的 executor 和配置提供传播；仅仅挂了 agent，不能保证所有补窗、
汇总或自定义 executor 路径都得到正确上下文。

### 客户端超时

库的 deadline 是协作式的：它中断 worker，但无法终止阻塞在 socket 读上的线程。因此执行内的
每次 HTTP/DB 调用都必须自带 connect/read 超时：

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
},
        BatchOptions.timeout("fetch", Duration.ofSeconds(5)));
```

批 deadline 对整批请求取消。HttpURLConnection 的 connect/read 超时分别约束对应的等待，
read timeout 不是读取整个响应的总 deadline。忽略中断的执行或资源 close 仍可能超过有界清理预算。

### 指标回调

在调用侧用冻结快照聚合上报：batch 读 `completions()`（输入顺序的 List，元素为 null 表示未确认
发布），group 读 `members()`（按成员名）。

```java
TaskBatchResult<Account> batch = httpPar.map(accountIds, this::fetchAccount,
        BatchOptions.timeout("accounts", Duration.ofSeconds(3)));
for (TaskExitObservation<Account> completion : batch.completions()) {
    if (completion == null) continue;         // 返回前未确认发布
    metrics.record(
            completion.taskName(),
            completion.successful() ? "ok" : "failed",
            completion.termination(),
            completion.waitTime(),
            completion.executionTime());
}
```

group 用 `members()` 的 `(name, completion)` 逐项上报；`terminal()` 是 combine 的快照。时间与
outcome 来自同一次冻结，调用返回后不会再变。

不要把 `waitTime()` 当作执行器排队时间上报。它从库准备任务的时刻算到开始执行，因此还包含批次元素
等待 `parallelism` 窗口空位的时间，以及 combine 等待被合并任务完成的时间。线程池队列深度请用执行器指标。

### 与 Guava / CompletableFuture 互操作

`ImmediateResult.asFuture()` 返回只读 `ListenableFuture`：已完成，`cancel(...)` 恒为 false，
未记录成员/combine 失败的取消表现为带取消异常 cause 的失败。可用 `Futures.addCallback`/`Futures.transform`
组合：

```java
ListenableFuture<Account> account = batch.results().get(0).asFuture();
Futures.addCallback(account, new FutureCallback<Account>() {
    @Override public void onSuccess(Account value) { cache.put(value); }
    @Override public void onFailure(Throwable failure) { log.warn("load failed", failure); }
}, executor);

ListenableFuture<String> label = Futures.transform(account, Account::displayName, executor);
```

需要在应用边界暴露 `CompletableFuture` 时，用 listener 桥接：

```java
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
