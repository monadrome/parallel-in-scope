<!-- docs-version: 0.5.0 -->

# 5-Minute Quickstart

Add the stable release to your Maven project's `<dependencies>` (Java 8+).

```xml
<dependency>
  <groupId>io.github.monadrome</groupId>
  <artifactId>parallel-in-scope</artifactId>
  <version>0.5.0</version>
</dependency>
```

Run this in `main`. The [complete program with imports](https://github.com/monadrome/parallel-in-scope/blob/v0.5.0/README.md#quick-example)
also labels the output.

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

Expect `[1, 4, 9, 16]`. Two items can be in flight at a time. `map` waits for the results,
then `valuesOrThrow()` reads them in input order. The first failure cancels unfinished work.
Handle checked exceptions in the mapper, for example by wrapping `IOException` in `UncheckedIOException`.

Set an explicit timeout for a top-level batch. Inside a task, `BatchOptions.inheritTimeout("squares")`
can reuse the enclosing deadline. In an application, reuse the runtime and close it at shutdown.

For different operations such as loading a user and an account together, use a
[one-shot group](https://monadrome.github.io/parallel-in-scope/user-guide/#task-group). The [interactive demo](https://monadrome.github.io/parallel-in-scope/interactive-demo.html)
shows how failure, deadlines and the submission window interact.
