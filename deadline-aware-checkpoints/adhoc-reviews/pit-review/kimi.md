**具体问题**
- `Checkpoints$Wait#ended`：`CONDITIONALS_BOUNDARY` 将 `System.nanoTime() - callerDeadline >= 0` 改为 `> 0`（`core/src/main/java/io/github/monadrome/parallelinscope/Checkpoints.java:787`）。记录中的等价证明不成立（`verification/pit-audit/2026-12-03-deadline-aware-checkpoints.md:100`）：当时钟读数恰好等于 `callerDeadline`，原实现立即结束；变体会再执行一次零时长等待。例如 `checkAwait(latch, timeout)` 第一次等待返回 `false` 后、第二次等待前 latch 归零，原实现返回 `false`，变体返回 `true`。两次等待之间提交取消也会产生“原实现正常超时、变体抛取消异常”的差异。**严重性：blocking**。修复：增加能强制该边界及交错的确定性测试并使 mutant `KILLED`，必要时提供可控 `nanoTime` 测试接缝；在此之前撤下 `equivalent` 和整体 `pass`，保留未解决缺口。

**逐类结论**
- 预期活性失败的 `TIMED_OUT`：approved。
- 标记为等价的 `SURVIVED`：not approved。
- 标记为不可达的 `SURVIVED`：approved。
- XML 计数及新行非 `KILLED` 条目处置完整性：approved。
