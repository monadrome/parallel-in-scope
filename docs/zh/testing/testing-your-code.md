# 测试使用本库的代码

想了解库自身怎样验证并发保证，请看[验证设计](verification-design.md)。

## 测试 timeout

通过组件配置传入短超时，让桩等待取消。模拟时钟无法控制实际阻塞的调用，
如果生产环境误用停止的时钟，同步调用还可能无法返回。

```java
final class PriceService {
    static final String UNKNOWN = "unknown";

    private final Par par;
    private final PriceClient client;
    private final BatchOptions options;

    PriceService(Par par, PriceClient client, BatchOptions options) {
        this.par = par;
        this.client = client;
        this.options = options;
    }

    String price(String sku) throws ExecutionException {
        ImmediateResult<String> result = par.batch(options)
                .map(Collections.singletonList(sku), client::fetch)
                .runAll()
                .results().get(0);
        return result.successful() ? result.valueOrThrow() : UNKNOWN;
    }
}

@Test
void fallsBackWhenTheClientHangs() throws ExecutionException {
    PriceClient hanging = sku -> {
        Checkpoints.checkAwait(new CountDownLatch(1));
        throw new AssertionError("released");
    };
    PriceService service = new PriceService(
            runtime.defaultPar(), hanging, BatchOptions.timeout("price", Duration.ofMillis(50)));

    assertEquals(PriceService.UNKNOWN, service.price("sku-1"));
}
```

- 断言降级值，若需确认归因，再查 `CANCELLED` 和 `DEADLINE_EXCEEDED`。调度会影响耗时。
  [迟到的异常](../reference/cooperative-cancellation.md#logging-after-cancellation)与结果分开检查。
- 用 `Checkpoints.checkAwait` 让桩在取消后释放线程。若要确认桩已启动，在桩内触发第二个 latch，
  调用方等待该信号。休眠无法保证先后顺序。

## 断言执行已经退出

超时时默认清理预算已经耗尽。若还要用 `executionExitConfirmed()` 断言直接任务均已退出，显式指定等待上限。

```java
BatchOptions options = BatchOptions.timeout("price", Duration.ofMillis(50))
        .closeGrace(Duration.ofSeconds(1));
```

## 读取剩余预算的逻辑

若剩余不足一秒就跳过可选调用，可通过接口传入固定预算来测试这个分支。

```java
interface Budget {
    Optional<Duration> remaining();
}

Budget production = Checkpoints::remaining;
Budget almostExpired = () -> Optional.of(Duration.ofMillis(10));
```

## 只消费结果的代码

单测可在应用接口后封装 `Par`，让替身直接返回固定结果。保留一个真实 `Par` 的超时测试来验证配置。

```java
ImmediateResult<String> timedOut = ImmediateResult.cancelled(
        CancellationReason.deadlineExceeded(), new TimeoutException("stub"));
```

## 验证批次报告 <a id="batch-reports"></a>

<!-- mkdocs-redirects appends the old fragment after #batch-reports. -->
<a id="batch-reports#taskbatchresult"></a><a id="batch-reports#1"></a><a id="batch-reports#2"></a><a id="batch-reports#3"></a>

用固定的 `ImmediateResult` 做精确单测。内部测试可以观察尚未完成的 future，
公开的 `TaskBatchResult` 始终只读冻结结果。

<a id="batch-reports#31"></a><a id="batch-reports#5"></a>

| 输入 | 断言 |
|---|---|
| 空批次 | 计数为空、`failedTaskResult()` 为空、摘要为空字符串 |
| 全部成功 | `SUCCESS:N`，没有首个失败 |
| 一个成功、两个失败、一个取消 | 计数总和等于输入数。按输入顺序选首个 `FAILED`，保留原异常对象 |
| 仅取消或超时 | `CANCELLED` 及相应原因，没有失败项 |

<a id="batch-reports#_2"></a>

计数表不可修改，重复读取不变，公开结果没有 `RUNNING`。先检查结构化结果，再完整比对 `reportString()`，
包括枚举顺序和首个失败的消息。业务代码直接读结构化结果。

<a id="batch-reports#32-demo"></a><a id="batch-reports#4"></a><a id="batch-reports#_1"></a><a id="batch-reports#sleep"></a><a id="batch-reports#64"></a>

在[快速失败集成测试](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/src/test/java/demo/article/G2_BatchResultReportTest.java)
中，让一个任务发出已进入的信号后阻塞，另一个收到信号后抛出指定异常。
验证计数总和、原始异常身份、阻塞及未提交的任务被取消。未同步的任务可能在取消前完成。
吞掉异常返回降级值会被计为成功。

<a id="batch-reports#6"></a>

报告变更时，同步更新状态矩阵、文本顺序、API 文档和集成场景。核心单测检查内部细节，示例只用公开 API。
主项目和示例都运行 `mvn clean test`，重复运行受控并发用例。遇到偶发失败先修正同步关系，不用休眠或重试掩盖。
