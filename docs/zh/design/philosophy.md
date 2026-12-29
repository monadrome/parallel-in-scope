---
title: "并发库的减法哲学：parallel-in-scope 设计复盘"
date: 2026-06-27
---

# 并发库的减法哲学：parallel-in-scope 设计复盘

**能保证的，库就要保证。只有风险迹象时，库提供诊断线索。控制权在谁手里，决定就交给谁。**

> 本文回顾 v0.2 前后的设计，示例按当前开发版更新。用法见[使用指南](../user-guide.md)，旧版迁移见[升级说明](../index.md#upgrades)。
>
> 本文随仓库按 [Apache License 2.0](https://github.com/monadrome/parallel-in-scope/blob/main/LICENSE) 许可使用和转载。请保留许可证要求的版权与许可声明。

## 线程都在等谁？ <a id="_2"></a><a id="13"></a>

上个月，我们的线程池在生产环境卡死了。线程 dump 里找不到一个 `BLOCKED`。
固定池里有 10 个线程，每个都在等自己的子任务完成。子任务呢？全排在同一个池的队列里，等这 10 个线程腾出位置。

<a id="11"></a><a id="12"></a>

排查时我还看到两件事。一个请求已经超时，后台的 `fetch` 还在跑。想查它的日志，
工作线程上又读不到请求线程的 `traceId`。有个项目为此把 `fetch(url)` 一路改成了
`fetch(url, traceId, userId, orgId, timeout, cancellationToken, retryPolicy)`。

> **潜龙勿用。** 几次便宜的计算，一个循环就够了。决定并行之前，先想清楚谁在等、等多久、谁能让工作停下来。

## 为什么从 `Par.batch` 开始 <a id="parmap"></a><a id="为什么从-parmap-开始"></a>

假设要在 5 秒内抓取 100 个 URL，最多同时提交 10 个请求。`io` 是应用从 `ParRuntime` 取得、绑定到 I/O 池的 `Par`。

```java
TaskBatchResult<String> replies = io.batch("fetch", Duration.ofSeconds(5))
        .parallelism(10)
        .map(urls, this::fetch)
        .runAll();
```

`map` 先声明要做的事。想要每一项的结果，用 `runAll()`。想在全部成功后生成报表，
就在 `runAll()` 前加一步 `combine`。只需要最先成功的几项，用 `raceK(k)`。
这样，调用方在发出第一个请求前就能选好所需的结果。选定终结方法并调用时才开始计时、捕获上下文。

Java 8 的 `CompletableFuture.allOf` 能等所有请求结束。`orTimeout` 到 Java 9 才有，
给聚合结果加超时仍要自己取消底层请求。常见的 `invokeAll` 实现又会一次提交整批。
这里把等待、取消和提交上限交给同一个作用域。`runAll()` 默认遇到失败就取消其余任务，
需要保留每项独立结果时选 `AWAIT_ALL`。两种策略都保留失败，也都受外层取消和截止时间约束。

## 在 `execute()` 前准备和绑定 <a id="_3"></a>

`execute()` 可能当场执行用户代码。直接执行器和 `CallerRunsPolicy` 都有这条路径。
如果等它返回再装上超时，第一项就可能把提交线程卡住。

因此，每个元素在准备时就拿到真正的执行 future，任务视图始终指向它，无需占位或换绑。
创建作用域时就接上父级取消，截止时间取本次请求和父级中较早者。
`bind()` 接好执行 future、提交循环、截止时间和失败处理后，滑动窗口才放行前 10 个。
每完成一个，就有一个空位。窗口外的任务已经能被取消，却还没占用线程池队列。

`runAll()` 等所有结果确定，尝试有界清理，然后返回 `TaskBatchResult`。
其中的 `results()` 按输入顺序保存每项冻结的 `ImmediateResult`。
`unexitedExecutions()` 提醒我们，结果已经取消的任务，代码仍可能在运行。

## 用 `TaskTermination` 区分失败和取消

[竞速](../user-guide.md#race-k)选出赢家后，取消剩余请求是预期行为。
一个任务失败触发快速失败时，若把被取消的同伴也计入失败，一次故障就会被重复统计。
用[任务结局](../user-guide.md#task-future-attribution)区分失败和取消，哪些取消值得告警由应用决定。

## `Checkpoints` 如何响应取消？ <a id="_4"></a>

中断标志说不出是谁要求停止，也无法强迫纯计算退出。长循环要给取消留下响应点。

```java
for (Item item : items) {
    Checkpoints.checkpoint();
    process(item);
}
```

检查点发现取消时抛出 `LeanCancellationException`，跳过堆栈采集。
业务代码自行抛出的普通 `CancellationException` 仍保留堆栈。任务结局看 `TaskTermination`，
其中的 [`CancellationReason`](../reference/cooperative-cancellation.md#cancellation-sources)
能区分同伴失败、超时、父级取消、调用方取消、成员取消和竞速已决出。
任务读取剩余预算用 `Checkpoints.remaining()`。

## `parallelism` 能决定任务是否入队吗？

`parallelism` 只限制一个批次的在途任务数。能否入队、能否增开线程、饱和后如何处理，都由注册的执行器决定。

## `TaskExecutionContext` 的边界 <a id="_5"></a>

任务开始后，库内部通过 `TaskExecutionContext.current()` 取得任务上下文，用它跟踪取消、
截止时间和嵌套关系。业务上的 `traceId` 可以随任务传递，
而随手调用一次 `pool.submit` 并不会把工作挂进取消树。

## 回到那 10 个线程 <a id="_6"></a>

运行时把开头的嵌套调用记为执行器依赖  `shared-pool → shared-pool`。换成两个请求，这个问题更难看出来。
请求甲占着 A 等 B，请求乙占着 B 等 A。单看任何一个请求都没有环，放进同一个 `ParRuntime` 的依赖图里就有了。

图记录嵌套调用在准入时选定的执行器。缓冲池可以把子任务排在等待它的线程后面，
使用 `SynchronousQueue` 的池则需要直接交接。两种情况都可能形成自环，
后果取决于[执行器策略](../reference/diagnostics.md#executor-registration)。

我会在测试里用独立的运行时，执行完请求后主动查看[依赖报告](../reference/diagnostics.md#nested-observation)。
`dependencies()` 列出全部依赖，`cyclicComponents()` 给出有环分量和每个分量中的一个环。

环里的节点是任务绑定的执行器。使用 `CallerRunsPolicy` 时，任务可能在另一个池子的线程上运行。
这些等待未必同时发生，所以不能单凭报告拒绝一次提交。
空报告也排除不了锁、直接提交或跨运行时的死锁。

刚才还空闲的线程，到提交时可能已经被别的任务占用了。前面抓取 URL 的例子里，
库能保证 `parallelism(10)` 这个上限，是因为它自己管理窗口，每提交一个元素前先占一个名额。

## API 取舍 <a id="ideagraveyard"></a><a id="failure-policy"></a><a id="retry"></a>

我们删过 `failFast` 开关，后来才找到能复用同一套结果和取消规则的 `JoinPolicy`。
现在，独立的异构任务也可以用[类型化任务组](../user-guide.md#task-group)一起等待。
我仍希望调用方明确选择执行器、截止时间和重试时机。比如请求失败了，
究竟是先重试还是马上取消同伴？这得看请求能不能安全重放。

<a id="spring-boot-starter"></a><a id="completablefuture"></a><a id="_7"></a>

[API 取舍与替代方案](idea-graveyard.md)按场景介绍如何安排重试、接入 Spring Boot、
桥接 `CompletableFuture`，以及这些决策对调用方的影响。
