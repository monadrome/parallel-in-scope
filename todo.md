# 待拍板与待办（2026-10-27 探路结果）

Historical research notes from October 27, 2026. The probes ran in temporary copies with
JDK 25, production sources and probes targeting Java 8, and tests targeting Java 11.
Paths and measurements describe that checkout. Recheck them before implementation.

## Deadline documentation follow-up

- [ ] Check the final saturation review and clarify whether public groups can ever return
  the no-deadline sentinel from `TaskGroupResult.deadlineNanos()`. Its Javadoc still mentions
  `Long.MAX_VALUE`, while the overflow probe observed `Long.MAX_VALUE - 1` for an explicit timeout.

## #4 退役仅测试可达的内核访问面

草稿：`design/analysis/test-only-kernel-surface-retirement-proposal.md`。

删后编译闸门重跑（按成员名删除）：

| 阶段 | 内容 | `javac --release 8` | doclint `reference/private` |
|---|---|---|---|
| A | 草稿 §2.1 方法（保留 `callableReleased()`） | 2 处错误（两处 `implements AutoCloseable`） | — |
| A1 | + 去 `AutoCloseable`×2、删字段 `members`/`valuesView`/`completionTask`、`TaskGroup.prepare` 的 `retained` 改遍历 `orderedMembers` | 通过 | 10 处悬空 `{@link}` |
| B | + 传递性死代码 | 通过 | 9 处悬空 |

- B 阶段的传递性死代码：`TaskGroup.groupId/groupName/memberAt/memberNamed/castView/groupSummary`、
  `TaskCompletion.groupSummary`、`TaskObservation.of(Supplier,…)`、四参 `Task.of`、
  `BodyCompletionTracker.isDone/awaitNanos/identityUnits/lastRegisteredUnit`、`Par.NO_SUBMISSION`。
- 草稿的 3 处被迫改动全部确认（`group.members` 仍在生产路径 `TaskGroup.java:670`）；`requireDeclaredType` 已不存在。
- 规模：javadoc 与 import 清理前 −911/+6（草稿 B' −987/+20 含清理）；根包 11,726 → 10,821 行（−7.7%）。
- 公开面：44 个公开类型 `javap -public` 完全一致，差异只在包私有 `TaskBatch`/`TaskGroup`；不需要迁移条目。
- 测试（按 B 以 `--release 11` 编译）：基线 0 错误；B 为 **93 个测试文件中 31 个、636 处错误、262 个测试方法 + 5 个辅助方法**
  （草稿 28/77、642、262+4）。新受影响：`TaskKeyTest` 3、`TaskIdentityTest` 2、`BatchSettleAttributionTest` 2；
  `GroupDraftContractTest` 11 → 4。M/E/K/D 路线分类未重做（受影响集合由编译器给出，路线仍是草稿的初判）。

耦合：

- **P0006 已覆盖此范围**（「包内表面与适配的承接」：先迁移必要竞态测试再缩接口；不得以「只有测试在用」为由删除
  它保护的交错）。本条应作为 P0006 的第一个具体步骤，而不是独立决定。D 路（约 49 个方法）须逐个确认不守护
  `finish()` 仍依赖的交错（草稿已发现一例：`TaskGroupConvergenceTest.barrierCountsAMemberWhoseCancellationCascadeThrowsAnError` 须走 E）。
- 在途的 batch/group 读取面对称工作会改 `TaskBatch`/`TaskBatchResult` 及其测试，闸门与计数会再漂移，落地后重跑。
- `design/runner-interrupt-delivery.md:6` 与 `AGENTS.md:67` 提到 `Par.submit`，需改写（其回归测试不在受影响集合内）。

待拍板：

- [ ] **原则上采纳（推荐）**：推翻 `synchronous-scope-exit.md:91-93` 的保留条款与 `:162` 的验证记录；
  作为 P0006 第一步、在在途读取面工作之后落地；删除前逐方法批准 M/E/K/D 迁移方案；保留
  `ExecutionPhaseHintFuture.callableReleased()`（同草稿）。
  - 改前 / 改后用户代码：完全相同，无公开迁移。
  - 被消除的失败模式（维护侧）：测试绿灯证明的是用户走不到的句柄；生产路径为测试分配；契约 MUST 约束不可达的
    `close()`/`awaitBodyCompletion`。

## #5 `Checkpoints` 逐原语适配器收敛为 `interruptible(op)`

