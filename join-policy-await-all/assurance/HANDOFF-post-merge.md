# Handoff: join-policy-await-all, post-merge high priorities

Checked 2026-11-29 07:4x UTC. Recheck every fact before acting. The commands in Section 6 repeat the checks.

## 0. State

- PR #88 is merged: `mergedBy` monadrome, `mergedAt` 2026-11-29T04:27:39Z, merge commit `fb9dd43c` on `dev/v0.5.0`. The feature branch is deleted on origin.
- The library code is the verified code. `core/` is identical between the verified head `ab4bf2d9` and the merged PR head `32763f6b`.
- The five files that differ (README, README.zh-CN, demo/architecture-constraints.md, both user guides) match dev commit `07694f14` ("docs: stop advertising the standalone blocking queues"). The PR head was rebased onto that commit. The verified branch does not contain it.
- Commit IDs changed during the rebase. All 20 verified patches are present on dev by patch ID (`git cherry`).
- Remaining work is records and evidence: archive, assurance gate label, PR text, run artifacts, review record.

## 1. Locations

| Item | Value |
|---|---|
| Repository | `monadrome/parallel-in-scope` |
| Local worktree (only copy of the assurance run) | `/Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/join-policy-await-all` |
| Verified branch tip (local; remote ref gone) | `ab4bf2d9`, 20 commits on base `729cb874` |
| Frozen assurance head | `9bbeee48` (not an ancestor of dev) |
| PR head at merge | `32763f6b` |
| `dev/v0.5.0` at check time | `4abcfe57` |
| `llm-ledger` remote at check time | `700ca4a7`. Local worktree `/Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/llm-ledger` is 2 commits behind. |
| Assurance run (untracked, not gitignored) | `.contract-first-assurance/2026-11-28-join-policy-await-all/` |
| Adapter | the single YAML file in `.agents/skills/contract-first-assurance/adapters/` (its name is a legacy name) |

## 2. Rules for every agent

- Do not write the retired repository name into any new text. Say "legacy name".
- Do not read `verification/contract-tests/`. Only the promotion and review roles may read it (`AGENTS.md`).
- Do not use `gpt-5.6-sol`. A reviewer must use a different model from the implementer.
- Commit author: `Eric Lin <linqinghua4@gmail.com>`. Check `git config user.name` and `user.email` first.
- Do not merge, force-push, amend, or rewrite pushed commits. Do not push to `dev/v0.5.0` or `main`. Do not revert the merge without a maintainer decision.
- Before any push, read "Current Development Line" in `.agents/skills/project-delivery/references/operations.md`.
- `scripts/check-*.py` and `scripts/tests/` are owned by @monadrome (`.github/CODEOWNERS`). Changes there need that review.
- `tmp/` is gitignored. Do not commit files from it.
- On any unexpected result, stop and report it.

## 3. Decisions (maintainer)

| ID | Question | Default if unanswered |
|---|---|---|
| D0 | Was the merge at 2026-11-29T04:27:39Z UTC intended while the PIT label was unsupported (P2)? | Record it as merged. Do not revert. |
| D1 | How to record the PIT gate (P2): (a) correct the record, or (b) start a new assurance run after a policy change? | (a) |
| D2 | Who ticked "Breaking changes" in the PR body (line 132), and what is intended? | Unticked. The PR says "Public API: additions only." |
| D3 | Date convention. Git and GitHub timestamps are UTC. Code-owner approval is written as 2026-11-28 (PR line 95). Gap acceptance is written as 2026-11-29 (PR line 96 and the PIT record). | Use UTC. Change the dates only after confirmation. |
| D4 | Archive scope for P1: include raw logs? | Match the precedent after a secrets scan. |
| D5 | Review rule after the three-round cap (P5). Is the final-ledger-commit exception standing? | No rule change. |

## 4. Priorities

P1 has no dependency and goes first. P2 to P5 wait for their decisions.

### P1. Archive the assurance run (first: the only copy is local)

Why: the run exists only in the local worktree, and the feature branch is gone from origin. Deleting the worktree deletes the evidence.

Steps:
1. In `.worktrees/llm-ledger`, run `git pull --ff-only origin llm-ledger`.
2. Match the file set of the precedent `remove-workload-fit-tasktype/assurance/2026-11-24-remove-tasktype-workload-fit/` on `origin/llm-ledger` (266 files).
3. Copy the run to `join-policy-await-all/assurance/2026-11-28-join-policy-await-all/`. Copy logs only after a secrets scan (D4). Include this handoff.
4. Run `verify_run.py --run-dir` on the archived copy. Expect the same result as the original.
5. Commit `chore: archive join-policy-await-all assurance run` and push with fast-forward only. Note the SHA.
6. Only then remove the local worktree and run `git fetch --prune`.

