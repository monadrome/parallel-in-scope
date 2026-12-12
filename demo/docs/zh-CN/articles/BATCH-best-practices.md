# 批量调用实践

## 从第一个批次到限流

[快速上手](../../../../docs/zh/quickstart.md)说明依赖、线程池和运行时的配置。
[QuickStartTest](../../../src/test/java/demo/article/QuickStartTest.java) 可逐步运行以下操作。

1. 注册线程池，取得 `Par par = runtime.defaultPar()`。
2. 对 `[1, 2, 3]` 求平方，`valuesOrThrow()` 按输入顺序返回 `[1, 4, 9]`。
3. 将整批预算从 5 秒改为 500 毫秒。根调用用 `timeout`，只有嵌套任务能用 `inheritTimeout`。
4. 把输入扩到 8 项，限制同时在途的任务数。
5. 从冻结结果读计数和首个失败。

```java
TaskBatchResult<Integer> result = par.map(
        Arrays.asList(1, 2, 3, 4, 5, 6, 7, 8), n -> n * 2,
        BatchOptions.timeout("process", Duration.ofSeconds(5)).parallelism(2));
System.out.println(result.reportString()); // SUCCESS:8
Map<TaskTermination.Kind, Integer> counts = result.terminationKindCounts();
Optional<ImmediateResult<Integer>> firstFailed = result.failedTaskResult();
```

## 混合 I/O

[BatchBestPracticesTest](../../../src/test/java/demo/article/BatchBestPracticesTest.java)
把数据库、缓存和 HTTP 请求放进同一批次。前两项尚未完成时，第三项报告 HTTP 503。

```java
TaskBatchResult<String> replies = par.map(
        Arrays.asList("db-1", "cache-1", "http-1", "db-2", "cache-2"),
        this::fetch, BatchOptions.timeout("mixed-io", Duration.ofSeconds(5)).parallelism(3));
```

- **超时**　整个批次共用截止时间。阻塞调用另设连接、读取或查询超时，避免中断后仍占用连接。
  参见[批量 HTTP 调用](G5-batch-http-calls.md)。
- **并发度**　省略 `parallelism` 会允许整批提交。按下游可承受的并发量设置正值。
  例如[数据库分片查询](G6-batch-db-query.md)要给其他请求留出连接。
  不同资源需要不同线程池时，用[任务组](../../../../docs/zh/user-guide.md#task-group)。
- **失败**　让异常传出映射函数。捕获异常返回 null 会被记作成功。
  默认快速失败，尚未提交的元素也可能是 `CANCELLED`。想保留各自结果可选 `JoinPolicy.AWAIT_ALL`。
- **清理**　任务内用 try-with-resources。释放共享资源前检查 `executionExitConfirmed()`，
  对未确认的任务查看 `unexitedExecutions()`。嵌套调用需分别确认。

逐项处理用 `results()` 和 `ImmediateResult.termination()`。计数和延迟的区别见
[结果报告与退出观测](G1-completion-future-monitoring.md)。
