# 协作式取消（Cooperative Cancellation） <a id="_1"></a>

取消结果落定时，任务代码可能仍在运行。批次的 `runAll()` 等所有结果确定，尝试有界清理后冻结结果。
用 `unexitedExecutions()` 查看尚未确认退出的直接任务。

## `Par` 如何取消任务 <a id="_2"></a><a id="_3"></a>

| 取消到达时 | 框架的响应 |
|---|---|
| 任务还在[滑动窗口](../user-guide.md#submission-window)外 | 每个 future 已绑定取消关系，提交循环停止接纳后续任务 |
| 用户代码尚未开始 | 入口检查点跳过已取消的任务 |
| 任务正在执行 | 向执行线程请求中断。计算循环需要检查点，I/O 可能还需要客户端超时或[中止操作](#on-cancellation) |
| `Checkpoints` 适配器正在等待 | 等待受截止时间限制，其他取消也会唤醒适配器 |

## 在 CPU 密集型任务中插入检查点 <a id="cpu-checkpoint"></a><a id="checkpoint"></a><a id="_4"></a>

长循环每隔一段检查一次，也可以在耗时阶段之间、递归入口或昂贵的 I/O 前检查。
短函数通常只需框架的入口检查。

```java
for (int i = 0; i < items.size(); i++) {
    if (i % 1000 == 0) {
        Checkpoints.checkpoint();
    }
    process(items.get(i));
}
```

作用域取消或超时时，`Checkpoints.checkpoint()` 抛出 `LeanCancellationException`，
作用域外不做任何事。`rawCheckpoint()` 还响应线程中断，即使在作用域外也会检查并保留中断标志。

检查点可能先于定时器发现共享期限已到。等它抛出异常时，这条调用路径上的作用域已能识别取消。
它不会等待同伴，也不会执行已有的中止操作。其他任务可能还在等通知。

## 用 `remaining()` 限制客户端超时 <a id="client-budget"></a>

`Checkpoints.remaining()` 读取当前任务受各级父作用域限制后的剩余时间。
作用域外返回空 `Optional`，截止后为 `Duration.ZERO`，继承到无截止时间时为
`Duration.ofNanos(Long.MAX_VALUE)`。它不触发取消，不因取消抛异常，也不修改中断标志。
即使还有时间，同伴也可能已经失败，所以仍要检查取消。

以下组成员最多等待两秒。客户端只接受整毫秒，而且零表示无限等待，因此不足一毫秒就不发起请求。

```java
.par(TaskKey.<User>named("user"), ioPar, () -> {
    Duration limit = Duration.ofSeconds(2);
    Duration budget = Checkpoints.remaining()
            .filter(time -> time.compareTo(limit) < 0)
            .orElse(limit);
    Checkpoints.checkpoint();
    if (budget.compareTo(Duration.ofMillis(1)) < 0) {
        throw new TimeoutException("less than one millisecond left");
    }
    return fetchWithBudget(id, budget);
})
```

截止时间已过时，检查点会响应取消。还剩不足一毫秒的正预算时，显式抛出的
`TimeoutException` 属于业务代码失败。

## 在 catch 块中保留取消

```java
global.par(ParId.of("myExecutor")).batch(options)
        .map(items, item -> {
            try {
                return riskyOperation(item);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while loading item", e);
            } catch (IOException e) {
                Checkpoints.propagateCancellation(e);
                log.error("failed", e);
                return defaultValue;
            }
        })
        .runAll()
        .orThrow();
```

本例只降级可恢复的 I/O 失败，取消异常直接越过 catch。`propagateCancellation` 重新抛出取消异常
或已提交的 scope 取消；它不负责普通 `InterruptedException` 的标志恢复。Function 须如上恢复标志
并以原异常为 cause 转译；组成员的 Callable 可以直接抛出受检中断异常。

## `Checkpoints` 如何限制等待 <a id="_5"></a><a id="checkpointschecksleep-threadsleep"></a>

需要休眠时用 `Checkpoints.checkSleep(Duration.ofSeconds(1))` 或
`Checkpoints.checkSleep(1, TimeUnit.SECONDS)`。所有阻塞适配器进入时先检查取消，
并自行将等待限制在作用域截止时间内，即使定时器延迟也有效。

| 适配器 | 最多等待 | 截止时间结束等待时 |
|---|---|---|
| 不带超时：`checkTake`、`checkPut`、`checkGet(future)`、`checkAwait(latch)`、`checkJoin(thread)`、`checkAwaitTermination(executor)` | 剩余截止时间 | 抛出 `LeanCancellationException`；任务结果为 `DEADLINE_EXCEEDED` |
| `checkSleep(duration)` | `duration` 与剩余截止时间中较短者 | 若截止时间提前结束睡眠则抛出 |
| 带超时：`checkTryLock`、`checkTryAcquire`、`checkAwait(…, timeout)`、`checkGet(…, timeout)`、`checkJoin(…, timeout)`、`checkAwaitTermination(…, timeout)` | 你的超时与剩余截止时间中较短者 | 返回原本的超时结果（`false`、`TimeoutException` 或线程仍存活）。截止时间会被记录，下一个检查点抛出 |

例如，循环重试 `checkTryLock` 时，若截止时间结束了本次等待，本次得到 `false`，
下次调用就会抛异常。等待期间遇到其他取消，即使带超时的适配器也会被唤醒并抛出
`LeanCancellationException`。作用域外没有截止时间限制，但适配器仍会转换中断并恢复中断标志。

## 用 `onCancellation` 停止不响应中断的调用 <a id="on-cancellation"></a>

如果 socket 读、JDBC 查询或同步 HTTP 调用不响应中断，用 `Checkpoints.onCancellation`
登记资源或中止操作，同时保留客户端超时。该 API 仍为 beta，后续 0.x 版本可能调整。

```java
Call call = client.newCall(request);                  // OkHttp
try (Checkpoints.Registration abort = Checkpoints.onCancellation(call::cancel);
     Response response = call.execute()) {
    return parse(response);
}
```

```java
try (Statement statement = connection.createStatement();
     Checkpoints.Registration abort = Checkpoints.onCancellation(statement);
     ResultSet rows = statement.executeQuery(sql)) {
    return readAll(rows);
}
```

中止操作必须**让后续调用也无法启动**。取消可能恰好在 `execute()` 之前到达，
若驱动的 `Statement.cancel()` 只能停止正在执行的查询，就会漏掉这次取消。
中止操作要能与调用安全并发，且必须快速、非阻塞。它可能在处理超时的工作线程、
同伴任务、完成 `cancelOn` 的线程或竞速获胜者上执行。缓慢的操作会拖延其他中止操作和中断。

- 任何取消源都可以触发中止，每次登记最多触发一次。即使竞速成功，未完成的候选任务也会被取消。
- 登记与取消并发时，中断可能先到。登记线程会再次检查取消状态，可能在返回前自行执行中止操作。
- 同一线程上的嵌套调用先超时，外层取消仍可先执行内层待处理的中止操作，再中断线程。
  两个线程各自负责的通知可能并发执行。
- 登记时若已经取消或超时，立即在当前线程中止并正常返回。作用域外不登记。
- 关闭登记或任务执行结束即解除登记，已开始的中止操作仍可继续。中止本身抛出的异常记为 `DEBUG`，不改变结果。

例如，读取途中关闭 socket，读操作可能只返回半条响应，却没有抛出异常。
**本次执行的中止操作一旦开始**，随后返回的值或抛出的 `Exception` 都按取消处理。
`Error` 仍算失败。中止前普通返回值（包括 `null`）仍可先结算为成功。
仅登记中止操作不改变结果。任务一旦结算为取消，后续结果就不能再改写它。

## 取消后的 `DEBUG` 和 `WARN` 日志 <a id="logging-after-cancellation"></a>

取消已经落定任务之后，执行再抛出异常时已没有结果可承载；内核在 `ExecutionPhaseHintFuture` 的
logger 上记录 `task '<name>' failed after cancellation` 并附原异常。级别按异常来源决定，不按类型：

| 迟到异常（无 suppressed） | 级别 |
|---|---|
| `Checkpoints` 读到已提交的取消后抛出 | `DEBUG` |
| `onCancellation` 中止已执行过的执行所抛出的任何异常 | `DEBUG` |
| 本次运行中内核的取消中断唤醒 JDK 阻塞调用而抛出的原始 `InterruptedException` | `DEBUG` |
| 其他：用户自建的 `CancellationException` / `LeanCancellationException`、包装后的异常、非内核引起的 `InterruptedException`、任何业务失败 | `WARN` |

带 suppressed 的迟到异常（典型是 try-with-resources 中 `close()` 失败）一律 `WARN`，并附带
suppressed。日志级别不改变结果：取消次数读 `terminationKindCounts()` 或 `TaskTermination`，不要数告警条数。

scope 未取消时被中断的 `Checkpoints` 阻塞适配器抛出同一类型的 `LeanCancellationException`，cause 为
`InterruptedException`，任务结果为 FAILED(USER_CODE_FAILURE)：单凭中断无法知道是谁发出的。

## 用 `CancellationReason` 查找取消来源 <a id="cancellation-sources"></a><a id="_6"></a>

分别读取作用域结果和[单项 `ImmediateResult`](../user-guide.md#read-outcome) 的 `termination()`。
同一次取消，作用域和任务可能报告不同的 `CancellationReason.Kind`。下表只列出受该事件影响的任务，已确定的结果保持不变。

| 发生了什么 | 作用域结局 | 任务结局 |
|---|---|---|
| [`cancelOn` 信号](../user-guide.md#request-cancellation)以任意方式完成，率先触发取消 | `CANCELLED_BY_CALLER` | 被作用域取消的任务记为 `CANCELLED_BY_PARENT_SCOPE`。 |
| 父作用域因超时以外的原因取消嵌套作用域 | `CANCELLED_BY_PARENT_SCOPE` | `CANCELLED_BY_PARENT_SCOPE` |
| 作用域先确认了超时，包括继承的超时 | `DEADLINE_EXCEEDED` | `DEADLINE_EXCEEDED` |
| 调用 `runAll()` 时，`FAIL_FAST` 下映射函数或组成员失败 | `FAILED` | 该任务保留失败。因快速失败而取消的同伴记为 `ABORTED_BY_FAIL_FAST`，包括尚未提交的任务。 |
| `FAIL_FAST` 下收养的 future 被直接取消 | `CANCELLED_BY_MEMBER` | 该成员记为 `CANCELLED_BY_CALLER`，被组取消的同伴记为 `CANCELLED_BY_PARENT_SCOPE`。 |
| `AWAIT_ALL` 下映射函数或组成员失败，或收养的 future 被直接取消 | 有失败时为 `FAILED`，只有成员被直接取消时为 `CANCELLED_BY_MEMBER` | 该任务保留失败或直接取消的 `CANCELLED_BY_CALLER`，同伴继续执行。若最后一个成员结算时作用域仍活跃，跳过的汇总记为 `ABORTED_BY_FAIL_FAST`。 |
| [竞速](../user-guide.md#race-k)中有候选失败，但仍有可能凑齐 `k` 个成功 | 尚未决定 | 该候选保留失败，其他候选仍可胜出。 |
| 竞速凑齐 `k` 个成功并胜出 | `SUCCESS` | 因胜出而取消的剩余候选记为 `QUORUM_REACHED`。 |
| 某个候选未成功，导致凑不齐 `k` 个成功 | 该候选的失败或取消 | 因此取消的其余候选记为 `ABORTED_BY_FAIL_FAST`。 |

每个作用域都以自己最先确认的决定为准。父级已经超时，内层仍可能在收到通知前完成或凑齐竞速所需的成功数。
仅仅走到截止时间不会改变结果。普通批次和任务组[优先报告已记录的失败](../user-guide.md#scope-termination)。
没有失败但有成员被直接取消时，组按声明顺序指明第一个这样的成员。
即使使用 `AWAIT_ALL`，[批次提交被拒绝](../user-guide.md#join-policy)也可能使后续提交停止。

中断等待 `runAll()` 或 `raceK(k)` 的调用线程不会取消执行，等待结束恢复中断标志。
`asFuture().cancel(...)` 始终返回 false。

## 嵌套调用 `runAll()` 时的取消传播 <a id="_7"></a><a id="map"></a><a id="嵌套-map-中的取消传播"></a>

```text
外层批次 ["A", "B", "C"]
  ├── A → 内层批次 [1, 2, 3]
  ├── B → 抛出异常
  └── C → 内层批次 [4, 5, 6]
```

默认 `FAIL_FAST` 下，若 B 先失败，外层批次报告 B 的失败。A、C 若因此取消，
记为 `ABORTED_BY_FAIL_FAST`。内层批次接受该取消时记为 `CANCELLED_BY_PARENT_SCOPE`。
阻塞 I/O 能否及时退出仍取决于客户端。

业务代码把一个任务的 `CancellationException` 或 `InterruptedException` 传给另一个任务，
不会一并传递取消。若组成员抛出这个异常，结算时该成员和它的组都尚未确认取消，
组就会记录业务失败，还可能触发 `FAIL_FAST`。重试前请查看 `termination()`。
