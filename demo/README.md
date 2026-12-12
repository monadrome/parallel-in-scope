**中文** | [**English**](README.en.md)

# parallel-in-scope-demo

独立的 Java 8 示例工程，使用当前代码构建的库。用 JDK 25 在仓库根目录安装库并运行示例。

```bash
mvn install -DskipTests -Dmaven.javadoc.skip=true
mvn -f demo/pom.xml test
mvn -f demo/pom.xml exec:java
```

最后一条命令运行 `BasicParDemo`。可用 `demo/scripts/run-demos.sh cancel` 等命令选择示例。
脚本还支持 `all` 和 `test`。

| 参数 | 主类 | 示例 |
|---|---|---|
| `basic` | `demo.basic.BasicParDemo` | 批量映射 |
| `cancel` | `demo.basic.CancellationDemo` | 超时与协作取消 |
| `deadlock` | `demo.advanced.DeadlockDetectionDemo` | 线程池循环等待 |
| `batch` | `demo.integration.BatchProcessingDemo` | 批量数据处理 |

用 `-Dparallel-in-scope.version=<version>` 覆盖 [pom.xml](pom.xml) 中的库版本。
CI 传入本次构建的版本。运行时由 `slf4j-simple` 打印诊断日志。

[快速上手](../docs/zh/quickstart.md) · [使用指南](../docs/zh/user-guide.md) ·
[文章索引](docs/zh-CN/README.md) · [配套测试](src/test/java/demo/article) · [架构约束](architecture-constraints.md)
