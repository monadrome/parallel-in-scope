# 协作式取消（Cooperative Cancellation）


## 为什么需要“协作式”取消？

Java 的 `Thread.interrupt()` 只能中断**阻塞操作**（如 `Thread.sleep()`、`Object.wait()`、`BlockingQueue.take()` 等）。对于正在执行纯计算的 CPU 密集型代码，interrupt 信号不会产生任何效果——线程会一直运行直到计算结束。

parallel-in-scope 采用**协作式取消**模型：框架发出取消信号，任务代码在指定位置检查这个信号。这个检查动作称为 **checkpoint**。

如果任务一直执行纯计算，不经过 checkpoint，框架就无法让它提前结束。

## 框架自动做了什么

parallel-in-scope 在以下位置**自动插入**了 checkpoint 和取消响应：

| 位置 | 机制 | 你需要做什么 |
|---|---|---|
| 任务执行前 | `ScopedCallable` 在调用你的代码之前自动执行一次 `Checkpoints.checkpoint()` | 无需任何操作 |
| 执行运行期间 | 取消请求向 runner 投递中断 | 使用可中断操作或客户端超时；I/O 是否响应由客户端决定 |
| `Checkpoints` 适配器等待期间 | 等待在截止时间停止，并被其他任何取消唤醒 | 无需任何操作 |
| 滑动窗口提交循环 | `SlidingWindowSubmitter` 在每次提交前检查取消状态，发现取消后停止提交剩余任务 | 无需任何操作 |

## 滑动窗口准备与终态

每个元素在提交前就有完整的内部执行 future。取消和 deadline 绑定完成后才开始提交，
滑动窗口只决定 prepared task 何时进入线程池；没有 placeholder 或后续 delegate 绑定。
因此取消既能中断正在运行的任务，也能阻止尚未提交的任务开始。

`Par.map` 等待所有结果确定并尝试有界清理，返回冻结的 `ImmediateResult` 数据。
`unexitedExecutions()` 报告尚未确认退出的直接任务代码；取消终态不代表任务代码已经停止。

取消到来时，行为如下：
- **尚未开始的任务**会被自动跳过（预执行 checkpoint 拦截）。
- **正在运行的任务**收到中断请求；这不保证阻塞 I/O 会停止。
- **正在排队等待提交的任务**不会被提交。

## 你需要做什么：在 CPU 密集型代码中手动插入 Checkpoint

如果你的任务包含**纯计算循环**（没有 I/O 阻塞），框架无法自动中断它。你必须在合适的位置手动调用 checkpoint。

### 基本用法

```java
BatchOptions options = BatchOptions.timeout("my-task", Duration.ofSeconds(5)).parallelism(4);

global.par(ParId.of("myExecutor")).map(dataList, item -> {
    for (int i = 0; i < 1_000_000; i++) {
        // 每 1000 次迭代检查一次取消状态
        if (i % 1000 == 0) {
            Checkpoints.checkpoint();
        }
        heavyComputation(item, i);
    }
    return result;
}, options);
```

使用 checkpoint 时记住两点：
- **使用无参 `Checkpoints.checkpoint()`**：无条件检查当前 scope，不需要任务名，也不会因改名而失效。

两种 checkpoint 在**任务作用域之外**的行为不同：

| Checkpoint | 在作用域之外 | 取消时 |
|---|---|---|
| `Checkpoints.checkpoint()` | 静默 no-op | 抛 `LeanCancellationException` |
| `Checkpoints.rawCheckpoint()` | 可用——不需要作用域，同时响应线程中断标志 | 抛 `LeanCancellationException` |

`rawCheckpoint()` 响应中断但不消费它：抛出后中断标志保持设置，由线程所有者决定后续策略，与本类的阻塞适配器一致。

另有两个配套工具：

