发现 4 个问题：

- **Blocking — `CheckpointsDeadlineTest.java:424`，`aWaitThatIgnoresTheInterruptThrowsAsSoonAsItEndsAfterACancellation`**  
  `Uninterruptibles.awaitUninterruptibly` 会恢复中断标记，因此抛出 `CheckpointCancellation` 后调用线程仍处于 interrupted 状态。若此时 `canceller` 仍存活，`canceller.join()` 会抛出 `InterruptedException`，导致未修改代码上的测试失败；若它已退出则可能通过，形成竞态。  
  **修复：** 在 `join` 前用 `Thread.interrupted()` 清除标记，最好同时断言标记确实已恢复；随后使用带超时的 `join` 并断言线程退出。

- **Blocking — `CancellationHooksTest.java:656`，`aKeptRegistrationDoesNotRetainTheOtherAbortsOfAnExitedExecution`**  
  `System.gc()` 不保证执行 GC，`WeakReference` 也不保证在 10 秒内清除，所以正确的解引用实现仍可能失败。这是环境/GC 调度依赖，不是确定性测试。  
  **修复：** 增加包私有测试探针，直接检查执行退出后 hook 队列已清空、保留的 registration 不再引用其他 abort；不要以对象是否被回收作为断言。

- **Non-blocking — `CheckpointsDeadlineTest.java:426`，同一中断忽略测试**  
  `elapsedMillis(started) < 10s` 是冗余的墙钟时间断言，长时间 GC 或线程暂停会使正确实现误败。`waits == 1` 已能确定没有再次进入 JDK wait，并杀死目标变异体。  
  **修复：** 删除耗时上界断言，保留 latch 同步和 `waits == 1`。

- **Non-blocking — `CheckpointsDeadlineTest.java:380`，`anUntimedJoinUnderADeadlineWaitsInTheJdkJoin`**  
  `TIMED_WAITING` 不能证明线程正在 JDK `join` 中，同时把“必须阻塞而非自旋”这一未由公共 Javadoc 承诺的实现方式固化为契约；其他符合截止时间和返回语义的实现也可能被拒绝。  
  **修复：** 若验证公共契约，删除该状态断言，现有截止取消测试已覆盖行为；若确实要禁止自旋，应明确作为内部性能约束及实现级测试，而非公共行为测试。