Done when: the path exists on `origin/llm-ledger`, the archived copy verifies, and P3 links the path and SHA.

### P2. Assurance gate record (decision D1)

Facts:
- PIT XML `verification/pit-audit/2026-11-28-join-policy/reports/head-9bbeee48.xml`: 603 mutants. KILLED 580, SURVIVED 11, NO_COVERAGE 8, TIMED_OUT 4.
- Manifest `acceptedExceptions`: 4 entries, all TIMED_OUT. The 19 SURVIVED and NO_COVERAGE entries appear only in `notes`, described as "not mutation-liveness exceptions".
- `assurance.md`: use `PASS WITH ACCEPTED EXCEPTIONS` "only when the manifest records every accepted exception and its required evidence and approval".
- `reproducible-runs.md`: an exception's disposition must be "allowed by the resolved host adapter". The adapter allows only TIMED_OUT under EXPECTED_MUTATION_LIVENESS.
- `verification/pit.md`: a residual nonblocking limitation needs an explicit maintainer disposition. The repository rule is met. The assurance rule is not.
- `verify_run.py` does not read PIT XML, so the run passes anyway.
- The report's last line and PR body line 96 both claim `PASS WITH ACCEPTED EXCEPTIONS` for PIT.

Options:
- (a) Default. Change the report's final gate line to a non-PASS status with the reason (for example `INCONCLUSIVE`; the maintainer chooses). Append a dated revision note to `notes`: the merge date, the unsupported PIT label, and this revision. Recompute `artifacts` hashes. `verify_run.py` will then exit non-zero, which is the correct result. Post a PR comment with the correction.
- (b) Add a residual disposition to the adapter, then start a new assurance run. The manifest's `adapter` section is frozen, so the existing run cannot take the new disposition. The scope of the phases is the maintainer's call.

Done when (a): the report's last line, the manifest notes, and the PR comment agree, and no PIT claim of PASS remains.

### P3. PR #88 text (decisions D2, D3)

Facts (current PR body):
- Line 131 `[x] No breaking changes`. Line 132 `[x] Breaking changes ...`. These conflict.
- Line 97 `[ ] Merge into dev/v0.5.0` is unchecked although the PR is merged.
- Line 96 claims PASS for PIT (see P2).
- Line 117 says "DeepSeek and GLM seats" for six rounds, with round-by-round findings (see P5).
- The local draft `tmp/pr/feat-join-policy-await-all.final.md` predates the merge and has `[ ]` on line 132. Do not reuse it as-is.

Steps:
1. Read the body and `updatedAt`. If it changed since your read, ask before replacing it.
2. Apply D2 and D3. Mark the merge box with the facts (merge commit `fb9dd43c`, 2026-11-29 UTC). Update line 96 per P2 and line 117 per P5.
3. Add the archive path and SHA (P1) to the evidence section.
4. Add a commit-map note: the merged commits were rebased. Map verified SHAs to dev SHAs by patch ID (`git cherry`).
5. Post with `gh pr edit 88 --body-file <file>`. Read back with `gh pr view 88 --json body` and compare with `diff`. Report any difference, including trailing newlines.
6. Post a PR comment that lists what changed and why.

Done when: the body and the comment match the verified facts, and every checkbox matches its fact.

### P4. Run artifact corrections (no decision needed)

Facts:
- `createdAt` `2026-11-29T01:05:59Z` was set by hand to the sanitizer output time. The manifest's first write (birthtime) is `2026-11-29T03:32:13Z`. Its last write is `2026-11-29T03:34:45Z`.
- `inputs/promoter-prompt.md` was written at `2026-11-29T01:50:56Z`, after generation started at `2026-11-29T01:07:56Z`. The other 23 inputs predate generation.
- `verify_run.py` checks only that `createdAt` exists.
- The commit count "fourteen" is wrong in two places: `report.md` line 4 and `verification-summary.md` line 11. The correct count is 13 (`729cb874..9bbeee48`). The other "fourteen" uses (report line 161, summary line 34) mean 14 duplicate candidates, which is correct.

