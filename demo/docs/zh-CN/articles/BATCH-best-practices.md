# 批量调用实践

## 从第一个批次到限流

[快速上手](../../../../docs/zh/user-guide.md#quickstart)说明依赖、线程池和运行时的配置。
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
把数据库、缓存和 HTTP 请求放进同一批次。第三项模拟 HTTP 503，触发快速失败。

```java
TaskBatchResult<String> replies = par.map(
        Arrays.asList("db-1", "cache-1", "http-1", "db-2", "cache-2"),
        this::fetch, BatchOptions.timeout("mixed-io", Duration.ofSeconds(5)).parallelism(3));
```

- **超时**　整个批次共用截止时间。阻塞调用另设连接、读取或查询超时，避免中断后仍占用连接。
  参见[批量 HTTP 调用](#http)。
- **并发度**　省略 `parallelism` 会允许整批提交。按下游可承受的并发量设置正值。
  例如[数据库分片查询](#database)要给其他请求留出连接。
  不同资源需要不同线程池时，用[任务组](../../../../docs/zh/user-guide.md#task-group)。
- **失败**　让异常传出映射函数。捕获异常返回 null 会被记作成功。
  默认快速失败，尚未提交的元素也可能是 `CANCELLED`。想保留各自结果可选 `JoinPolicy.AWAIT_ALL`。
- **清理**　任务内用 try-with-resources。释放共享资源前检查 `executionExitConfirmed()`，
  对未确认的任务查看 `unexitedExecutions()`。嵌套调用需分别确认。

逐项处理用 `results()` 和 `ImmediateResult.termination()`。计数和延迟的区别见
[结果报告与退出观测](G1-completion-future-monitoring.md)。

## G5. 批量 HTTP 调用 <a id="http"></a>

[G5 测试](../../../src/test/java/demo/article/G5_BatchHttpCallsTest.java)
模拟下游失败。`CompletableFuture.allOf` 等所有请求结束，以下批次默认在首个失败时取消未完成的请求。

```java
TaskBatchResult<String> replies = httpPar.map(services, this::callService,
        BatchOptions.timeout("batch-http", Duration.ofSeconds(5)).parallelism(4));
```

同一批最多四项在途。超时也会触发取消。请求是否及时释放连接，
取决于客户端能否响应中断、[中止操作](../../../../docs/zh/reference/cooperative-cancellation.md#on-cancellation)
和自身超时。不要把已经耗尽的预算传给以零表示无限等待的客户端。

## G6. 数据库分片查询 <a id="database"></a>

[G6 测试](../../../src/test/java/demo/article/G6_BatchDbQueryTest.java)
把一万个 ID 分成十片，每片一千个。下面假定 DAO 对每片都返回非 null 列表。

```java
List<List<Long>> shards = new ArrayList<>();
for (int i = 0; i < ids.size(); i += 1000) {
    shards.add(new ArrayList<>(ids.subList(i, Math.min(i + 1000, ids.size()))));
}
TaskBatchResult<List<User>> result = dbPar.map(shards, userDao::selectByIds,
        BatchOptions.timeout("db-batch-query", Duration.ofSeconds(30)).parallelism(5));
List<User> users = new ArrayList<>();
for (List<User> rows : result.valuesOrThrow()) {
    users.addAll(rows);
}
```

`valuesOrThrow()` 在全部成功后按分片顺序返回结果。每片内的行序由查询决定。
五个在途分片只是本批的上限。多个请求共享连接池时，还要限制总连接数。
在应用中复用线程池，查询结束后由任务释放连接。

## H1. 空输入和 null <a id="empty"></a>

[H1 测试](../../../src/test/java/demo/article/H1_NullEmptyInputTest.java)
比较 null、空集合和普通输入。使用有效配置时，`map` 对 null 集合和空集合都不提交任务，
结果成功，`results()` 和 `terminationKindCounts()` 为空。
集合里的 null 元素会在执行前被拒绝，映射函数本身即使输入为空也不能是 null。
映射函数返回 null 则是合法的成功值。