草稿：`design/analysis/checkpoints-convergence-proposal.md`；BACKLOG 待决策 4 的 B7。

- 计数：当前 32 个 `public static`（v0.2.0 为 30，v0.3.0 为 32）；25 个阻塞适配器 = 24 个 `check*` + `sleep(long)`
  （handoff 说的「26 个 `check*`」含保留不动的 `checkRunnable`/`checkSupplier`）。
- 类型推断：草稿 §6.1 每一行在 `javac 25 --release 8` 与真实 javac 1.8.0_432 上逐一复现——Runnable/Callable 重载选择；
  `Function` 内 `X`=`RuntimeException`；`future.get()`→`ExecutionException`、`barrier.await()`→`BrokenBarrierException`、
  限时 exchange→`TimeoutException`；限时 `future.get` 放宽为 `Exception`，外层 `catch (ExecutionException | TimeoutException)`
  报「unreported exception Exception」；`latch::await`/`future::get`/`thread::join`/`semaphore::acquire` 歧义；
  带中断标志进入时转译并恢复标志。
- 运行时（加入原型的库副本，3 轮稳定）：

| 场景 | 耗时 | 结局 | confirmed |
|---|---|---|---|
| P5-A interruptible poll | 109–197 ms | `USER_FAILURE=1, FAIL_FAST=5` | true |
| P5-B 吞掉一次中断后手写 poll、不查 checkpoint | 618–625 ms | 同上 | **false** |
| P5-C 吞掉中断后 interruptible poll | 106–107 ms | 同上 | true |
| P5-E 吞掉中断后 `checkpoint()` + 手写 catch | 105–110 ms | 同上 | true |
| P5-D 手写 poll、抛 `RuntimeException` | 110–120 ms | 同上 | true |
| **P5-F（新增）吞掉中断后用现有 `checkAwait(latch, 2s)`** | 108–111 ms | 同上 | true |

  P5-F 说明：已覆盖的原语，现有适配器已经解决活性问题；真正收益是覆盖没有适配器的原语（限时 `poll`/`offer`、
  `acquire`、`lockInterruptibly`、`CyclicBarrier`、`Phaser`、第三方 `throws InterruptedException`），以及公开面不再随原语增长。
- 漂移：
  - 「零使用」已不成立——新测试指南（`testing-your-code.md` en:38,52 / zh:36,50）在教 `Checkpoints.checkAwait(new CountDownLatch(1))`；
  - demo 与 docs 有 17 处 `Checkpoints.sleep(`；`CheckpointsTest`（13 个测试）与 `CheckpointsOutcomeTest`（12 个）共 90 处适配器引用；
  - BACKLOG 待决策 4 仍写「577 行 / 31 个公开 static」与「采纳则内部重构（免 issue）」——现为 626 行 / 32 个，且采纳是对已发布 API 的破坏性变更；
  - 与 idea-graveyard 的 ThrowingFunction 否决不冲突：不改 `Par.map` 签名，泛型 `X` 只在 body 内。

待拍板：

- [ ] **采纳草稿方案 A：完全收敛、不留垫片（推荐）**；0.x 允许有文档化理由的无垫片破坏。
  - 改前最好写法：`checkpoint()` + 恢复标志并保留 cause 的 try/catch（草稿 §2）；已覆盖原语用 `Checkpoints.checkAwait(latch, d)`。
  - 改后：`Checkpoints.interruptible(() -> inbox.poll(2, SECONDS))`。
  - 被消除的失败模式：未覆盖原语上忘记阻塞前查 token（P5-B：取消后 body 继续运行）。
  - 迁移（v0.4 指南，中英两份）：草稿 §5 的 25 行映射；限时 `Future.get` 放宽及 lambda 内收窄写法；`d.toNanos()` 超过 ±292 年抛异常
    （被删适配器会饱和）；有重载的方法引用改写成 lambda（编译期错误，不会静默变化）；消息文本变化；同一 PR 改写新测试指南。
- [ ] `sleep` 终态：只留 `sleep(Duration)`（草稿推荐）/ 只留 `sleep(long)` / 不留糖。
- [ ] 若不接受破坏：关闭本条，并在文档里写明未覆盖原语的手写三件套。不要并存 `interruptible` 与适配器（双 API、无选择判据）。

## 未验证

Neither probe included PIT or independent adversarial review. For #4, the second stage
skipped Error Prone and NullAway, and the test classification was not repeated.
