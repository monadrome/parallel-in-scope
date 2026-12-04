Review complete for `977abef5..5f2f5218`. Summary of what I verified (read-only; no files modified):

**d7a7b152 (PIT record)** — 内部一致，符合 `verification/pit.md`:
- 八个分区的 raw status 计数与归档 XML 逐一相符（p1: 141/7/15=163 … focused-taskgroup: 70/14/7/4=95）。
- 新行分区（p1/p2/p3/p4）每个 `SURVIVED`/`NO_COVERAGE` 条目都能对应到记录中的一条 disposition；未改行条目数 "(26)" 可对账（p2 7 + p3 3 + p6 16）。
- 边界 mutant 在 XML 中确为 `Checkpoints.java:787` `ConditionalsBoundaryMutator` `SURVIVED`，同方法其余条目与 liveness 表一致；记录保留 raw status、明确声明非等价、写明维护者处置日期与理由，满足 pit.md 对 residual nonblocking limitation 的要求，`pass` 成立。
- `SHA256SUMS` 22 项全部 OK；`run-meta/revision` 为 `6130a33c`。

**5cd07c4f (Freshness)** — 满足 rerun-after-rebase 规则：`git diff 6130a33c HEAD -- core pom.xml` 为空；旧基 `fd4157ae` → 新基 `9c8a7855` 仅 `.github/dependabot.yml`；`git range-diff` 15 个提交全部 `=`；`.mvn/jvm.config` 与 `scripts/run-pit-core.sh` 亦未变；`6496710e..HEAD` 只触及 ledger、contract-tests、PIT 记录。新鲜度由树级同一性而非“本地 patch 未变”确立，受影响范围为空，无需重跑。

**8e9a3aec + 5f2f5218 (C-0010..C-0013)** — 命名/`@Tag`/ID 符合 `verification/contract-tests/AGENTS.md`，`check-contract-tests.py --reports` 通过，四个类各 1 个 test case 全部通过且无 skip；只用 public API；协作靠 latch + 有界线程状态轮询，无 sleep 同步；所有等待有界（`@Timeout(60)`、10s 协调、2s `get`、10s 终止等待）；清理在 `finally`。
- 早期 finding 已修复：C0010/C0011 在触发取消前先观察到适配线程处于 `TIMED_WAITING`（入口检查已过；T=20s、R=30s 远大于 2s 上界；断言 `CANCELLED_BY_PARENT_SCOPE`/`QUORUM_REACHED` 可与 `DEADLINE_EXCEEDED` 区分）；C0012 的 `blocked` 在 abort、测试 `finally`、元素 `finally` 三处都有 releaser，`call.get(2s)` 有界，`caller` 关闭并等待终止。
- 修复后的 reverse 日志（19:10–19:11）命中预期断言：C0010/C0011 在 ~0.1s 内因抛出类型断言失败（唤醒已发生、被 mutation 吞掉），C0012 在 `call.get` 处 Timeout 且整次 Maven 运行 ~3s 结束，无 worker 泄漏。
- `check-verification-integrity.py` 因只读沙箱无临时目录无法独立复跑（提交信息记录其通过）。

Findings:

- [non-blocking] verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0010EnclosingCancellationWakesNestedAdapterContractTest.java:90 — 运行目录中 C0010–C0012 的 `promotions/` 与 `promotion-targets/` 冻结副本及 manifest SHA-256 仍是 19:11:32 的 spotless 之前字节，提交文件在 19:11:42 被重新换行（仅空白差异），"final destination frozen byte-for-byte" 对这三个文件已失效；`verify_run.py` 只校验运行目录内部哈希故仍报 OK。同样位置：verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0011RaceDecisionWakesAdapterContractTest.java:82、verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0012FailFastClosesAbortOnSiblingThreadContractTest.java:86。建议先格式化再冻结，或重新冻结并更新 manifest。
- [non-blocking] verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0010EnclosingCancellationWakesNestedAdapterContractTest.java:94 — 对 `System.nanoTime()` 原始读数断言 `isPositive()` 以证明时间戳已写入，但 JDK 不保证 nanoTime 原点为正；常见平台成立且只会误失败不会误通过，改用非零/哨兵比较更可移植。同样位置：verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0011RaceDecisionWakesAdapterContractTest.java:86。
- [non-blocking] verification/pit-audit/2026-12-03-deadline-aware-checkpoints.md:167 — 记录引用的校验命令只覆盖 `core` 与 `pom.xml`，而结论覆盖"全部 PIT 输入"；`.mvn/jvm.config` 与 `scripts/run-pit-core.sh` 也未变（已核实），结论成立，但命令与结论的范围不完全对齐，可补一句说明依据。

VERDICT: APPROVE
