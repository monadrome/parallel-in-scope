# Java 8 上的批量并行选择

## I4. `CompletableFuture.allOf` 与 `Par.map` <a id="all-of"></a>

已经有一组异步调用，只需要等它们全部完成，可以直接用 JDK 的 `allOf`。
它返回 `CompletableFuture<Void>`，成功后从原有 future 读取各自的值。

```java
List<CompletableFuture<Page>> calls = urls.stream()
        .map(url -> CompletableFuture.supplyAsync(() -> fetch(url), pool))
        .collect(Collectors.toList());
CompletableFuture.allOf(calls.toArray(new CompletableFuture<?>[0])).join();
List<Page> pages = calls.stream().map(CompletableFuture::join).collect(Collectors.toList());
```

需要统一控制提交和取消时，把输入和映射函数交给 `Par.map`。

| 观察点 | 上面的写法 | `Par.map` |
|---|---|---|
| 提交 | 构造列表时已发出所有请求 | [滑动窗口](E1-queue-flooding.md#backlog)限制单批在途数 |
| 超时 | `get(timeout)` 只限制等待，`CompletableFuture.cancel(true)` 不会中断计算 | [批次截止时间](D1-get-timeout-task-still-running.md#window)触发取消，任务仍需配合退出 |
| 失败 | 全部完成后聚合结果才报告异常 | 默认快速失败，可选 `AWAIT_ALL` |
| 上下文 | 由调用方或执行器传播 | [捕获 TTL](B1-threadlocal-context-lost.md#trace)，普通 MDC 需适配 |
| 结果 | 从原有 future 分别读取 | 同步返回[冻结结果和可用的退出观测](G1-completion-future-monitoring.md) |

[G5 测试](../../../src/test/java/demo/article/G5_BatchHttpCallsTest.java)用同一类 HTTP 请求比较两种失败路径。

## I2. Java 8 兼容的代价 <a id="java-8"></a>

Java 8 应用可以直接使用库的字节码。构建库本身需要 JDK 25 或更高版本。
这个基线限制了库可采用的语法和运行时机制。

- Java 8 没有 `CompletableFuture.orTimeout`。Guava 的 `ListenableFuture`、
  `Futures.allAsList` 和 `Futures.addCallback` 提供显式指定回调执行器和聚合完成的基础。
- 线程池会复用工作线程，不能依靠创建线程时继承的值传递每次请求的上下文。
  库包装任务时捕获 TTL 并在运行后恢复，不需要安装 TTL agent。
- 没有 `var`、record 或虚拟线程。选项通过静态工厂校验，链式设置返回新实例。
  即使用较新 JDK 上的虚拟线程，也需要按连接数等下游容量控制并发。

更多取舍见[设计复盘](../../../../docs/zh/design/philosophy.md)。
