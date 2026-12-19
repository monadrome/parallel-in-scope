# parallel-in-scope 文档 <a id="_4"></a>

用 **0.6.0** 跑通[五分钟示例](user-guide.md#quickstart)。已发布的 API 见[稳定版指南](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/user-guide.md)。
本书其余内容跟随 **0.7.0-SNAPSHOT**。

## 按需求阅读

| 我想做什么 | 阅读 | 动手试试 |
|---|---|---|
| 限制下游并发 | [批次窗口](user-guide.md#submission-window) | [交互演示](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) |
| 合并多个调用或取最快的结果 | [任务组](user-guide.md#task-group) · [竞速](user-guide.md#race-k) | [可运行示例](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/README.md) · [场景索引](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/docs/zh-CN/articles/scenarios.md) |
| 处理超时和卡住的任务 | [协作式取消](reference/cooperative-cancellation.md) · [诊断](reference/diagnostics.md) | [故障模拟器](https://monadrome.github.io/parallel-in-scope/failure-simulator.html) |
| 接入业务服务 | [注册线程池](reference/executor-registration.md) · [集成配方](recipes.md) | [Spring、Sentinel 和 Resilience4j](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.md) |
| 让 AI 在应用里使用本库 | [安装技能](agent-skill.md) | [测试改动](testing/testing-your-code.md) |

## API 细节

读取返回值时，参阅[结果](user-guide.md#task-future-attribution)和[空值注解](reference/nullability-annotations.md)。

## 评估这个库

[设计哲学](design/philosophy.md) · [未采纳的方案](design/idea-graveyard.md) ·
[架构与数据链路](visuals/parallel-in-scope-architecture.html) · [可视化使用指南](visuals/parallel-in-scope-user-guide.html)

## 测试与证据

[并发保证是怎样验证的](testing/verification-design.md) · [测试自己的代码](testing/testing-your-code.md) ·
[AI 审查案例](case-studies/ai-concurrency-review-false-positive.md)

## 版本变更（Changelog） <a id="upgrades"></a><a id="0x"></a>

破坏性变更见[更新日志](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/CHANGELOG.md)。
