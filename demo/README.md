**中文** | [**English**](README.en.md)

# parallel-in-scope-demo

独立示例项目，演示如何使用 parallel-in-scope 并发工具库。当前代码和文章跟随 `0.5.0` 版本，可作为外部消费者示例。

## 快速开始

### 1. 编译项目

```bash
mvn install -DskipTests -Dmaven.javadoc.skip=true
mvn -f demo/pom.xml clean compile
cd demo
```

### 2. 运行示例

```bash
# 运行基础示例
mvn exec:java

# 运行特定示例
mvn exec:java -Dexec.mainClass=demo.basic.BasicParDemo
mvn exec:java -Dexec.mainClass=demo.basic.CancellationDemo
mvn exec:java -Dexec.mainClass=demo.advanced.DeadlockDetectionDemo
mvn exec:java -Dexec.mainClass=demo.integration.BatchProcessingDemo
```

### 3. 运行测试

```bash
mvn test
```

### 4. 使用脚本运行

```bash
chmod +x scripts/run-demos.sh
./scripts/run-demos.sh basic
./scripts/run-demos.sh all
./scripts/run-demos.sh test
```

## 示例列表

| 示例 | 包 | 说明 |
|------|-----|------|
| BasicParDemo | basic | Par.map() 基本用法 |
| CancellationDemo | basic | 任务超时取消机制 |
| DeadlockDetectionDemo | advanced | 线程池等待风险诊断 |
| BatchProcessingDemo | integration | 批量数据处理 |

## 架构约束

这个示例项目是完全独立的，只依赖 parallel-in-scope 构件，外加运行时作为 SLF4J provider 的 `slf4j-simple`，用来打印库的诊断日志；默认坐标解析为 `pom.xml` 中 `parallel-in-scope.version` 指定、从代码树根目录 `mvn install` 安装的本地构建。CI 在根项目 `install` 之后把刚构建的版本传给 demo，使 demo 始终验证当前代码树的构件，而不是 `pom.xml` 里可能落后的默认版本。

### 依赖方向

```
demo (消费者) → parallel-in-scope (发布版本)
```

### 包访问限制

**允许访问**：
- `io.github.monadrome.parallelinscope` (ParRuntime, Par, BatchOptions, TaskBatchResult, TaskGroupResult, ImmediateResult, GroupStart, GroupStep, GroupValues)
- `io.github.monadrome.queues` (independent general-purpose queues)

Cancellation, context, graph, and scheduling internals are package-private in the root package, so
consumer code cannot import them.

### 包命名约定

使用 `demo.*` 命名空间，禁止使用 `io.github.monadrome.parallelinscope.*`

## 添加新示例

1. 选择合适的包（basic/advanced/integration）
2. 创建新的 Java 类，使用 `demo.*` 包名
3. 只导入已发布的 public 类型
4. 添加对应的测试类
5. 更新 `scripts/run-demos.sh` 脚本

## 常见问题

### Q: 为什么不能访问内部包？

A: 内核类与 API 同包但使用 package-private 强制隐藏。示例只使用 public 类型，
因此不会绑定执行实现。

### Q: 如何更新依赖版本？

A: 修改 `pom.xml` 中的 `parallel-in-scope.version` 属性，或在命令行用
`-Dparallel-in-scope.version=<version>` 覆盖。CI 会传入根项目刚构建的版本，因此
demo 验证的是当前代码树的构件；本地手动构建时该属性仍需与根项目版本一致。

### Q: 如何验证架构约束？

A: 运行架构约束测试：
```bash
mvn test -Dtest=ArchitectureConstraintsTest
```

## 相关文档

- [Demo 文章索引](docs/zh-CN/README.md)
- [项目中文文档中心](../docs/zh/index.md)
- [parallel-in-scope 主项目](../README.md)
- [架构约束详细说明](architecture-constraints.md)
- [AGENTS.md](AGENTS.md)
