**中文** | [**English**](README.en.md)

# parallel-in-scope-demo

独立的 Java 8 示例工程，使用当前代码构建的库。用 JDK 25 在仓库根目录安装库并运行示例。

```bash
mvn install -DskipTests -Dmaven.javadoc.skip=true
mvn -f demo/pom.xml verify -Prun-all-demos
```

该配置运行测试和以下四个示例。只运行基础示例用 `mvn -f demo/pom.xml compile exec:java`。

| 主类 | 示例 |
|---|---|
| [`demo.basic.BasicParDemo`](src/main/java/demo/basic/BasicParDemo.java) | 批量映射 |
| [`demo.basic.CancellationDemo`](src/main/java/demo/basic/CancellationDemo.java) | 超时与协作取消 |
| [`demo.advanced.ExecutorDependencyDemo`](src/main/java/demo/advanced/ExecutorDependencyDemo.java) | 相同的执行器依赖，不同的执行结果 |
| [`demo.integration.BatchProcessingDemo`](src/main/java/demo/integration/BatchProcessingDemo.java) | 批量数据处理 |

用 `-Dparallel-in-scope.version=<version>` 覆盖 [pom.xml](pom.xml) 中的库版本。
CI 传入本次构建的版本。运行时由 `slf4j-simple` 打印诊断日志。

## 按问题找测试

用 `mvn -f demo/pom.xml -Dtest=ScopeLocalOrderTest test` 运行[订单示例](src/test/java/demo/article/ScopeLocalOrderTest.java)。
嵌套批次用人民币计价，订单仍用美元。审计只选链路号，统计只排除租户，归档保留请求快照。
比较三行输出，能看到统计和归档都读到了美元，但链路号分别是 `r42` 和 `incoming`。

[场景索引](docs/zh-CN/articles/scenarios.md)涵盖批量调用、取消、上下文、线程池、队列和监控。
例如，运行 `mvn -f demo/pom.xml -Dtest=G5_BatchHttpCallsTest test` 比较下游请求失败后的两种处理方式。

[使用指南](../docs/zh/user-guide.md) · [测试自己的代码](../docs/zh/testing/testing-your-code.md)
