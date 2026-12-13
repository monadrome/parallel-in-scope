# 批次监控

`Par.map` 返回时，每个输入都有结果，但被取消的任务可能仍在执行 `finally`。
因此统计成功率和延迟要用不同的数据。

```java
TaskBatchResult<Order> batch = par.map(orderIds, orderService::query,
        BatchOptions.timeout("order-query", Duration.ofSeconds(3)).parallelism(5));
```

## G1. 统计耗时 <a id="timings"></a>

在映射函数内部计时会遗漏任务开始前的等待。`completions()` 按输入顺序给出可用的退出快照，
可以在调用线程读取，也可交给应用自己的监控执行器。

```java
callbackExecutor.execute(() -> {
    for (TaskExitObservation<Order> event : batch.completions()) {
        if (event == null) continue;
        metrics.record(event.taskName(), event.termination(),
                event.waitTime(), event.executionTime());
    }
});
```

- `waitTime()` 从准备任务到开始执行，含等待窗口空位的时间。队列深度看执行器指标。
  `totalTime()` 包含等待和执行时间，三者均为 `Duration`。
- 用 `unitId()`、`taskName()` 和 `taskIndex()` 定位单项。`successful()` 为 true 时，
  `result()` 是实际返回值，`failure()` 为 null。失败和取消都可能携带异常，用 `termination()` 区分。
- 从未启动的任务起止时间为零。null 表示返回前未确认快照发布，以后也不会补写。
  不要把它计作零耗时。未确认退出的任务见 `unexitedExecutions()`。

[G1 测试](../../../src/test/java/demo/article/G1_CompletionFutureMonitoringTest.java)
演示业务函数内埋点和返回后异步收集快照的差别。

## G2. 统计全部结果 <a id="counts"></a>

```java
Map<TaskTermination.Kind, Integer> counts = batch.terminationKindCounts();
Optional<ImmediateResult<Order>> first = batch.failedTaskResult();
System.out.println(batch.reportString());
```

计数涵盖所有输入，即使缺少退出观测也一样。`first` 按输入顺序选择首个 `FAILED`，
仅超时或取消时为空。`reportString()` 供日志查看，例如 `SUCCESS:6`，业务代码应直接读结构化数据。

[G2 测试](../../../src/test/java/demo/article/G2_BatchResultReportTest.java)
让一个任务先阻塞，再让另一个抛异常，验证快速失败后计数总和与输入数相同、首个失败保留原异常。
未经同步时，其他任务可能在抛错前就被取消，不能按代码中的失败分支数预测 `FAILED` 的数量。
