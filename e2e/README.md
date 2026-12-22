# 端到端指标验证

[English](README.en.md)

在仓库根目录使用 Maven 和 JDK 25，先将核心库和
[Micrometer 适配器](../micrometer/README.md)安装到本地。E2E 项目独立构建，只使用公开 API。

```sh
mvn -B -ntp -Dmaven.test.skip=true -Dmaven.javadoc.skip=true clean install
mvn -B -ntp -f micrometer/pom.xml clean install
mvn -B -ntp -f e2e/pom.xml clean test
```

运行示例即可查看 HTTP 响应和 Prometheus 抓取结果。

```sh
mvn -q -f e2e/pom.xml compile exec:java
```

[MetricsApplication](src/main/java/e2e/MetricsApplication.java) 在本机回环地址的随机端口上启动应用和下游服务。
示例依次请求以下路径，打印响应后关闭两个服务，无需外部服务。

| GET | HTTP 响应 | 指标变化 |
| --- | --- | --- |
| `/batch` | 200 和 `10,7` | 一个批次成功，两个元素成功 |
| `/mixed` | 502 和 `quote unavailable` | 下游返回 503 导致批次失败，等待两次调用结束后仍能看到一个成功元素 |
| `/race` | 200 和 `10` | 一次竞速成功，一个候选胜出，另一个因 `quorum_reached` 取消，且有一次退出未确认 |
| `/metrics` | 200 和 Prometheus 文本 | 当前应用实例的累计计数 |

应用启动时启用 `recordStats("quote", "replica").recordTimings()`，通过 `withReasons()` 一次性绑定注册表。
两次报价贡献两份作用域和清理耗时样本、四份元素等待和执行耗时样本，规模区间 `2-4` 计数为二。
本例中，有观测的任务在提交前后的两段等待耗时分别由 `pis_task_pre_submission_duration` 和
`pis_task_dispatch_duration` 统计，两者之和等于 `pis_task_wait_duration` 的总耗时。
竞速时只有赢家贡献任务耗时。慢副本已经启动，返回时缺少最终观测，
`pis_task_observation_missing_total` 和 `pis_task_untimed_total` 各增加一次，
`pis_task_never_started_total` 保持为零。
Prometheus 通过 `_seconds_count` 和 `_seconds_sum` 输出样本数和总耗时。
抓取结果带有 `runtime="default"` 标签。
[多运行时测试](src/test/java/e2e/MultipleRuntimesTest.java)还验证了共享注册表的两个运行时分别输出各自的指标。

竞速时，慢副本会停在清理阶段，直到结果冻结。关闭宽限期设为零，因此返回时可以观察到一次未确认的退出。
释放慢副本后，计数保持不变。它记录的是返回时的观察结果，不能用来推算当前运行的任务数。

[测试](src/test/java/e2e/MetricsE2ETest.java) 通过 HTTP 检查响应和所有非零的 `pis_` 计数器、耗时样本数和总耗时。
示例运行一次后，两次报价请求合计有三个元素成功、一个失败。要验证本地安装的其他核心库版本，
构建适配器和 E2E 项目时都传入 `-Dparallel-in-scope.version=VERSION`。适配器版本跟随当前代码。
