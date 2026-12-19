# 按问题选示例

先按[示例工程](../../../README.md)安装当前版本。在仓库根目录运行单个测试，例如
`mvn -f demo/pom.xml -Dtest=G5_BatchHttpCallsTest test`。

| 场景 | 可运行测试 | 观察要点 |
|---|---|---|
| 批量调用 | [QuickStart](../../../src/test/java/demo/article/QuickStartTest.java) · [BatchBestPractices](../../../src/test/java/demo/article/BatchBestPracticesTest.java) · [H1](../../../src/test/java/demo/article/H1_NullEmptyInputTest.java) | 区分空输入、集合中的空元素和返回 null 的成功结果。 |
| HTTP 与数据库分片 | [G5](../../../src/test/java/demo/article/G5_BatchHttpCallsTest.java) · [G6](../../../src/test/java/demo/article/G6_BatchDbQueryTest.java) | 分片结果按输入顺序返回，片内顺序由查询决定。还要限制所有请求共享的连接数。 |
| 等待超时后仍在执行 | [D1](../../../src/test/java/demo/article/D1_GetTimeoutStillRunningTest.java) · [D2](../../../src/test/java/demo/article/D2_LateBindRaceConditionTest.java) · [A2](../../../src/test/java/demo/article/A2_NestedCancelPropagationTest.java) | 等待超时不保证任务退出。嵌套调用共享截止时间，下游客户端也要设置超时。 |
| 忙循环不响应取消 | [A1](../../../src/test/java/demo/article/A1_CancelTrueInvalidTest.java) · [G3](../../../src/test/java/demo/article/G3_CheckpointsCooperativeCancelTest.java) · [A3](../../../src/test/java/demo/article/A3_LeanVsFatExceptionTest.java) | 先确认任务进入循环再取消。对比中断、检查点和取消异常的堆栈成本。 |
| 请求上下文丢失 | [B1](../../../src/test/java/demo/article/B1_MdcContextLostTest.java) · [B2](../../../src/test/java/demo/article/B2_FunctionSignatureBloatTest.java) | 权限判断所需的租户宜显式传入。普通 ThreadLocal 和 MDC 不会自动传播，使用后要恢复原绑定。 |
| 嵌套调用阻塞 | [C1](../../../src/test/java/demo/article/C1_ThreadPoolDeadlockTest.java) · [C2](../../../src/test/java/demo/article/C2_CachedVsFixedPoolTest.java) · [G4](../../../src/test/java/demo/article/G4_NamedExecutorPoolTest.java) | 按名称定位物理线程池，检查外层任务是否占满了内层任务所需的线程。 |
| 队列积压 | [E1](../../../src/test/java/demo/article/E1_QueueFloodingTest.java) · [E2](../../../src/test/java/demo/article/E2_SubmitterPoolOffloadingTest.java) · [F1](../../../src/test/java/demo/article/F1_CpuTaskQueuingTest.java) | 任务体内的信号量无法限制已入队的任务。观察提交窗口怎样随任务完成而补位。 |
| 统计耗时与结果 | [G1](../../../src/test/java/demo/article/G1_CompletionFutureMonitoringTest.java) · [G2](../../../src/test/java/demo/article/G2_BatchResultReportTest.java) | 等待时间包含等待窗口空位的时间。退出快照可能缺失，统计总数要用终止分类计数。 |

## 怎样读测试

先找任务开始的同步点，再看何时触发失败或取消，最后读断言。
例如 G5 比较了等待全部请求的 `CompletableFuture.allOf` 和默认快速失败的批次。
取消其他请求后，连接何时释放仍取决于客户端。不要把已耗尽的预算转换成表示无限等待的零超时。

[批次与任务组](../../../../docs/zh/user-guide.md#batch) ·
[协作式取消](../../../../docs/zh/reference/cooperative-cancellation.md) ·
[诊断](../../../../docs/zh/reference/diagnostics.md) ·
[测试自己的代码](../../../../docs/zh/testing/testing-your-code.md)
