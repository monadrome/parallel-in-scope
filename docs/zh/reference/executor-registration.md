# 执行器注册

[注册物理池](../user-guide.md#build-the-execution-topology)，让 `ParRuntime` 检查拒绝策略。

## Executor 契约与拒绝策略

执行器接受的任务必须恰好执行一次。静默丢弃任务会让调用方等不到它的结果。

| `ThreadPoolExecutor` 拒绝策略 | 效果 |
|---|---|
| `DiscardPolicy` 或 `DiscardOldestPolicy` | `build()` 检测到这两种策略时拒绝注册 |
| `AbortPolicy` | 提交被拒绝时记为 `SUBMISSION_REJECTED` |
| `CallerRunsPolicy` | 饱和时在提交线程上执行。池关闭后会静默丢弃任务，须等工作结束再关闭 |

## 注册物理池

`newFixedThreadPool` 和 `newCachedThreadPool` 直接返回 `ThreadPoolExecutor`。
`newSingleThreadExecutor`、Guava 的 `listeningDecorator` 和 `ForkJoinPool` 没有暴露可检查的拒绝策略。
注册这些执行器不会触发告警。TTL 包装器允许检查底层池，但会重复捕获上下文并触发告警。
需要单线程池时，直接构造物理池。

```java
ExecutorService reportPool = new ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
```

## 解读执行器依赖

达到 `corePoolSize` 后，线程池先尝试入队，再考虑扩容。有缓冲能力的队列可以收下子任务，
把它排在等待它的线程后面。此时 `maximumPoolSize` 再大也无济于事。
零容量的 `SynchronousQueue` 无法暂存子任务，交接失败后池子会尝试扩容或调用拒绝处理器。

[执行器依赖报告](diagnostics.md#nested-observation)同时记录这两种情况，也记录队列不可见的执行器。由应用判断哪些依赖需要关注。
