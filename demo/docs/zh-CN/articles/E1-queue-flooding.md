# 滑动窗口与线程池队列

## E1. 一次提交 100 个任务 <a id="backlog"></a>

两个工作线程各自阻塞时，继续向 `Executors.newFixedThreadPool(2)` 提交 98 个任务，
这 98 项只能排队。排队的任务保留捕获的对象，若提前取得数据库连接，还会挤占运行中任务需要的资源。

[E1 测试](../../../src/test/java/demo/article/E1_QueueFloodingTest.java)先让工作线程等待，
观察队列堆积，再用同一批输入验证并发限制。

```java
TaskBatchResult<Result> result = par.map(items, this::process,
        BatchOptions.timeout("process", Duration.ofSeconds(5)).parallelism(2));
```

窗口允许这批任务最多有两项已提交且未完成，包括排队的任务。每完成一项就可再交一项。
整个输入的快照和任务视图仍占内存，其他批次也能向同一池提交。省略 `parallelism` 时默认允许整批提交。

## E2. 谁来补交下一项 <a id="refill"></a>

[E2 测试](../../../src/test/java/demo/article/E2_SubmitterPoolOffloadingTest.java)
用只有一个工作线程的池复现以下死锁。

1. 第一个任务结束，提交循环取得唯一的工作线程。
2. 循环从 `ExecutorCompletionService.take()` 取到第一个完成事件，提交第二个任务。
3. 循环再次调用 `take()`，第二个任务却还在等它占用的线程。

`Par.map` 由调用线程提交初始窗口，后续提交由任务完成事件触发。
没有线程驻留在 `take()` 上，即使只有一个工作线程，`parallelism(1)` 也能逐个处理输入。
任务内部同步等待同一池的子任务仍有[饥饿风险](C1-thread-pool-deadlock.md)。

## F1. 控制计算任务排队 <a id="cpu"></a>

[F1 测试](../../../src/test/java/demo/article/F1_CpuTaskQueuingTest.java)
对比向两个线程一次提交 20 项计算和设置 `parallelism(2)`。
后者让其余任务在窗口外等候，仍由执行器选择执行线程。

若要求池子拒绝入队，需要安装 `SubmissionAwareBlockingQueue` 并显式设置
`rejectEnqueue(true)`。池子可以增开线程或调用拒绝处理器，固定池建满线程后只能走后者。
详见[滑动窗口](../../../../docs/zh/user-guide.md#submission-window)。

## I3. 何时用信号量 <a id="permits"></a>

```java
for (Item item : items) {
    pool.submit(() -> {
        permits.acquire();
        try {
            return process(item);
        } finally {
            permits.release();
        }
    });
}
```

在任务内获取 `Semaphore` 许可，适合让多个批次共享资源额度。
但提交循环仍能把全部任务交给线程池，工作线程还可能阻塞在 `acquire()`。
取消单个 `Future` 也只影响该项。

[滑动窗口](../../../../docs/zh/user-guide.md#submission-window)在提交前限制单批在途任务。
所有元素在首次提交前已绑定取消关系和共同的截止时间。快速失败、超时或父级取消发生后，
窗口不再领取新任务，运行中的任务会收到中断请求。已排队的取消项仍可能占用队列容量。
