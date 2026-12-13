# 取消后，任务还在运行吗？

## A1. `cancel(true)` 的边界 <a id="interrupt"></a>

[A1 测试](../../../src/test/java/demo/article/A1_CancelTrueInvalidTest.java)
用 `CountDownLatch` 等三个任务都进入忙循环，再调用 `Future.cancel(true)`。
`get()` 已经抛出 `CancellationException`，三个任务仍然能算到最后。
直接在提交后取消可能抢在启动前，无法复现这个现象。

在批次中，超时会取消未完成的任务，并请求中断正在执行的线程。
`executionExitConfirmed()` 才能告诉你返回前是否确认了所有直接任务退出。
它不覆盖嵌套调用或外部工作。

## G3. 给长计算留出退出点 <a id="checkpoints"></a>

```java
TaskBatchResult<Long> totals = par.map(chunks, chunk -> {
    long total = 0;
    for (Item item : chunk) {
        Checkpoints.checkpoint();
        total += score(item);
    }
    return total;
}, BatchOptions.timeout("score", Duration.ofMillis(500)).parallelism(4));
```

[G3 测试](../../../src/test/java/demo/article/G3_CheckpointsCooperativeCancelTest.java)
对比忙循环、可中断的休眠和带检查点的计算。每项很便宜时可以每隔一段检查一次。
休眠用 `Checkpoints.checkSleep(Duration.ofSeconds(5))`。
HTTP、JDBC 等调用能否响应中断取决于客户端，仍需设置超时。
从 0.6.0 起还可[登记中止操作](../../../../docs/zh/reference/cooperative-cancellation.md#on-cancellation)。

## A3. 取消异常的堆栈 <a id="stack-traces"></a>

[A3 测试](../../../src/test/java/demo/article/A3_LeanVsFatExceptionTest.java)
比较一万次普通异常构造与跳过堆栈采集的构造。耗时随 JVM 和调用深度变化。
检查点抛出的 `LeanCancellationException` 覆写 `fillInStackTrace()`，保留消息，省去堆栈采集。

判断原因要看 `termination()`。若作用域没有取消，业务自己抛出的 `CancellationException`
仍属于任务失败。取消已落定后才抛出的异常见[日志分级](../../../../docs/zh/reference/cooperative-cancellation.md#logging-after-cancellation)。
