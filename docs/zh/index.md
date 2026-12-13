# parallel-in-scope 文档 <a id="_4"></a>

[快速上手](quickstart.md)和[线上站点](https://monadrome.github.io/parallel-in-scope/zh/)适用于 `0.6.0`。
具体行为见[使用指南](user-guide.md)和 API 参考。

了解如何[取前 k 个成功结果](user-guide.md#race-k)、[登记取消回调](reference/cooperative-cancellation.md#on-cancellation)，
也可以用[交互式故障模拟器（英文）](https://monadrome.github.io/parallel-in-scope/failure-simulator.html)观察取消过程。

## 使用指南

- [批次](user-guide.md#batch) · [任务组](user-guide.md#task-group) · [集成配方](user-guide.md#integration-recipes)
- [可运行示例](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/demo/README.md) ·
  [批量调用实践](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/demo/docs/zh-CN/articles/BATCH-best-practices.md) ·
  [文章索引](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/demo/docs/zh-CN/README.md) ·
  [Resilience4j、Sentinel 和 Spring 示例](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/integrations/README.md)

## API 与契约参考

- [执行器注册](reference/executor-registration.md) · [滑动窗口](user-guide.md#submission-window)
- [协作式取消](reference/cooperative-cancellation.md) · [诊断与观测](reference/diagnostics.md)
- [空值注解](reference/nullability-annotations.md)

## 实现原理与设计决策

[设计哲学](design/philosophy.md) · [不提供的功能及替代方案](design/idea-graveyard.md) ·
[架构与数据链路](visuals/parallel-in-scope-architecture.html) · [可视化使用指南](visuals/parallel-in-scope-user-guide.html)

## 测试与案例

[测试超时与结果](testing/testing-your-code.md) · [并发审查误报复盘](case-studies/ai-concurrency-review-false-positive.md)

## 0.x 升级指南 <a id="upgrades"></a>

从当前版本对应的指南开始，后续破坏性变更及迁移方式见 [CHANGELOG](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/CHANGELOG.md)。

[0.1 到 0.2](migration-v0.2.md) · [0.2 到 0.3](migration-v0.3.md) · [0.3 到 0.4](migration-v0.4.md)
