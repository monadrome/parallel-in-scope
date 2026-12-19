# 让 AI 编程助手使用 Parallel in Scope

[use-parallel-in-scope 技能](https://github.com/monadrome/parallel-in-scope/tree/dev/v0.7.0/skills/use-parallel-in-scope)帮助编程助手在你的 Java 应用里选择并发模式并验证结果。助手会先检查目标模块实际解析出的依赖版本。使用 0.6.0 的应用无需升级到快照版。

## 获取技能

仅当本地副本包含 `skills/use-parallel-in-scope/SKILL.md` 时才可跳过此步。
`v0.6.0` 标签下没有该技能。请在应用目录外将技能源码克隆到单独的目录，保留原有副本。

```sh
git clone --depth 1 --branch dev/v0.7.0 https://github.com/monadrome/parallel-in-scope.git pis-skill-source
```

## 在单个项目中安装

准备好本库 `dev/v0.7.0` 分支的本地副本。以 Codex 为例，在应用根目录运行以下命令，先把第一行替换为本地技能目录。

```sh
source_dir=/path/to/pis-skill-source/skills/use-parallel-in-scope
mkdir -p .agents/skills
test ! -e .agents/skills/use-parallel-in-scope && cp -R "$source_dir" .agents/skills/
```

一起保留 `SKILL.md`、`references/` 和 `agents/`。若目标目录已存在，请先比较两个目录的内容。复制完成后，在应用中开启新会话。安装技能只添加使用说明，Java 依赖仍由应用的构建配置决定。

## 描述具体目标

说明所在模块、已有代码和必须保持的行为。例如：

> $use-parallel-in-scope 在订单模块复用现有的 HTTP 线程池查询账户。每批最多八个查询在途，保留输入顺序和每一项的失败信息。添加请求乱序完成的测试。

| 需求 | 对应文档 |
|---|---|
| 允许部分成功 | [批次失败策略](user-guide.md#join-policy) |
| 任意两个副本答复即可 | [取前 k 个成功](user-guide.md#race-k) |
| 同时需要用户信息和库存 | [带类型的任务组](user-guide.md#task-group) |
| 请求超时，但缓存查询仍有其他调用方 | [取消权归属](recipes.md#shared-futures) |
| 超时后工作线程仍持有连接 | [协作式取消](reference/cooperative-cancellation.md) · [验证执行是否退出](testing/testing-your-code.md) |

也可以只让助手审查：“$use-parallel-in-scope 请检查这段超时逻辑，不要修改代码。谁能取消底层查询？什么时候可以释放连接？”

检查助手是否说明了实际依赖版本、失败处理有何变化，以及真正运行了哪些测试。[验证设计](testing/verification-design.md)解释了库自身的证据。应用仍需验证所用线程池和客户端的实际行为。