Steps:
1. Do not edit `createdAt` or any other frozen field (Section 5).
2. Append a dated revision note to `notes`. It states the first-write time, that the manifest was written at finalization, that `promoter-prompt.md` was written mid-run, that commands 000, 001, and 050 were launched directly with reconstructed argv, and that the frozen head is not on dev (SHA map in P3).
3. Change the two commit counts to 13.
4. Recompute the `artifacts` hashes for changed files.
5. Run `verify_run.py` and `verify_package.py`.

Done when: no frozen field changed, the note discloses the points above, both counts say 13, and verifier results match P2.

### P5. Review record and rule (decision D5)

Facts (adversarial rounds):

| Round | Commit | Seats |
|---|---|---|
| 1 | `ce7b5cc2` | DeepSeek and GLM (two) |
| 2 | `6bd5d76e` | DeepSeek and GLM (two; first GLM attempt invalid, retried) |
| 3 | `e4dc3e01` | DeepSeek (one) |
| 4 | `9bbeee48` | DeepSeek (one; five commits) |
| 5 | `a9e70cd5` | GLM (one) |
| 6 | `96f2c39d` | DeepSeek (one) |

- The PR row (line 117) reads as two seats in every round.
- `review.md` line 36 says "Use two reviewers ...". Line 62 says "after three rounds ...". Neither says which rule covers commits after round 3.
- The final ledger commit was reviewed under a one-time exception.

Steps:
1. Replace the PR row with per-round seats and models (P3). Keep findings in the commit messages and the ledger.
2. Check `report.md` section 8 and `verification-summary.md` for two-seat claims. Correct them under P4.
3. Propose `review.md` rule text for D5. Candidate: "After the three-round cap, each later commit needs at least one reviewer on a different model. A new adversarial round needs two."
4. Keep the ledger exception one-time unless D5 says otherwise.

Done when: the PR and run documents show per-round seats, and the rule gap is either closed by an approved edit or listed as open in the PR comment.

## 5. Frozen fields (`reproducible-runs.md`)

- Never edit: `schemaVersion`, `runId`, `createdAt`, `package`, `adapter`, `workspace`, and everything under `inputs/`.
- Appended at finalization: `status`, `requiredGates`, `checks`, `acceptedExceptions`, `commands`, `artifacts`.
- `notes` is not defined by the spec. Keep it append-only and dated.
- Changing any hashed file requires a new hash in `artifacts` and a dated revision note.

## 6. Verification checklist

```bash
W=/Users/linqh/IdeaProjects/parallel-in-scope-new/.worktrees/join-policy-await-all
cd "$W"
gh pr view 88 --json state,mergedAt,mergedBy,mergeCommit,headRefOid
git fetch -q origin && git ls-remote --heads origin feat/join-policy-await-all          # no output
git fetch -q origin pull/88/head && git diff --stat ab4bf2d9 FETCH_HEAD -- core          # no output
git cherry origin/dev/v0.5.0 ab4bf2d9 | cut -c1 | sort | uniq -c                         # 20 x "-"
git rev-list --count 729cb874..9bbeee48                                                  # 13
gh pr view 88 --json body -q .body | grep -n "Merge into\|DeepSeek and GLM seats"
python3 -c "import xml.etree.ElementTree as ET, collections; r=ET.parse('verification/pit-audit/2026-11-28-join-policy/reports/head-9bbeee48.xml').getroot(); print(collections.Counter(m.get('status') for m in r.iter('mutation')))"
python3 .agents/skills/contract-first-assurance/scripts/verify_run.py --run-dir .contract-first-assurance/2026-11-28-join-policy-await-all
python3 .agents/skills/contract-first-assurance/scripts/verify_package.py
```

Expected: MERGED with `fb9dd43c`; no remote feature branch; no diff in `core`; 20 patch-equivalent commits; 13; the PR lines as in P3; PIT counts KILLED 580, SURVIVED 11, NO_COVERAGE 8, TIMED_OUT 4; `verify_run.py` OK until P2 changes the gate; `verify_package.py` OK.

## 7. Report back

- Decisions received (D0 to D5) and priorities completed or blocked.
- New commit SHAs (on dev or on a new branch) and the `llm-ledger` SHA.
- Output of the Section 6 checks.
- Anything not verified, marked as such.

## 8. Out of scope (medium and low)

- Rename the legacy-named adapter and its 6 live references in a separate PR. Keep archives and frozen copies unchanged.
- Bundle version 1.5.2 does not pin content: `ffc53025` changed `host-adapter.md` without a version bump. Record a bundle commit or file hash in future manifests.
- Duplicate pointers in `AGENTS.md` and the `project-delivery` skill: no change.
