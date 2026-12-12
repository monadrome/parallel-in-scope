<!-- docs-version: 0.5.0 -->

# 5 分钟快速上手

在 Java 8 及以上的 Maven 项目中，将稳定版依赖放入 `<dependencies>`。

```xml
<dependency>
  <groupId>io.github.monadrome</groupId>
  <artifactId>parallel-in-scope</artifactId>
  <version>0.5.0</version>
</dependency>
```

在 `main` 中运行以下代码。[含 import 的完整程序](https://github.com/monadrome/parallel-in-scope/blob/v0.5.0/README.zh-CN.md#快速示例)
还会在输出前加上成功标记。

```java
ExecutorService pool = Executors.newFixedThreadPool(4);
ParRuntime runtime = ParRuntime.builder()
    .register(ParId.of("io"), pool)
    .defaultPar(ParId.of("io"))
    .build();
try {
    TaskBatchResult<Integer> result = runtime.defaultPar().map(
        Arrays.asList(1, 2, 3, 4), n -> n * n,
        BatchOptions.timeout("squares", Duration.ofSeconds(5)).parallelism(2));
    System.out.println(result.valuesOrThrow());
} finally {
    runtime.close();
    pool.shutdownNow();
}
```

预期输出为 `[1, 4, 9, 16]`。最多同时有两个在途任务。`map` 等待结果确定，
`valuesOrThrow()` 按输入顺序读出值。首个失败会取消其余未完成任务。
在映射函数里处理受检异常，例如将 `IOException` 包装为 `UncheckedIOException`。

顶层批次必须指定超时。嵌套调用可以用 `BatchOptions.inheritTimeout("squares")` 继承外层截止时间。
在应用中复用运行时，停机时再关闭。

要同时加载用户和账户等不同数据，见[一次性任务组](https://monadrome.github.io/parallel-in-scope/zh/user-guide/#task-group)。
[交互演示](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)（英文）可观察失败、超时和滑动窗口如何相互影响。
