# 诊断与观测

运行时提供一项诊断，即执行器等待报告，以及冻结在结果中的每任务遥测。两者只观测，从不改变准入、排队、拒绝、取消、deadline 或结果。

## 观测嵌套工作 {#nested-observation}

每个 `ParRuntime` 都常开地记录其注册的执行器之间「谁同步等待谁」，不需要作用域。任务代码里调用 `map`、`mapAndCombine`、`raceK` 或 `runAll` 时，它等待自己准入的每一个单元；被等待的单元运行在饥饿型池上时，就记一条从任务代码所在池到那个池的等待。汇总只消费输入，不增加自己的等待；顶层调用没有等待方。记录下来的等待第一次形成环（包括池等待自己）时，运行时在自有线程上（从不在提交线程上）打一条 JUL `WARNING`。

任何时候都可以读取当前状态，例如在测试末尾：

```java
ParRuntime runtime = ParRuntime.builder().register(ParId.of("io"), ioPool).build();
service.handleRequest();
assertThat(runtime.executorWaitReport().cyclicComponents()).isEmpty();
```

`cyclicComponents()` 列出每个有环强连通分量：`members()` 和一个按等待顺序排列的具体 `cycle()`。分量的 `toString()` 只打印计数（成员数、环边数、见证数），日志不会展开配置的标签；每条等待首次观测到的任务单元对留在库内部。每个执行器以其全部注册 `ParId` 的集合表示——两个 id 指向同一个池就是同一个执行器，单凭名称永远构不成环。

报告在运行时的整个生命周期内累积，因此是结构性风险信号，不是死锁证明：一个环可能由从未重叠的不同请求的等待组成——两个请求在两个有界池上互相饿死正是这种形状——而留有余量的池也可能永远不会饿死。报告为空不说明未声明生产者 `Par` 的外部 future、直接提交给执行器的任务、锁、看不透或未注册的执行器以及其他运行时的情况。等待记在单元提交到的执行器上；`CallerRunsPolicy` 内联执行任务代码时，被阻塞的线程可能属于另一个池。告警是尽力而为的——失败的日志 handler 可能让它丢失——报告则始终可读。需要对某段代码单独下结论时，让它跑在一个专用的 `ParRuntime` 上。

直接提交给池的工作（例如 `pool.execute(handler)`）不会记录等待，本报告看不到它。这类池请用监控体系的执行器指标观察（池大小、活跃 worker、队列深度、完成任务数）：池满、队列增长且完成数不前进，就是需要告警的症状。

## 完成观测 {#completion-snapshots}

Batch.completions 是输入顺序的最终 TaskExitObservation 列表；null 表示返回前未确认发布。
Group.members 按名称包含可用最终快照，terminal 是可用 combine 快照或 null。
快照含身份、submit/start/end、耗时、termination、failure、真实成功值；未启动任务的
start/end 为零。不完整项在冻结结果中始终缺失，不返回 pending 业务 future。
批次与组的 terminationKindCounts/reportString 仍统计所有终态成员。

`failure()` 承载的是细节而非结论。成功任务一定返回 null。非成功的终止都可带 throwable：
用户代码失败记录执行自己抛出的异常——包括执行主动抛出的 InterruptedException 或
CancellationException；`DEADLINE_EXCEEDED`、`ABORTED_BY_FAIL_FAST` 等取消归类的结束通常记录一个
以原因命名的 `LeanCancellationException`。判定任务归类要用 `successful()` 或 `termination()`。

## 库的日志 {#library-logging}

库通过 JDK 自带的 `java.util.logging`（JUL）打日志，不向你的 classpath 引入任何日志框架。每个类以自己的全限定名作为 logger 名，因此所有 logger 名都以 `io.github.monadrome.parallelinscope` 开头；对这个前缀设置级别，即可路由、过滤或屏蔽库的全部日志。日志只使用 `SEVERE`、`WARNING`、`FINE` 三个级别。`FINE` 标记预期内的结果，例如由取消引起的异常（见[取消之后的日志](cooperative-cancellation.md#logging-after-cancellation)）。部分日志（例如执行器等待告警）在运行时自有线程上写出，而不是在引发它的线程上。

不做任何配置时，JUL 的控制台 handler 把 `WARNING` 和 `SEVERE` 打到标准错误，丢弃 `FINE`。日志是尽力而为的：失败的 handler 永远不会改变任务结果、取消或清理，但可能让这条日志丢失。需要依赖的事实请从报告和观测中读取，不要从日志行中读取。

### 把日志接入 SLF4J、Logback 或 Log4j2 {#logging-bridge}

库不安装任何桥接，也从不重新配置 JUL。Spring Boot 的默认 Logback 配置已经桥接 JUL 并同步其级别，库的日志无需额外步骤即遵循你的 Logback 配置。其他应用在启动时自行安装桥接。

**SLF4J + Logback。** 引入与 `slf4j-api` 同版本的 `org.slf4j:jul-to-slf4j`，安装一次桥接，并注册 Logback 的级别传播器：

```java
SLF4JBridgeHandler.removeHandlersForRootLogger();
SLF4JBridgeHandler.install();
```

```xml
<configuration>
  <contextListener class="ch.qos.logback.classic.jul.LevelChangePropagator">
    <resetJUL>true</resetJUL>
  </contextListener>
  <logger name="io.github.monadrome.parallelinscope" level="WARN"/>
  <!-- appenders 与 root logger -->
</configuration>
```

JUL 在桥接看到日志之前先按自己的级别过滤。它的 root 级别是 `INFO`，因此没有传播器时，即使把库的 Logback logger 设为 `DEBUG`，`FINE` 日志也到不了 Logback。传播器把每个 Logback 级别同步到 JUL，JUL 就只构造 Logback 会保留的日志。改为把 JUL root 级别调到 `ALL` 也能送达 `FINE`，但 JUL 会为所有使用 JUL 的库里每一次被禁用的调用都构造一条记录。桥接把 `SEVERE` 映射为 `ERROR`，`WARNING` 映射为 `WARN`，`FINE` 映射为 `DEBUG`。

**Log4j2。** 引入 `org.apache.logging.log4j:log4j-jul`，并以 `-Djava.util.logging.manager=org.apache.logging.log4j.jul.LogManager` 启动 JVM。JUL 在第一次被使用时读取这个属性，所以要在命令行上设置，不要在代码里设置。之后 Log4j 接管所有 JUL logger，你的 Log4j 级别直接作用于库的日志。
