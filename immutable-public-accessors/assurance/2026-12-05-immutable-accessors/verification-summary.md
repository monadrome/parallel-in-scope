# Verification summary (run 2026-12-05-immutable-accessors)

- Package: contract-first-assurance 1.5.3; adapter: vformation 1.5.3 (`inputs/adapter-vformation.yaml`).
- Base 75a4ac53eb35f2f20c0a210f6b605e550f542143, head and final head
  083a9f22982d4bb37ab5eeb9c523cd9ad5f851e5, clean workspace.
- Route: contract (public API return types). Required gates: full-suite, consumer, pit,
  independent-review, docs; regression-tests added because candidates were promoted.
- Verification worktree: a detached checkout of the head with the sealed candidate file copied to
  `core/src/test/java/assurance/immutableaccessors/`.

| Step | Command | Result |
|---|---|---|
| Isolated generation | `codex exec --sandbox workspace-write --model kimi-code-cn/k3.1-pro` in a directory holding only `contract.md`, `build-and-output.md`, and the AST-sanitized API | 9 candidates sealed (`candidates/SEALED.sha256`) |
| Candidate compile | `mvn -o -q test-compile` | exit 0 |
| Candidate run | `mvn -o test -pl core -Dtest=ImmutableAccessorsContractTest` | 9 passed |
| Reverse verification | one contrary injection per new-coverage candidate (`reverse-verification/`) | 5 of 5 failed as expected; production restored each time |
| Promotion | fresh `kiro-cli` session on `gpt-5.6-sol` | 5 promoted as C-0014..C-0018; metadata, tests, and execution checks exit 0 |
| full-suite | `mvn test` | exit 0; 3478 tests plus 5 Lincheck |
| pit | `logs/pit.argv`, no history | 24 generated, 24 killed; round 1 with a narrower test set left 1 survivor and 3 no-coverage mutants in untouched `BatchCombinedResult` methods, so the contract tests of that class were added (`logs/pit-round1-*`) |
| consumer | install, then `verification/maven-central-consumer` and `demo` tests on JDK 8, 17, 21, 25 | all exit 0; JDK 11 is not installed locally and is covered by the CI matrix |
| independent-review | llm-review-bench run `immutable-public-accessors-083a9f22-20261205-111337-62e7b1` with Kimi k3.1-pro and gpt-5.6-sol | both completed, 0 findings |
| docs | `mvn spotless:check` on the delivery tree, `python3 scripts/check-doc-refs.py` | exit 0; the spotless run in the verification worktree flagged only the unpromoted, sealed candidate file (`logs/docs-spotless-verify-worktree.*`) |
