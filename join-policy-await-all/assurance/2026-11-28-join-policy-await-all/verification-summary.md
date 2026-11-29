# Verification summary

- Frozen package and adapter: contract-first-assurance 1.5.2 with adapter vformation 1.5.2
  (`inputs/package.yaml`, `inputs/adapter.yaml`). Base `729cb8742acc529db16980e12e7433ea91fe1311`;
  head and finalHead `9bbeee488fddde0706e8a17e64407ad1e82c4619`, a clean worktree. The manifest
  records the regression suite root in its canonical form, `verification/contract-tests`; the
  adapter file spells it with a trailing slash.
- Routes: defect (stage A, settle-order-dependent scope termination), contract and concurrency
  (stage B, `JoinPolicy.AWAIT_ALL`). Required gates: full-suite, consumer, pit,
  independent-review, docs, race-claims, refactoring-review, regression-tests, related-tests.
- Frozen scope: the thirteen commits `2879fa6c` to `9bbeee48` on `feat/join-policy-await-all`.
- Later commits, none of which changes production code or core tests: `d1f3dd7a` (promotion),
  `0c09311a` (PIT record), `80bd994e` and `a9e70cd5` (delivery ledger), reviewed in round 5;
  `b8c7e236` and `96f2c39d` (PIT record corrections and maintainer acceptance), reviewed in round 6.
- Steps 011 to 022 ran in the verification worktree `.worktrees/jpa-assurance-verify` at
  `9bbeee48`, and step 034 in `.worktrees/jpa-assurance-base` at the base with the regression test
  copied in (`logs/034-regression-base-setup.txt`). The other gate steps ran in the implementation
  worktree at `9bbeee48`, and the promotion steps 050 to 054 at `9bbeee48` plus the promoted files,
  which `d1f3dd7a` then committed unchanged. Maven ran offline on JDK 25.0.4.1 unless a step names another JDK.
  `logs/commands.jsonl` records every gate argv, working directory, exit status, and log; the
  sanitizer (000), generation (001), and promotion (050) steps were launched directly, and the
  manifest reconstructs their argv from the frozen prompts and the Codex log headers.
- Candidate provenance: PASS. Generation (`logs/001-*`) ran a fresh, ephemeral OpenAI Codex
  0.169.0 with provider magpie and model deepseek/deepseek-v4-pro at medium effort in
  `/tmp/jpa-gen-9bbeee48`, which held only the generator README, the frozen contract, the
  sanitized API, and the command notes. It sealed eighteen candidates
  (`logs/001-sealed-candidates.sha256`).
- Candidate compilation: candidate 009 needed a compile-only adaptation (a raw `TaskKey.named` in a
  combine; `adaptation/compile-adaptation.diff`). Log 011 is the failing first compile and log 012
  the passing adapted compile.
- Candidate tests on the real implementation (log 013): 16 of 18 pass. 004 and 012 fail because of
  a wrong assumption about the per-member reason under `cancelOn` (G-1).
- Classification (`candidate-status.csv`): new coverage 013 and 018; wrong assumption 004 and 012;
  duplicate coverage for the other fourteen.
- Reverse verification: PASS (`reverse-verification/README.md`). 013 and 018 each fail under their
  contrary patch (logs 015 and 019). Each patch reverts cleanly, and `git diff --exit-code` exits 0
  after each revert (logs 017 and 021). Both pass together on the restored head (log 022).
- Full suite: PASS (log 030). 3400 `default-test` and 2 `lincheck-test` tests.
- Related tests: PASS (log 033). 381 tests across the join-policy, scope-termination, batch, and
  group classes.
- Regression tests: PASS. `ScopeTerminationOrderTest` fails 2 of 2 on the base (log 034, the
  defect reproduced) and passes on the head (log 035).
- Formatting: PASS (logs 031 and 032).
- Documentation: PASS (log 036). Doc references, local links, English docs, ADRs, design routes,
  proposals, the project baseline, worktree skills, verification integrity, the skill package, and
  a strict MkDocs build. Verification integrity reports one protected change,
  `scripts/check-verification-integrity.py` in `37fb7677`, which the maintainer approved as
  code-owner review on 2026-11-28.
