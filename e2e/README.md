# 端到端指标验证

[English](README.en.md)

示例在本机回环地址的随机端口启动报价服务和下游服务，并提供 Prometheus 抓取端点。
它使用本地安装的 JAR 和公开 Java API，打印最后一个请求的响应后关闭两个服务。

## 运行示例

在仓库根目录使用 Maven 和 JDK 25，先安装核心库和
[Micrometer 适配器](../micrometer/README.md)，再独立运行 E2E 测试和示例。

```sh
mvn -B -ntp -Dmaven.test.skip=true -Dmaven.javadoc.skip=true clean install
mvn -B -ntp -f micrometer/pom.xml clean install
mvn -B -ntp -f e2e/pom.xml clean test
mvn -q -f e2e/pom.xml compile exec:java
```

也可以按顺序传入本机 GET 路径。每次启动都会重新计数。只想查看业务响应时，去掉 `/metrics` 即可。

```sh
mvn -q -f e2e/pom.xml compile exec:java \
  -Dexec.args="/checkout/offline/1 /checkout/book/8 /checkout/pen/12 /metrics"
```

## 计算购物车总价或检查库存

[Storefront](src/main/java/e2e/Storefront.java) 只提供试算，不扣减库存。
书的单价为 10，库存为 7。笔的单价为 3，库存为 12。
查询 `offline` 的价格会收到 HTTP 503，库存查询仍然成功。
命令行客户端和应用都使用本机回环地址，跳过 HTTP 代理。Java 8 仍可能查询
SOCKS 设置。使用 SOCKS 时，请确保回环地址走直连。

| GET | 响应 | 执行过程 |
| --- | --- | --- |
| `/cart/book,pen,book,pen` | 200 `prices=[10, 3, 10, 3] total=26` | 两个并发名额处理四次价格查询，汇总时保留顺序和重复项。 |
| `/cart/offline,pen,book,pen` | 502 `cart unavailable` | 三次价格查询成功，不返回部分商品的总价。 |
| `/checkout/book/3` | 200 `quantity=3 total=30` | 任务组用类型化键读取价格和库存，合并得到报价。 |
| `/checkout/book/8` | 409 `insufficient stock available=7` | 库存不足，但任务组和合并任务都成功完成了判断。 |
| `/checkout/offline/1` | 502 `checkout unavailable` | 价格查询失败，库存查询成功，合并任务未启动。 |

购物车接受 1 至 8 个用逗号分隔的商品名。结算数量为 1 至 99，不带前导零。
商品或数量无效时，服务在创建作用域前返回 400。两个操作都使用 `AWAIT_ALL`。
单次查询失败不影响其他查询。作用域最先记录的取消原因决定了合并任务的取消原因。
若依赖失败引发的取消先生效，原因为 `aborted_by_fail_fast`。若超时取消先生效，
即使所有查询都已结束，原因仍为 `deadline_exceeded`。
合并任务未启动时，`pis_task_never_started_total` 和 `pis_task_untimed_total` 各增加一次，不产生耗时样本。
购物车的四个商品加上合并任务共五项，计入 `combined_batch` 的 `5-16` 规模区间。

## 对比其他路径

| GET | 响应 | 指标变化 |
| --- | --- | --- |
| `/batch` | 200 `10,7` | 一个批次成功，两个元素成功。 |
| `/mixed` | 502 `quote unavailable` | 下游返回 503 导致批次失败，仍能看到一个成功元素。 |
| `/race` | 200 `10` | 一个候选胜出，另一个因 `quorum_reached` 取消，且有一次退出未确认。 |
| `/metrics` | 200 Prometheus 文本 | 当前服务实例的累计计数。 |

[MetricsApplication](src/main/java/e2e/MetricsApplication.java) 在启动时启用耗时统计，
通过 `withReasons()` 一次性绑定注册表。操作标签只有 `quote`、`replica`、`cart`、
`checkout` 和兜底的 `other`。商品和数量都不会成为标签。
默认运行包含上表中的购物车成功示例和三种结算示例。可用 `-Dexec.args` 尝试购物车失败场景。

竞速时，慢副本停在清理阶段，直到结果冻结。关闭宽限期为零，因此返回时慢副本已启动，
但缺少最终观测。只有赢家贡献耗时样本。慢副本使 `pis_task_observation_missing_total`
和 `pis_task_untimed_total` 各增加一次。释放慢副本后，退出未确认的计数保持不变。

[HTTP 测试](src/test/java/e2e/MetricsE2ETest.java) 核对所有非零结果计数器、
耗时样本数和总耗时。对于有耗时样本的任务，提交前后的两段等待耗时之和等于总等待耗时。
Prometheus 通过 `_seconds_count` 和 `_seconds_sum` 输出样本数和总耗时。
[多运行时测试](src/test/java/e2e/MultipleRuntimesTest.java) 验证共享注册表的运行时分别输出各自的指标。

要验证本地安装的其他核心库版本，构建适配器和 E2E 项目时都传入
`-Dparallel-in-scope.version=VERSION`。适配器版本跟随当前代码。
