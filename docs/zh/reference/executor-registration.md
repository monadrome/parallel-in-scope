# 执行器注册

[注册物理池](../user-guide.md#build-the-execution-topology)，让 `ParRuntime` 检查拒绝策略，
识别可能导致线程饥饿的等待。

## Executor 契约与拒绝策略

执行器接受的任务必须恰好执行一次。静默丢弃任务会让调用方等不到它的结果。

| `ThreadPoolExecutor` 拒绝策略 | 效果 |
|---|---|
| `DiscardPolicy` 或 `DiscardOldestPolicy` | `build()` 检测到这两种策略时拒绝注册 |
| `AbortPolicy` | 提交被拒绝时记为 `SUBMISSION_REJECTED` |
| `CallerRunsPolicy` | 饱和时在提交线程上执行。池关闭后会静默丢弃任务，须等工作结束再关闭 |

## 注册物理池

`newFixedThreadPool` 和 `newCachedThreadPool` 直接返回 `ThreadPoolExecutor`。
`newSingleThreadExecutor`、Guava 的 `listeningDecorator` 和 `ForkJoinPool` 无法提供检测饥饿风险所需的结构，
注册时会被接受并告警。TTL 包装器允许检查底层池，但会重复捕获上下文。
需要单线程池时，直接构造物理池。

```java
ExecutorService reportPool = new ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
```

## 饥饿易感池

达到 `corePoolSize` 后，线程池先尝试入队，再考虑扩容。有缓冲能力的队列可以收下子任务，
把它排在等待它的线程后面。此时 `maximumPoolSize` 再大也无济于事。
零容量的 `SynchronousQueue` 无法暂存子任务，交接失败后池子会尝试扩容或调用拒绝处理器。

[执行器等待报告](diagnostics.md#nested-observation)记录对可见缓冲池的等待，成环时告警。
