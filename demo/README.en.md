[**Chinese**](README.md) | **English**

# parallel-in-scope-demo

This standalone Java 8 consumer uses the artifact built from this checkout.
From the repository root with JDK 25, install the library and run the examples.

```bash
mvn install -DskipTests -Dmaven.javadoc.skip=true
mvn -f demo/pom.xml verify -Prun-all-demos
```

The profile runs the tests and these four demos. For the basic example alone, use
`mvn -f demo/pom.xml compile exec:java`.

| Main class | Example |
|---|---|
| [`demo.basic.BasicParDemo`](src/main/java/demo/basic/BasicParDemo.java) | Mapping a batch |
| [`demo.basic.CancellationDemo`](src/main/java/demo/basic/CancellationDemo.java) | Timeouts and cooperative cancellation |
| [`demo.advanced.ExecutorDependencyDemo`](src/main/java/demo/advanced/ExecutorDependencyDemo.java) | Same executor dependency, different outcomes |
| [`demo.integration.BatchProcessingDemo`](src/main/java/demo/integration/BatchProcessingDemo.java) | Batch processing |

Override the library version in [pom.xml](pom.xml) with `-Dparallel-in-scope.version=<version>`.
CI passes the version it just built. `slf4j-simple` prints library diagnostics.

[Quickstart](../docs/en/user-guide.md#quickstart) · [User guide](../docs/en/user-guide.md) ·
[Article catalog in Chinese](docs/zh-CN/README.md) with [executable tests](src/test/java/demo/article) ·
[Architecture constraints in Chinese](architecture-constraints.md)
