# 从单次等待到嵌套批次的截止时间

## D1. `get(timeout)` 到期后 <a id="wait"></a>

两个工作线程各执行一个耗时五秒的任务。对每个 future 依次调用
`get(500, TimeUnit.MILLISECONDS)`，调用方可能共等一秒，两个任务仍占着线程。
[D1 测试](../../../src/test/java/demo/article/D1_GetTimeoutStillRunningTest.java)
先观察超时后的两个任务自然完成，再换成共享 500 毫秒预算的批次。

```java
TaskBatchResult<Integer> batch = par.map(Arrays.asList(1, 2), id -> {
    Checkpoints.checkSleep(Duration.ofSeconds(5));
    return id;
}, BatchOptions.timeout("wait", Duration.ofMillis(500)).parallelism(2));
```

截止时间到达时，批次取消未完成的工作。实际返回时间还受内联执行、执行器交接和清理影响。
任务如何退出见[协作式取消](A1-cancel-true-ignored.md#checkpoints)。

## D2. 窗口外的元素也计时 <a id="window"></a>

[D2 测试](../../../src/test/java/demo/article/D2_LateBindRaceConditionTest.java)
比较逐项 `withTimeout` 和整批计时。逐项从提交时计时，晚提交的任务截止更晚，
排队也会用掉它自己的预算。

```java
BatchOptions options = BatchOptions.timeout("data", Duration.ofSeconds(8)).parallelism(2);
TaskBatchResult<Result> results = par.map(items, this::process, options);
```

所有元素在首次提交前就绑定同一截止时间。假设最后两项等了六秒才进入窗口，
最多只剩两秒。超时或默认快速失败还会阻止后续补交。

## A2. 内层调用继承外层预算 <a id="nested"></a>

原生线程池中，取消外层 future 不会自动取消它提交的独立 future。
[A2 测试](../../../src/test/java/demo/article/A2_NestedCancelPropagationTest.java)
演示嵌套批次怎样把外层超时传给子任务。下面用[不同的池](C1-thread-pool-deadlock.md#pools)避免同池互等。

```java
TaskBatchResult<Summary> result = ordersPar.map(orders, order -> {
    TaskBatchResult<Reply> replies = servicesPar.map(
            services, service -> callDownstream(service, order),
            BatchOptions.inheritTimeout("inner").parallelism(3));
    return aggregate(replies.valuesOrThrow());
}, BatchOptions.timeout("outer", Duration.ofMillis(500)).parallelism(2));
```

内层即使显式设置更长的超时，也不能越过外层截止时间。外层取消会传到内层，
子任务仍须响应检查点或中断。共享资源要等所有使用者退出后再释放。
