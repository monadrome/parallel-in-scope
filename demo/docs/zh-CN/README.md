**中文** | [**English**](../../README.en.md)

# Demo 文章索引

从[快速上手](../../../docs/zh/user-guide.md#quickstart)开始，运行方式见[示例工程](../../README.md)。
各节链接到[配套测试](../../src/test/java/demo/article)，API 用法见[使用指南](../../../docs/zh/user-guide.md)。

| 主题 | 场景 |
|---|---|
| [批量调用实践](articles/BATCH-best-practices.md) | [G5 HTTP](articles/BATCH-best-practices.md#http) · [G6 数据库分片](articles/BATCH-best-practices.md#database) · [H1 空输入和 null](articles/BATCH-best-practices.md#empty) |
| [协作式取消](articles/A1-cancel-true-ignored.md) | [A1 中断](articles/A1-cancel-true-ignored.md#interrupt) · [G3 计算检查点](articles/A1-cancel-true-ignored.md#checkpoints) · [A3 异常堆栈](articles/A1-cancel-true-ignored.md#stack-traces) |
| [截止时间](articles/D1-get-timeout-task-still-running.md) | [D1 等待超时](articles/D1-get-timeout-task-still-running.md#wait) · [D2 统一预算](articles/D1-get-timeout-task-still-running.md#window) · [A2 嵌套取消](articles/D1-get-timeout-task-still-running.md#nested) |
| [请求上下文](articles/B1-threadlocal-context-lost.md) | [B1 追踪标识](articles/B1-threadlocal-context-lost.md#trace) · [B2 函数签名](articles/B1-threadlocal-context-lost.md#signature) |
| [线程池](articles/C1-thread-pool-deadlock.md) | [C1 等待环](articles/C1-thread-pool-deadlock.md#cycle) · [C2 固定池与缓存池](articles/C1-thread-pool-deadlock.md#pools) · [G4 命名注册](articles/C1-thread-pool-deadlock.md#names) |
| [滑动窗口](articles/E1-queue-flooding.md) | [E1 队列积压](articles/E1-queue-flooding.md#backlog) · [E2 补交任务](articles/E1-queue-flooding.md#refill) · [F1 计算任务排队](articles/E1-queue-flooding.md#cpu) · [I3 信号量](articles/E1-queue-flooding.md#permits) |
| [批次监控](articles/G1-completion-future-monitoring.md) | [G1 统计耗时](articles/G1-completion-future-monitoring.md#timings) · [G2 统计结果](articles/G1-completion-future-monitoring.md#counts) |
| [设计取舍](articles/I4-vs-completable-future.md) | [I4 CompletableFuture.allOf](articles/I4-vs-completable-future.md#all-of) · [I2 Java 8 兼容](articles/I4-vs-completable-future.md#java-8) |