| 方法 | 用途 | 典型场景 |
|---|---|---|
| `Checkpoints.remaining()` | 读取当前作用域任务的剩余预算（`Optional<Duration>`）；作用域之外为空，deadline 已过时为零，无 deadline 时恰为 `Duration.ofNanos(Long.MAX_VALUE)` 哨兵。只读：不抛异常、不触发取消、不触碰中断标志 | 把真实预算传给下游客户端 |
| `Checkpoints.propagateCancellation(ex)` | 在 catch 块中重新抛出取消异常 | 需要区分处理"取消"和"其他异常"时 |

`remaining()` 让任务代码把真实预算交给下游调用，而不是维护一份独立的客户端 timeout：

```java
.par(TaskKey.<User>named("user"), ioPar, () -> {
    Checkpoints.checkpoint();
    Duration budget = Checkpoints.remaining().orElse(configuredClientTimeout);
    // budget 为零说明 deadline 已耗尽：拒绝发起调用，不要把零 timeout 传给
    // 以零表示无限等待的客户端
    return fetchWithBudget(id, budget);
})
```

正预算不证明 scope 未被取消（fail-fast 可能已提交），依赖前仍用 `checkpoint()` 把关。

## Checkpoint 插入策略

checkpoint 并非越多越好——每次调用都有微小开销（读取 `ThreadLocal` + 原子变量）。以下是推荐的插入策略：

**适合插入 checkpoint 的位置：**

```java
// 1. 长循环的每 N 次迭代
for (int i = 0; i < items.size(); i++) {
    if (i % 100 == 0) {
        Checkpoints.checkpoint();
    }
    process(items.get(i));
}

// 2. 多阶段计算的阶段之间
ResultA a = phaseOne(input);
Checkpoints.checkpoint();
ResultB b = phaseTwo(a);
Checkpoints.checkpoint();
ResultC c = phaseThree(b);

// 3. 递归调用的入口处
void traverse(TreeNode node) {
    Checkpoints.checkpoint();
    if (node == null) return;
    process(node);
    traverse(node.left);
    traverse(node.right);
}
```

**不需要插入 checkpoint 的位置：**
- 已由可中断操作响应取消的阻塞等待；昂贵 I/O 发起前仍应检查取消，并配置客户端超时。
- 执行时间极短的函数——任务本身很快结束，取消没有意义。
- 框架自动 checkpoint 已覆盖的地方（任务执行前）。

## 在 catch 块中正确处理取消异常

当你的任务代码中有 try-catch 时，需要注意不要意外吞掉取消异常：

```java
global.par(ParId.of("myExecutor")).map(items, item -> {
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
}, options);
```

本例只降级可恢复的 I/O 失败，取消异常直接越过 catch。`propagateCancellation` 重新抛出取消异常
或已提交的 scope 取消；它不负责普通 `InterruptedException` 的标志恢复。Function 须如上恢复标志
并以原异常为 cause 转译；组成员的 Callable 可以直接抛出受检中断异常。

## 用 `Checkpoints.checkSleep()` 替代 `Thread.sleep()`

在 `Par` 任务内部，使用 `Checkpoints.checkSleep()` 替代 `Thread.sleep()`：

```java
// 不推荐
Thread.sleep(1000);  // InterruptedException 需要你自己处理

// 推荐
Checkpoints.checkSleep(1000, TimeUnit.MILLISECONDS);  // 自动将 InterruptedException 转换为 LeanCancellationException
Checkpoints.checkSleep(Duration.ofSeconds(1));        // 同上，Duration 形式
```

`Checkpoints.checkSleep()` 将 `InterruptedException` 统一转换为 `LeanCancellationException`，使得中断驱动的取消和协作式取消在异常类型上保持一致，同时避免为正常取消采集无用堆栈。

## 等待在截止时间停止

所有 `Checkpoints` 阻塞适配器都感知截止时间。在带截止时间的作用域内，适配器绝不会等过截止时间，并且自己读取截止时间，不依赖计时器：

