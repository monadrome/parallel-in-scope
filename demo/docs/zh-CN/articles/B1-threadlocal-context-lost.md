# 线程池里的请求上下文

## B1. 工作线程读不到 traceId <a id="trace"></a>

[B1 测试](../../../src/test/java/demo/article/B1_MdcContextLostTest.java)
在请求线程把 `trace-abc-123` 写入普通 `ThreadLocal`。三个工作线程读到的都是 null。
复用线程还可能读到上次请求遗留的值。

`Par.map` 准备任务时捕获 Alibaba `TransmittableThreadLocal`（TTL），执行前回放，
执行后恢复原绑定。普通 `ThreadLocal` 和 MDC 不会自动随任务传播。
MDC 可用兼容的适配器，或按[集成示例](../../../../docs/zh/user-guide.md#integration-recipes)
显式设置和恢复。传播的是绑定，多个线程仍可能共享同一个可变对象。

## B2. 保持业务函数简洁 <a id="signature"></a>

[B2 测试](../../../src/test/java/demo/article/B2_FunctionSignatureBloatTest.java)
对比逐层传递请求信息和只把 URL 传给映射函数的写法。
把并行度和超时放在批次上，长任务在内部调用 `Checkpoints.checkpoint()`。

```java
TaskBatchResult<Page> pages = ioPar.map(urls, this::fetch,
        BatchOptions.timeout("fetch", Duration.ofSeconds(2)).parallelism(4));
```

应用决定哪些信息要显式传递。比如把影响权限判断的租户作为业务参数，
把只用于日志的追踪标识放入 TTL。作用域的取消、截止时间和嵌套关系由库单独维护。
