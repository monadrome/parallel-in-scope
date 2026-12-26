**中文** | [**English**](README.en.md)

# 把并发调用接入 Java 服务

[报价服务](src/main/java/integrations/app/QuoteService.java)并行查询价格与库存。
可用 0.7.0 开发版 API 运行整个示例，也可直接查看适配代码。[第三方依赖](pom.xml)只在本示例中使用。

| 需求 | 入口 |
|---|---|
| 统计作用域与任务结果 | [ParRuntimeMetrics](../micrometer/src/main/java/io/github/monadrome/parallelinscope/micrometer/ParRuntimeMetrics.java) |
| 重试下游调用并排除取消 | [ResilientCall](src/main/java/integrations/resilience4j/ResilientCall.java) |
| 对单次请求限流 | [SentinelGuard](src/main/java/integrations/sentinel/SentinelGuard.java) |
| 在线程池之前关闭运行时 | [ParRuntimeLifecycle](src/main/java/integrations/spring/ParRuntimeLifecycle.java) |

## 构建与运行

```bash
mvn install -DskipTests -Dmaven.javadoc.skip=true   # 仓库根目录，JDK 25
mvn -f micrometer/pom.xml clean install
cd integrations
mvn test
mvn exec:java                                        # integrations.app.QuoteApplication
```

`QuoteApplication` 先对健康的模拟服务报价 12 个 SKU，然后让定价服务宕机：熔断器打开前报价失败，
打开后定价降级为“不可用”。

## 中止缓慢的 HTTP 响应 <a id="http-abort"></a>

完成上面的两次安装后，在本目录运行 `mvn -Dtest=HttpCancellationTest test`。
[HttpCancellationTest](src/test/java/integrations/http/HttpCancellationTest.java)
启动本地回环服务器，暂不发送最后一个字节。客户端在连接前用 `Checkpoints.onCancellation`
注册关闭套接字的动作。收到第一个字节后，另一个任务会等到在工作线程的调用栈上看到
`InputStreamReader.read`，再触发失败或赢得竞速。运行测试的 JVM 需要提供这个栈帧。
客户端本身无需检查调用栈。
两个测试分别检查取消原因、中止回调、读取失败以及执行已退出。

客户端在连接前、读取响应头前和收到正文的第一个字节后读取剩余预算。
套接字超时设为零会无限等待，所以不足一毫秒时直接放弃调用。
每次读取沿用最近设置的超时。缓慢的响应头可能需要多次读取，作用域的截止时间可能先到并触发取消。
如果客户端较短的读取超时先到，任务组将报告应用失败。
竞速成功时清理仍未结束的示例见 [HTTP 指标测试](../e2e/README.md)。

## 用 Micrometer 统计返回结果

使用 `QuoteConfiguration` 时，请由应用提供一个 `MeterRegistry` Bean。
示例输出 Spring 管理的 `SimpleMeterRegistry` 中的非零指标。
运行时启用 `recordStats("quotes", "quote")`，配置类只需执行一次
`new ParRuntimeMetrics(runtime).withReasons().bindTo(registry)`。业务代码无需手动记录。

一次成功的 `quotes` 批次查询五个 SKU，包含五个元素。五个 `quote` 任务组另有十个成员和五次合并。
统计请求量时只选外层操作。示例按具体原因区分。省略 `withReasons()` 时，失败和取消分别汇总，原因标签均为 `reason=all`。
在运行时构建器上启用 `recordTimings()` 可统计作用域、清理、等待和执行耗时。
可通过 `pis.task.pre.submission.duration` 和 `pis.task.dispatch.duration` 比较调用执行器前后的等待耗时。
每个计数器都有 `runtime`、`operation` 和 `kind` 标签。

| 计数器 | 每次记录的增量 | 额外标签 |
|---|---|---|
| `pis.scope.results` | 作用域的最终判定一次 | `outcome`、`reason`、`exit` |
| `pis.task.results` | 每个元素、候选、成员及已声明的合并各一次 | `outcome`、`reason`、`role` |
| `pis.scope.size` | 每个作用域按逻辑任务数计入一个区间，包含已声明的合并 | `range` |
| `pis.execution.exit.unconfirmed` | 返回时尚未确认退出的直接执行数之和 | 无 |

类型为 `batch`、`combined_batch`、`race`、`group`，角色为 `element`、`candidate`、`member`、`combine`。
退出状态为 `confirmed` 或 `unconfirmed`。结果和失败、取消原因取冻结结果中类别的小写形式，成功原因用
`none`。竞速可以成功，同时有失败的候选和因 `quorum_reached` 取消的候选。被跳过的合并也算一次。
一次提交被拒可能产生多个 `submission_rejected` 结果。缺失计时快照不影响结果统计。
退出数只反映返回时的状态，包含尚未完成的接管来源。

[本地指标适配器](../micrometer/README.md)说明了如何绑定多个运行时，以及如何区分返回时的累计计数和当前运行状态。

## 在任务体内装饰下游调用

Resilience4j 和 Sentinel 的单次调用状态都绑定在调用线程上。许可要在任务体内、工作线程上、围绕一次下游调用获取。
在调用方围绕 `runAll()` 获取的许可会把整个扇出算成一次调用，并在错误的线程上释放。

```java
TaskBatchResult<Long> prices = downstreamPar.batch("prices", Duration.ofSeconds(2))
        .parallelism(8)
        .map(skus, sku -> ResilientCall.call(breaker, retry, () -> pricing.priceCents(sku), open -> UNAVAILABLE))
        .runAll();
```

