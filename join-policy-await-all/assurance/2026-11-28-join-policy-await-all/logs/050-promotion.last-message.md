已完成。分配结果：

- `CONTRACT-TDD-013` → 合约 ID `C-0008`，源合约 `C-6`
  - `verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0008GroupMemberDeadlineCancelsGroupContractTest.java`
- `CONTRACT-TDD-018` → 合约 ID `C-0009`，源合约 `C-9`
  - `verification/contract-tests/src/test/java/io/github/monadrome/parallelinscope/C0009PerScopePolicyContractTest.java`

说明：

- 两个候选仅做了包名（`…assurance` → `…parallelinscope`）、类名（`C0008…`/`C0009…`）、`@Tag` 与 import 的适配，并把 `public final class` 改为包私有 `class` 以满足 `check-contract-tests.py` 的元数据约定；前置状态、操作序列、观察窗口与全部断言未改动。
- 适配后的文件已逐字节复制到 `promotions/` 与 `promotion-targets/`（SHA-256 一致）。
- 已写 `promotion-status.csv`（两行 `promoted`，reason 按指定文本写入并做 CSV 引号处理）与 `promotions/adaptation.md`（按候选列出统一 diff）。
- 只读地跑了元数据检查 `python3 scripts/check-contract-tests.py`，退出码 0；未运行 Maven 或任何构建。
- 未提交；未改动任何生产代码或 core 测试文件。