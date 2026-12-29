# parallel-in-scope 文档 <a id="_4"></a>

用 **0.7.0-SNAPSHOT** 跑通[五分钟示例](user-guide.md#quickstart)。
使用已发布的 **0.6.0** 请看[稳定版快速上手](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/quickstart.md)
或[稳定版指南](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/user-guide.md)。

## 按需求阅读 <a id="api"></a><a id="api-细节"></a>

| 我想做什么 | 阅读 | 动手试试 |
|---|---|---|
| 限制下游并发 | [声明批次](user-guide.md#batch) · [限制提交](user-guide.md#submission-window) | [交互演示](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) |
| 合并多个调用或取最快的结果 | [批次汇总](user-guide.md#batch-combine) · [任务组](user-guide.md#task-group) · [竞速](user-guide.md#race-k) | [可运行示例](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/README.md) · [场景索引](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/docs/zh-CN/articles/scenarios.md) |
| 读取结果和处理失败 | [任务结局](user-guide.md#task-future-attribution) · [空值](user-guide.md#nullability) | [验证批次报告](testing/testing-your-code.md#batch-reports) |
| 处理超时和卡住的任务 | [协作式取消](reference/cooperative-cancellation.md) · [诊断](reference/diagnostics.md) | [故障模拟器](https://monadrome.github.io/parallel-in-scope/failure-simulator.html) |
| 接入业务服务 | [注册线程池](reference/diagnostics.md#executor-registration) · [集成配方](recipes.md) | [Spring、Sentinel 和 Resilience4j](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.md) |
| 让 AI 在应用里使用本库 | [安装技能](#agent-skill) | [测试改动](testing/testing-your-code.md) |

## 评估这个库 <a id="_3"></a><a id="测试与证据"></a>

| 问题 | 从这里开始 |
|---|---|
| 库能保证什么？ | [设计哲学](design/philosophy.md) · [验证方法](testing/verification-design.md) · [审查案例](testing/verification-design.md#review-case) |
| 重试和超时由谁控制？ | [失败、重试与超时](design/idea-graveyard.md#failure-and-timeouts) · [测试自己的代码](testing/testing-your-code.md) |
| 什么时候需要适配器或其他框架？ | [任务组合](design/idea-graveyard.md#composition) · [框架集成](design/idea-graveyard.md#integrations) |
| 哪些决策交给线程池？ | [并发与排队](design/idea-graveyard.md#concurrency) · [监控与诊断](design/idea-graveyard.md#observability) |
| 想看完整流程？ | [架构与数据链路](visuals/parallel-in-scope-architecture.html) · [可视化使用指南](visuals/parallel-in-scope-user-guide.html) |

## 版本变更（Changelog） <a id="upgrades"></a><a id="0x"></a>

破坏性变更见[更新日志](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/CHANGELOG.md)。
旧版迁移指南按目标版本查阅：[v0.2](migration-v0.2.md)、[v0.3](migration-v0.3.md)、[v0.4](migration-v0.4.md)。

## AI 编程技能安装 <a id="agent-skill"></a>

[use-parallel-in-scope 技能](https://github.com/monadrome/parallel-in-scope/tree/dev/v0.7.0/skills/use-parallel-in-scope)帮助编程助手在你的 Java 应用里选择并发模式并验证结果。助手会先检查目标模块实际解析出的依赖版本。使用 0.6.0 的应用无需升级到快照版。

仅当本地副本包含 `skills/use-parallel-in-scope/SKILL.md` 时才可跳过此步。
`v0.6.0` 标签下没有该技能。请在应用目录外将技能源码克隆到单独的目录，保留原有副本。

```sh
git clone --depth 1 --branch dev/v0.7.0 https://github.com/monadrome/parallel-in-scope.git "$HOME/pis-skill-source"
```

准备好本库 `dev/v0.7.0` 分支的本地副本。以 Codex 为例，在应用根目录运行以下命令，若克隆位置不同，请调整 `source_dir`。

```sh
source_dir="$HOME/pis-skill-source/skills/use-parallel-in-scope"
mkdir -p .agents/skills
test ! -e .agents/skills/use-parallel-in-scope && cp -R "$source_dir" .agents/skills/
```

一起保留 `SKILL.md`、`references/` 和 `agents/`。若目标目录已存在，请先比较两个目录的内容。复制完成后，在应用中开启新会话。安装技能只添加使用说明，Java 依赖仍由应用的构建配置决定。

说明所在模块、已有代码和必须保持的行为。例如：

> $use-parallel-in-scope 在订单模块复用现有的 HTTP 线程池查询账户。每批最多八个查询在途，保留输入顺序和每一项的失败信息。添加请求乱序完成的测试。
