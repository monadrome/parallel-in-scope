You are a fresh assurance-promotion agent for the parallel-in-scope repository (current directory, a
git worktree). You did not implement the change under review. Your only task is phase seven of the
contract-first-assurance package: promote two sealed, verified candidate tests into the persistent
hidden contract regression suite. Work only on the files named here.

Inputs (read them; do not read other assurance artifacts, reviews, or conversation history):

- `verification/contract-tests/AGENTS.md`: the suite's conventions (class naming
  `Cnnnn<Subject>ContractTest`, `@Tag("C-nnnn")`, next unused four-digit ID, public behavior only).
- `verification/contract-tests/`: the existing suite, to find the next unused IDs and the package,
  directory, and build layout to copy.
- `.agents/skills/contract-first-assurance/SKILL.md`, section "Phase seven: promote confirmed
  regressions": the eligibility and adaptation rules.
- The two sealed candidates, both eligible (new coverage, passing on the real implementation,
  reverse-verified):
  - `.contract-first-assurance/2026-11-28-join-policy-await-all/candidates/ContractTdd013GroupMemberDeadlineCancelsGroupTest.java`
    (candidate CONTRACT-TDD-013, frozen contract C-6 in
    `.contract-first-assurance/2026-11-28-join-policy-await-all/contract.md`);
  - `.contract-first-assurance/2026-11-28-join-policy-await-all/candidates/ContractTdd018PerScopePolicyTest.java`
    (candidate CONTRACT-TDD-018, contract C-9).

Do:

1. Allocate the next two unused contract IDs in the suite, the lower one for candidate 013.
2. Adapt each candidate only for package and build integration and the suite's naming and
   `@Tag` convention. Keep the precondition state, operation sequence, observation window, and
   every assertion unchanged. Do not modify any other file in the suite or any production or core
   test file.
3. Write each adapted test to its suite path, and also copy it byte-for-byte to
   `.contract-first-assurance/2026-11-28-join-policy-await-all/promotions/<file name>` and to
   `.contract-first-assurance/2026-11-28-join-policy-await-all/promotion-targets/<repository-relative suite path>`.
4. Do not run Maven or any build: the orchestrator runs `spotless:apply` and the suite's three
   checks after you finish and reports only their exit codes.
5. Write `.contract-first-assurance/2026-11-28-join-policy-await-all/promotion-status.csv` with the
   header `candidate_id,source_contract_id,contract_id,target_path,archive_path,status,reason`, one
   row per candidate: `CONTRACT-TDD-013,C-6,<C-nnnn>,<suite path>,promotions/<file>,promoted,<reason>`
   and likewise for 018 with source contract `C-9`. Write `promoted` with the reason "eligible: new coverage, passed on the real
   implementation, reverse-verified; pending suite checks"; the orchestrator downgrades a row to
   `blocked` if a check fails.
6. Write `.contract-first-assurance/2026-11-28-join-policy-await-all/promotions/adaptation.md`
   listing, per candidate, every change you made relative to the sealed candidate (package, class
   name, tag, imports) as a unified diff.

Do not commit. When done, reply with the allocated IDs and the suite paths.