- Race claims: PASS (log 037). Every registered claim is `PROVEN` on a fresh run, including the
  eight claims this change adds.
- Consumer: PASS. Log 038 installs 0.5.0-SNAPSHOT. The Maven Central consumer (11 tests, log 039)
  and the demo (54 tests, log 040) pass on JDK 8. CI runs the wider JDK matrix on the pushed head.
- Refactoring review: PASS with a coverage limitation (`evidence/refactoring-review/report.md`).
  Six detectors on codex with deepseek/deepseek-v4-pro (the kimi seat failed or timed out on every
  attempt) reported five findings; four were applied in `ce7b5cc2` and one (merging the group and
  batch combine-skip mechanisms) was deferred as a design change. The six-agent cap left C 2-4,
  D 2, S 2, V 2, and T 2-3 unrun; adversarial review covered those files.
- PIT: INCONCLUSIVE (revised 2026-11-29 after merge: the nineteen pre-existing `SURVIVED` and
  `NO_COVERAGE` entries have no disposition allowed by the host adapter; see report section 8) (`evidence/pit/2026-11-28-join-policy.md`, committed as
  `verification/pit-audit/2026-11-28-join-policy.md`; raw evidence in
  `evidence/pit/2026-11-28-join-policy/`, whose `SHA256SUMS` verifies).
  - `head-9bbeee48` (log 041): 603 mutants, 580 `KILLED`, 11 `SURVIVED`, 8 `NO_COVERAGE`, and
    4 `TIMED_OUT`. Every mutant on a line this change modified is `KILLED`.
  - The four `TIMED_OUT` entries are in `TaskGroup` preparation on unmodified lines. The focused
    rerun (log 042) reports all four `KILLED` by deterministic tests. They are accepted as
    `EXPECTED_MUTATION_LIVENESS`, approved in review round 5.
  - The nineteen `SURVIVED` and `NO_COVERAGE` entries are on unmodified lines and match earlier
    audits. On 2026-11-29 the maintainer accepted them as residual nonblocking limitations.
- Independent review: PASS. Every round used a model other than the implementer's (Claude):
  - Round 1 (`ce7b5cc2`): GLM-5.4 reported six P2 findings, all fixed in `6bd5d76e`; DeepSeek
    reported none.
  - Round 2 (`6bd5d76e`): DeepSeek reported one P2 (an `AWAIT_ALL` combine failure no longer
    cancelled nested scopes in members), rejected as unreachable with the argument recorded in
    `e4dc3e01`. GLM-5.4 reported one P3 (Javadoc naming a nonexistent `close()`), fixed in
    `e4dc3e01`. GLM's first attempt returned invalid review output and was
    retried once.
  - Round 3 (`e4dc3e01`): DeepSeek reported no findings.
  - Round 4 (`9bbeee48`): DeepSeek reported one P3 (the ledger omitted the last test commit), fixed
    by re-recording the ledger in `80bd994e` and `a9e70cd5`.
  - Round 5 (`a9e70cd5`): GLM-5.4 approved both promotions and the four `TIMED_OUT` dispositions,
    and reported two P2 findings in the PIT record, fixed in `b8c7e236`.
  - Round 6 (`96f2c39d`): DeepSeek reported no findings. It confirmed that `b8c7e236` resolves both
    round-5 findings, that every count and entry in the PIT record matches the raw XML (all 64
    mutants on modified lines are `KILLED`), that the `pass` status is consistent with
    `verification/pit.md` once the maintainer acceptance is recorded, and that both commits are
    accurate and skip-eligible.
- Promotion: PASS. A fresh Codex session (deepseek/deepseek-v4-pro, log 050) promoted C-0008 (from
  013) and C-0009 (from 018), each in its own target file, committed in `d1f3dd7a` and unchanged
  since. The committed bytes, the archives in `promotions/`, and the snapshots in
  `promotion-targets/` are identical. The adaptation is limited to package, class name, `@Tag`,
  imports, and visibility (`promotions/adaptation.md`).
- Regression gates: PASS. Steps 052 (metadata), 053 (tests: 3400 + 2 core and 9 suite tests), and
  054 (execution check), after formatting the suite (051).
