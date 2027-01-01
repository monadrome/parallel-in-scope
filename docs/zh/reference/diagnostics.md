# 诊断与观测

依赖报告和任务观测不影响调度、取消、截止时间或结果。

## 注册 ThreadPoolExecutor <a id="executor-registration"></a>

启动时[注册物理线程池](../user-guide.md#build-the-execution-topology)，让运行时检查拒绝策略。接受的任务必须恰好执行一次。静默丢弃会让调用方一直等不到结果。

| `ThreadPoolExecutor` 策略 | 影响 |
|---|---|
| `DiscardPolicy` 或 `DiscardOldestPolicy` | `build()` 拒绝使用这些可见策略的池。 |
| `AbortPolicy` | 线程池拒绝提交时会抛出异常。检查任务结果中是否有 `SUBMISSION_REJECTED`。 |
| `CallerRunsPolicy` | 饱和时由提交线程内联执行普通任务。关闭后会静默丢弃任务，请等任务完成后再关闭线程池。 |

如果运行时能识别该线程池，而线程池在提交过程中试图让提交线程执行汇总任务，
框架会阻止汇总函数运行。若这次拒绝先确定了 future 的结果，任务为 `FAILED`，
原因为 `SUBMISSION_REJECTED`。若取消先确定了结果，任务仍为 `CANCELLED`，
并保留原来的取消原因。显式注册的直接执行器可以内联执行汇总任务。

`newSingleThreadExecutor` 和 Guava `listeningDecorator` 会隐藏拒绝策略。包装器若遮蔽了底层线程池，汇总任务就可能内联执行。TTL 包装器允许检查，但会重复捕获上下文并触发警告。需要可检查的单线程池时可直接构造。

```java
ExecutorService reportPool = new ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
```

达到 `corePoolSize` 后，线程池先尝试入队，再尝试扩容。即使 `maximumPoolSize` 很大，子任务也可能排在等待它的父任务后面。`SynchronousQueue` 不缓存任务，交接失败时尝试扩容或触发拒绝策略。

## 观测嵌套工作 <a id="nested-observation"></a>

以下依赖查询需要开发版 `0.7.0-SNAPSHOT`。

用独立的 `ParRuntime` 检查单个请求。下面的测试检查在应用的 `ioPool` 上运行的任务
是否又选择了同一个执行器。

```java
ParId io = ParId.of("io");
try (ParRuntime runtime = ParRuntime.builder().register(io, ioPool).build()) {
    service.handleRequest(runtime);
    assertThat(runtime.executorDependencyReport().dependencies())
            .noneMatch(edge -> edge.from().contains(io) && edge.to().contains(io));
}
```

嵌套调用 `runAll()` 或 `raceK(k)` 时，运行时在准入时记录依赖。
每条边从调用任务绑定的执行器指向选定的执行器，包括汇总任务和收养的 future 声明的生产方。
顶层调用、成员向汇总任务传递数据都不产生边。先后执行的请求也可能形成环。
看到环时要排查线程饥饿风险，不能据此断定任务已经阻塞。

- `dependencies()` 列出所有去重后的有向边。`from()` 和 `to()` 分别包含相应执行器对象
  注册的全部 id。包装器和底层执行器是两个对象。
- `cyclicComponents()` 列出有环强连通分量，包括自环。用 `members()` 查看成员，
  用 `cycle()` 查看一个代表性的环。大分量中的自环等其他边仍可在 `dependencies()` 中查看。
- 快照跨请求累积，运行时关闭后仍可读取。保存快照只保留标签，不会持有执行器。
  运行时不会在成环时告警，需要主动读取报告。

例如，A 上的任务选择 B 执行批次，选择 A 汇总。即使批次失败、汇总从未提交，
报告里也有 A → B 和 A → A。任务还可能在调用线程上执行或被拒绝。判断是否发生饥饿，
要结合[执行器策略](#executor-registration)和实际完成进度。直接提交、锁、未注册的端点
和没有声明生产方的外部 future 都不在图中。

## 完成观测 <a id="completion-snapshots"></a>

| 冻结结果 | 可用的 `TaskExitObservation` 快照 |
|---|---|
| 批次 `completions()` | 按输入顺序排列。null 表示退出或发布未确认 |
| 组 `members()` | 按名称索引，未确认的成员缺席 |
| 组 `terminal()` | 汇总快照。未声明汇总或尚未确认时为 null |

冻结后不再补发快照。`terminationKindCounts()` 和 `reportString()` 仍统计所有终态结果。
快照含身份、提交和起止时间、耗时及实际成功值（可为 null）。未开始的任务起止时间和耗时均为零。

用 `termination()` 或 `successful()` 判断结局。成功时 `failure()` 为 null。
用户代码失败可保留原异常，包括 `InterruptedException` 和 `CancellationException`。
取消通常携带说明原因的 `LeanCancellationException`。

## 库的日志 <a id="library-logging"></a>

每个运行时一次只处理一条异步诊断日志，包括注册警告、依赖记录错误和清理超时警告。
处理期间到达的其他诊断日志会被丢弃，避免阻塞的日志后端占用执行超时取消的线程。
运行时停机无需等待日志处理完成。

运行时在构建时尝试启动一个专门处理诊断日志的线程。若线程启动失败，运行时将丢弃后续的异步诊断日志。
提交日志时不会复制请求的线程局部变量。停机前已接收的记录可能在停机后才处理完。

[内部线程工厂](../user-guide.md#build-the-execution-topology)默认创建守护线程。
该线程可能继承构建时的 TTL 和其他可继承的线程局部变量。请在处理请求前构建运行时。
后续记录会复用这个线程，自定义日志处理器应在返回前恢复自己修改的线程局部变量。

在提交任务、取消、发布结果、清理和停机期间，失败日志只记录操作信息和异常类名。
这样，即使应用持有异常对象的锁，框架也能报告这次失败。需要异常消息或堆栈时，请在自己的代码中记录。
日志处理器可能运行在取消任务或完成任务的线程上，请让它尽快返回。

任务 Future、结果值视图和观测视图同步通知监听器时，`FailurePreservingFuture` 会记录抛出的 `Exception`，包括执行器拒绝提交的异常。
`ParRuntime` 会记录动作线程池执行超时任务时抛出的受检异常。默认线程工厂还会用这个日志类别记录定时线程、动作线程和备用线程的未捕获异常。
自定义 `serviceThreadFactory` 时，由工厂所创建线程的未捕获异常处理器决定如何报告。应用提供的信号和执行器自行处理各自的异常。

库只依赖 `org.slf4j:slf4j-api`。应用选择与 API 同一版本线（1.7 或 2.x）的 provider，
例如 Logback、Log4j2 的 SLF4J 绑定或 `slf4j-simple`。缺少 provider 或 2.x 配上 1.7 的绑定时，
可能只能在标准错误看到启动告警。

配置日志前缀 `io.github.monadrome.parallelinscope`。使用 JUL 时，`org.slf4j:slf4j-jdk14`
将 `ERROR`、`WARN`、`DEBUG` 分别映射到 `SEVERE`、`WARNING`、`FINE`。
取消相关级别见[迟到的异常](cooperative-cancellation.md#logging-after-cancellation)。
后端失败可能丢失日志，不会改变结果或清理行为。
