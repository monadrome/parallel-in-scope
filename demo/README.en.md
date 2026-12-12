[**Chinese**](README.md) | **English**

# parallel-in-scope-demo

This standalone Java 8 consumer uses the artifact built from this checkout.
From the repository root with JDK 25, install the library and run the examples.

```bash
mvn install -DskipTests -Dmaven.javadoc.skip=true
mvn -f demo/pom.xml test
mvn -f demo/pom.xml exec:java
```

The last command runs `BasicParDemo`. To select another example use a script argument
from the table, for example `demo/scripts/run-demos.sh cancel`. The script also accepts
`all` and `test`.

| Argument | Main class | Example |
|---|---|---|
| `basic` | `demo.basic.BasicParDemo` | Mapping a batch |
| `cancel` | `demo.basic.CancellationDemo` | Timeouts and cooperative cancellation |
| `deadlock` | `demo.advanced.DeadlockDetectionDemo` | Pool wait cycles |
| `batch` | `demo.integration.BatchProcessingDemo` | Batch processing |

Override the library version in [pom.xml](pom.xml) with `-Dparallel-in-scope.version=<version>`.
CI passes the version it just built. `slf4j-simple` prints library diagnostics.

[Quickstart](../docs/en/quickstart.md) · [User guide](../docs/en/user-guide.md) ·
[Article catalog in Chinese](docs/zh-CN/README.md) with [executable tests](src/test/java/demo/article) ·
[Architecture constraints](architecture-constraints.md)
