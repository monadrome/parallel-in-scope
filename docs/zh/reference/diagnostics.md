# 诊断与观测

等待报告和任务观测不影响调度、取消、截止时间或结果。

## 观测嵌套工作 <a id="nested-observation"></a>

测试单个请求时给它独立的 `ParRuntime`。`ioPool` 仍由应用管理。

```java
try (ParRuntime runtime = ParRuntime.builder().register(ParId.of("io"), ioPool).build()) {
    service.handleRequest(runtime);
    assertThat(runtime.executorWaitReport().cyclicComponents()).isEmpty();
}
```

嵌套调用 `map`、`mapAndCombine`、`raceK` 或 `runAll` 时，运行时记录从调用方所在池
到每个被等待的[易饥饿线程池](executor-registration.md)的等待。顶层调用和汇总的数据依赖不增加等待。

- `cyclicComponents()` 列出所有有环强连通分量，包括自环。用 `members()` 查看成员，
  用 `cycle()` 查看按等待顺序排列的一个环。同一执行器的多个别名算一个节点。
  `toString()` 只显示计数，首次观察到等待的任务对留在库内。
- 等待在运行时生命周期内跨请求累积。环提示死锁风险，构成环的等待未必同时发生，池里也可能还有空闲线程。
  新出现的有环分量各触发一次异步 `WARN`，日志丢失仍可查报告。
- 即使 `CallerRunsPolicy` 借用其他线程，等待也记在任务指定的池上。
  图看不到锁、其他运行时、未注册或结构不可见的池、未声明生产者的外部 future 和直接提交的任务。
  对于直接提交，监控池大小、活跃线程数、队列深度和完成数。池满、队列增长且完成数不动时告警。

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

库只依赖 `org.slf4j:slf4j-api`。应用选择与 API 同一版本线（1.7 或 2.x）的 provider，
例如 Logback、Log4j2 的 SLF4J 绑定或 `slf4j-simple`。缺少 provider 或 2.x 配上 1.7 的绑定时，
可能只能在标准错误看到启动告警。

配置日志前缀 `io.github.monadrome.parallelinscope`。使用 JUL 时，`org.slf4j:slf4j-jdk14`
将 `ERROR`、`WARN`、`DEBUG` 分别映射到 `SEVERE`、`WARNING`、`FINE`。
取消相关级别见[迟到的异常](cooperative-cancellation.md#logging-after-cancellation)。
后端失败可能丢失日志，不会改变结果或清理行为。
