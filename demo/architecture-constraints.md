# Demo 架构约束

`demo` 是独立的 Maven 消费者。只通过构件坐标依赖 `io.github.monadrome:parallel-in-scope`，
不为示例修改主项目、引用其源码或通过 `systemPath` 连接本地文件。主项目不能反向依赖示例。
运行时的 `slf4j-simple` 与库的 `slf4j-api` 保持同一版本线。

- 代码放在 `demo.*` 下。新主类选择 [README 中的示例包](README.md)，补充测试并更新
  [运行脚本](scripts/run-demos.sh)。文章测试在 `demo.article`。
- 库和队列只使用 `io.github.monadrome.parallelinscope` 和 `io.github.monadrome.queues` 的公开 API。
  不得借用库的包名访问包私有的执行内核。

在 `demo/` 内检查依赖和边界。

```bash
mvn dependency:tree
mvn clean compile
mvn test -Dtest=ArchitectureConstraintsTest
mvn test
```

编译器检查可见性。[架构测试](src/test/java/demo/ArchitectureConstraintsTest.java)
检查主源码包名及已移除的旧包导入。依赖方向还需核对 [POM](pom.xml) 和依赖树。