| 适配器 | 最多等待 | 截止时间结束等待时 |
|---|---|---|
| 不带超时：`checkTake`、`checkPut`、`checkGet(future)`、`checkAwait(latch)`、`checkJoin(thread)`、`checkAwaitTermination(executor)` | 剩余截止时间 | 抛出 `LeanCancellationException`；任务结果为 `DEADLINE_EXCEEDED` |
| `checkSleep(duration)` | `duration` 与剩余截止时间中较短者 | 若截止时间提前结束睡眠则抛出 |
| 带超时：`checkTryLock`、`checkTryAcquire`、`checkAwait(…, timeout)`、`checkGet(…, timeout)`、`checkJoin(…, timeout)`、`checkAwaitTermination(…, timeout)` | 你的超时与剩余截止时间中较短者 | 返回原本的超时结果（`false`、`TimeoutException` 或线程仍存活）。截止时间会被记录，下一个检查点抛出 |

带超时的适配器不会编造结果：它的返回类型本来就能表达“放弃等待”，所以它如实返回，你的代码保留原有的出口。像 `while (!Checkpoints.checkTryLock(lock, Duration.ofMillis(100))) { … }` 这样的循环，在截止时间后的下一次调用就会停止，因为每个适配器开始时都会先检查作用域，已取消则直接抛出。

等待期间到来的其他取消（兄弟任务失败、`cancelOn`、外层作用域、已决出的竞速）会立即唤醒适配器，并抛出 `LeanCancellationException`，带超时的适配器也一样。没有截止时间时，以及在任务之外，适配器与它包装的 JDK 调用行为完全相同。

## 停止不响应中断的调用 {#on-cancellation}

socket 读、JDBC 查询、同步 HTTP 调用不会被中断唤醒，阻塞期间检查点无法触达。用 `Checkpoints.onCancellation` 登记它阻塞所在的资源，作用域取消时库会关闭它：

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

两条规则：

- **中止操作必须让资源不可再用**，就像 `close()` 和 OkHttp 的 `Call.cancel()` 那样。取消可能恰好在调用开始前到达；只能停止进行中调用的中止（多数驱动的 `Statement.cancel()`）此时什么也不做，调用随后会一直阻塞到它自己的超时。
- **中止操作必须很快。** 它运行在取消作用域的线程上：计时器、兄弟任务、完成 `cancelOn` 源的代码，或竞速的获胜者。它还必须能在任务线程正使用该资源时安全调用。

其余由库负责：

- 每个取消源（包括截止时间）都会触发中止，最多一次；作用域成功时从不触发。
- 登记时作用域若已取消，立即在你的线程上执行中止并正常返回；随后的调用会因资源已关闭而失败。
- 中止抛出的异常以 `FINE` 记录，从不改变结果。
- 登记在你关闭它或任务结束时失效，以先到者为准。
- 被中止的调用随后抛出的异常以 `FINE` 记录，而不是告警。
- 在任务之外，`onCancellation` 不登记任何东西。

`onCancellation` 在 0.x 中是 beta：其形态仍可能调整。同时保留每次调用的客户端超时，最好取自 `Checkpoints.remaining()`；没有预算的调用不会被任何东西取消。

## 取消之后的日志 {#logging-after-cancellation}

取消已经落定任务之后，执行再抛出异常时已没有结果可承载；内核在 `ExecutionPhaseHintFuture` 的
logger 上记录 `task '<name>' failed after cancellation` 并附原异常。级别按异常来源决定，不按类型：

| 迟到异常（无 suppressed） | 级别 |
|---|---|
| `Checkpoints` 读到已提交的取消后抛出 | `FINE` |
| `onCancellation` 中止已执行过的执行所抛出的任何异常 | `FINE` |
| 本次运行中内核的取消中断唤醒 JDK 阻塞调用而抛出的原始 `InterruptedException` | `FINE` |
| 其他：用户自建的 `CancellationException` / `LeanCancellationException`、包装后的异常、非内核引起的 `InterruptedException`、任何业务失败 | `WARNING` |

