# 线程池如何互相等待

## C1. 唯一的线程在等子任务 <a id="cycle"></a>

[C1 测试](../../../src/test/java/demo/article/C1_ThreadPoolDeadlockTest.java)中，
外层任务占住固定池的唯一线程，向同一个池提交子任务，再等它返回。
子任务只能排队，直到外层等待超时。此时 CPU 可能很空闲，线程栈显示 `Future.get()` 等待，
未必出现 `BLOCKED`。

[执行器依赖示例](../../../src/main/java/demo/advanced/ExecutorDependencyDemo.java)让外层任务在 A 上同步调用
同一个 A。直接执行时，当前线程可以立即完成子任务。单线程固定池里，
唯一的线程在等子批次，子批次超时。换成两个线程，空闲的第二个线程就能执行子任务。
示例给单线程池的子批次一秒的期限，另两组留出十秒，以容纳线程启动和调度延迟。
在 `demo/` 下运行 `bash scripts/run-demos.sh dependencies`，对照三次的依赖和子批次结果。

三次[报告](../../../../docs/zh/reference/diagnostics.md#nested-observation)里都有 A → A。
它只说明嵌套调用选回了 A。检查实际进展还要看任务结果、执行器策略和可用线程。
若业务要求拆分内外层执行器，可以在独立的运行时中执行请求，检查有无自依赖。
直接提交的工作、锁和外部资源需要另行检查。

## C2. 固定池和缓存池的区别 <a id="pools"></a>

[C2 测试](../../../src/test/java/demo/article/C2_CachedVsFixedPoolTest.java)
让两个外层任务各自在同一个池里提交并等待子任务。

| 线程池 | 工作线程全忙时 |
|---|---|
| `newFixedThreadPool(n)` | `LinkedBlockingQueue` 收下子任务，须等现有线程腾出位置 |
| `newCachedThreadPool()` | `SynchronousQueue` 不暂存任务，无法交接时池会尝试新建线程，负载大时线程数可能激增 |
| 自定义 `ThreadPoolExecutor` | 达到核心线程数后先尝试入队。只调大最大线程数无法避免子任务被阻塞在队列里 |

## G4. 给池命名 <a id="names"></a>

[G4 测试](../../../src/test/java/demo/article/G4_NamedExecutorPoolTest.java)
按线程名检查 I/O 和计算是否落在预期的池上。

```java
ParRuntime runtime = ParRuntime.builder()
        .register(ParId.of("io"), ioPool)
        .register(ParId.of("cpu"), cpuPool)
        .build();
Par io = runtime.par(ParId.of("io"));
Par cpu = runtime.par(ParId.of("cpu"));
```

查询未知键会抛出 `IllegalArgumentException`。两个有效的 `Par` 仍可能传反，
需要编译期区分时可以在应用中封装不同类型。
[注册执行器](../../../../docs/zh/reference/executor-registration.md)时，同一个对象的多个名称会出现在同一节点上。
`runtime.close()` 只关闭新的准入，已接收的工作继续排空。应用负责关闭自己提供的线程池。
