# 线程池如何互相等待

## C1. 唯一的线程在等子任务 <a id="cycle"></a>

[C1 测试](../../../src/test/java/demo/article/C1_ThreadPoolDeadlockTest.java)中，
外层任务占住固定池的唯一线程，向同一个池提交子任务，再等它返回。
子任务只能排队，直到外层等待超时。此时 CPU 可能很空闲，线程栈显示 `Future.get()` 等待，
未必出现 `BLOCKED`。

把内外层分到不同的池，并确保内层不会反过来等外层。滑动窗口能控制在途任务数，
无法消除等待环。为嵌套调用设置截止时间，测试时在独立的运行时执行请求，再检查等待报告。

```java
assertThat(runtime.executorWaitReport().cyclicComponents()).isEmpty();
```

[报告](../../../../docs/zh/reference/diagnostics.md#nested-observation)会跨请求累积。
有环说明存在风险，单次超时不能证明死锁。直接提交的工作、锁和外部资源还需另外检查。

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
[注册物理池](../../../../docs/zh/reference/executor-registration.md)便于识别等待风险。
`runtime.close()` 只关闭新的准入，已接收的工作继续排空。应用负责关闭自己提供的线程池。