带 suppressed 的迟到异常（典型是 try-with-resources 中 `close()` 失败）一律 `WARNING`，并附带
suppressed。日志级别不改变结果：取消次数读 `terminationKindCounts()` 或 `TaskTermination`，不要数告警条数。

scope 未取消时被中断的 `Checkpoints` 阻塞适配器抛出同一类型的 `LeanCancellationException`，cause 为
`InterruptedException`，任务结果为 FAILED(USER_CODE_FAILURE)：单凭中断无法知道是谁发出的。

## 取消的触发源

了解取消可能从何而来，有助于理解为什么需要 checkpoint：

| 触发源 | `CancellationReason.Kind` | 说明 |
|---|---|---|
| 兄弟任务失败 | `ABORTED_BY_FAIL_FAST` | 默认 `JoinPolicy.FAIL_FAST` 下，某个任务失败后其余未完成的兄弟任务被取消，作用域报告该失败；`AWAIT_ALL` 下失败不取消任何兄弟任务 |
| 超时 | `DEADLINE_EXCEEDED` | 超过 `BatchOptions` 指定的超时时间 |
| 父作用域取消 | `CANCELLED_BY_PARENT_SCOPE` | 嵌套场景下，外层作用域取消，自动传播到内层（外层取消源于超时时为 `DEADLINE_EXCEEDED`） |
| 外部取消来源 `cancelOn` | `CANCELLED_BY_CALLER` | 调用方持有的 `ListenableFuture` 以成功、失败或取消任一方式完成时，取消整个批次或组；来源先赢在 scope 上记 `CANCELLED_BY_CALLER`，与其他取消来源一样中断正在运行的任务代码 |
| 成员被直接取消 | `CANCELLED_BY_MEMBER` | 组成员被直接取消，例如接管了一个已取消的 future；该成员读作 `CANCELLED_BY_CALLER`，组以 `CANCELLED_BY_MEMBER` 指名它 |
| 竞速已决出 | `QUORUM_REACHED` | `Par.raceK` 已凑够 k 个成功，未完成的候选被取消并中断，竞速本身仍是成功 |

在取消来源之间，先提交者决定作用域的归因；已记录的成员失败仍优先于任何取消，作用域为 `FAILED`。
所有触发源通过同一个内部取消检查体现，checkpoint 只需判断是否应该停止。
外部取消输入声明在批次的 `BatchOptions` 或组的 `GroupStart` 上（组须在首个成员前声明），任务代码内无需轮询应用标志，
详见[请求完成时取消执行](../user-guide.md#request-cancellation)。
任务代码也可以抛出取消异常。`ImmediateResult.termination()` 呈现冻结的任务归因，
见[即时结果](../user-guide.md#task-future-attribution)。
中断等待 `map` / `runAll` 的调用线程不会取消执行；等待结束恢复中断标志。
结果不暴露执行所属的 token 或运行中的 future，`asFuture().cancel(...)` 始终返回 false。

## 嵌套作用域的取消传播

当 `Par.map()` 内部再次调用 `Par.map()` 形成嵌套时，框架通过 `CancellationToken` 的父子链自动传播取消：

```
外层 Par.map(["A", "B", "C"])
  ├── A → 内层 Par.map([1, 2, 3])    ← 拥有子 CancellationToken
  ├── B → 抛出异常                     ← 触发外层 fail-fast
  └── C → 内层 Par.map([4, 5, 6])    ← 拥有子 CancellationToken
```

当 B 失败时：
1. 默认 `JoinPolicy.FAIL_FAST` 下，外层批次取消 A 和 C：它们以 `CANCELLED`（`ABORTED_BY_FAIL_FAST`）结束，外层批次报告 B 的失败。
2. 取消通过父子链到达 A 和 C 内层的 `Par.map`，其元素以 `CANCELLED`（`CANCELLED_BY_PARENT_SCOPE`）结束。
3. A 和 C 的内层任务在下一次 checkpoint 或可中断阻塞操作时响应取消；普通 I/O 仍依赖客户端。

你不需要手动编排这个传播——前提是内层任务中有足够的 checkpoint。
