# parallel-in-scope 文档 <a id="_4"></a>

从[5 分钟快速上手](user-guide.md#quickstart)开始使用稳定版 `0.6.0`。
[使用指南](user-guide.md)的其余章节和 API 参考跟随开发分支。

## 使用指南

- [批次](user-guide.md#batch) · [任务组](user-guide.md#task-group) · [集成配方](user-guide.md#integration-recipes)
- [可运行示例](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/README.md) ·
  [批量调用实践](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/docs/zh-CN/articles/BATCH-best-practices.md) ·
  [文章索引](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/docs/zh-CN/README.md) ·
  [Resilience4j、Sentinel 和 Spring 示例](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.md)

## API 与契约参考

- [执行器注册](reference/executor-registration.md) · [滑动窗口](user-guide.md#submission-window)
- [协作式取消](reference/cooperative-cancellation.md) · [诊断与观测](reference/diagnostics.md)
- [空值注解](reference/nullability-annotations.md)

## 实现原理与设计决策

[设计哲学](design/philosophy.md) · [不提供的功能及替代方案](design/idea-graveyard.md) ·
[架构与数据链路](visuals/parallel-in-scope-architecture.html) · [可视化使用指南](visuals/parallel-in-scope-user-guide.html)

## 测试与案例

[并发保证是怎样验证的](testing/verification-design.md) ·
[测试超时与结果](testing/testing-your-code.md) · [并发审查误报复盘](case-studies/ai-concurrency-review-false-positive.md)

## 版本变更 <a id="upgrades"></a><a id="0x"></a>

破坏性变更见[更新日志](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/CHANGELOG.md)。