并发与超时仍由本库负责：`parallelism` 限制一次扇出，批次或任务组的截止时间限制整个调用。样例不使用
Resilience4j 的 `TimeLimiter` 和 `ThreadPoolBulkhead`，因为两者都会把调用移到作用域之外的线程，取消信号到不了那里。

## 取消不是下游故障

fail-fast、截止时间、`cancelOn` 会中断运行中的任务体，任务体随后以取消形态的异常结束。熔断器或 Sentinel
若把它们计为失败，一个元素失败就会让整个下游熔断。`Cancellations.causedByCancellation` 识别这类失败：作用域已取消或超时、
中断标志已置位，或异常链中含 `CancellationException`、`InterruptedException`、`ClosedByInterruptException`、
非超时的 `InterruptedIOException`。`SocketTimeoutException` 仍算下游故障。

## Resilience4j：`integrations.resilience4j.ResilientCall`

- `circuitBreakerConfig()` 忽略由取消导致的失败，许可被释放但不记录结果。`ResilientCallTest` 对比了两种配置：
  四个元素中一个失败、三个被 fail-fast 取消时，本配置熔断器保持 CLOSED、只记录 1 次失败；默认配置记录 4 次并打开。
- `retryConfig()` 不重试取消，也不重试 `CallNotPermittedException`。再次调用 `retryOnException` 会覆盖该谓词，
  自定义谓词请与 `ResilientCall.retryable` 组合。
- 每次尝试先调用 `Checkpoints.checkpoint()`：退避期间请求被非中断式取消后，不会再发起下一次尝试。
- Resilience4j 1.7 用 `Thread.sleep` 做重试退避，退避被中断时会**以未声明的 `InterruptedException` 抛出，且中断标志已被清除**。
  `call` 恢复中断标志，并把它转换为以原异常为 cause 的 `CancellationException`。因此退避期间到达截止时间，
  元素会在截止时间内以 `CANCELLED`（`DEADLINE_EXCEEDED`）结束，而不是等退避结束。
- 熔断器打开时返回降级值，该元素以降级值成功。其他失败在重试耗尽后照常让元素失败，并触发批次的 fail-fast。

## Sentinel：`integrations.sentinel.SentinelGuard`

- `call(resource, downstream, whenBlocked)` 在同一个任务体内 `SphU.entry` 并 `exit`。`BlockException` 降级为兜底值。
- 业务异常通过 `Tracer.traceEntry` 上报，取消不上报。fail-fast 取消的兄弟任务因此不会触发按异常比例或异常数的降级规则。
- Sentinel 的 Context 是普通 `ThreadLocal`，本库不传播它。工作线程上按来源（`limitApp`）的规则看到的是空来源。
  `callWithOrigin(context, origin, ...)` 接收在请求线程上取得的来源，并在任务体内进入、退出 Context，不会残留在池化线程上。
  线程上已有 Context 时（例如任务体在调用方线程上内联执行），保留原有 Context。
- 线程数（THREAD）规则是“先检查后累加”，首批入口并发时可能放行超过阈值，应视为近似并发上限。
- `SentinelFlowRules` 把流控规则 Bean 加载到 JVM 全局的 `FlowRuleManager`，关闭时清空。生产环境应改用动态规则数据源。

## Spring：`integrations.spring`

- `ParallelInScopeConfiguration` 注册物理 `ThreadPoolExecutor` Bean。示例直接把任务交给这些线程池，
  因此任务不会经过 Spring 的 `TaskDecorator`。会等待的任务体（`quotes` 入口）和被等待的工作
  （`downstream` 入口）使用不同线程池。
  [QuoteServiceTest](src/test/java/integrations/app/QuoteServiceTest.java) 要求观测到的依赖只有
  `quotes → downstream`。只检查环会漏掉意外调用第三个线程池的情况。
  报告会累积多次请求选择的执行器，测试时应新建运行时并覆盖关心的调用路径。单条依赖无法证明线程发生了阻塞。
- 关闭顺序：`ParRuntimeLifecycle`（`SmartLifecycle`，phase 为 `DEFAULT_PHASE - 4096`）在 stop 阶段关闭运行时并
  `awaitQuiescence`，此时 Spring 还没有销毁任何 Bean，任务体结束前仍可使用客户端和线程池。之后线程池 Bean 通过 `destroyMethod`
  关闭。Boot 的 Web 服务器优雅关闭更早停止，请求会先停止进入。
- 配置使用 `proxyBeanMethods = false` 和普通 `@Bean` 方法，Boot 应用可直接导入。项目刻意不提供 starter，见
  [Spring 的接入取舍](../docs/zh/design/idea-graveyard.md#spring-wiring)。

## 组合服务：`integrations.app.QuoteService`

`quote(caller, sku)` 运行一个任务组：价格和库存在 `downstream` 上并行，combine 组装 `Quote`。定价经过重试和熔断，
库存经过 Sentinel。`quoteAll` 在 `quotes` 上为每个 SKU 扇出一个任务组，批次截止时间会限制每个嵌套任务组的截止时间。

```java
return runtime.group("quote", QUOTE_TIMEOUT)
        .par(PRICE, downstream, () -> price(sku))
        .par(STOCK, downstream, () -> stock(caller, sku))
        .combineValues(QUOTE, downstream, values -> new Quote(sku, values.valueOf(PRICE), values.valueOf(STOCK)))
        .runAll()
        .terminalValueOrThrow();
```
