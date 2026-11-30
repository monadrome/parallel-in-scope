---
name: prepare-for-release
description: Prepare, publish, and close out a parallel-in-scope release from the development line through Maven Central and the next development line. Invoked only explicitly by the maintainer.
disable-model-invocation: true
---

# Prepare for release

The happy path for releasing `X.Y.Z` from `dev/vX.Y.Z` (the line named in
`.agents/project-baseline.json`). Invoking this skill authorizes the release actions named
below. It does not authorize upgrading dependencies or changing public API beyond the decisions
the maintainer makes in step 4. Releases carry only the release; dependency PRs wait for the
next line.

Work in this session: plan and execute each step here, in worktrees under `.worktrees/`, and
commit after every logical change so an interrupted run loses little. Use subagents for
read-only audits and for review, each reviewer on a model family different from yours (load
`llm-aware`). The one delegated implementation is the page rebuild in step 3, which the
maintainer wants built by an agent that has never seen the old pages. Build on JDK 25 (`export JAVA_HOME=$(/usr/libexec/java_home -v 25)`). Keep
`verification/contract-tests/` sources unread: use only the pass/fail status of its job.
Write task records under `.agents/tasks/release-X.Y.Z/` in the main checkout (the release tree
has no `.agents/`).

`NEXT` is the next minor version after `X.Y.Z` (`0.5.0` → `0.6.0`), so the next line is
`dev/vNEXT` and its version `NEXT-SNAPSHOT`.

Done when `X.Y.Z` resolves from Maven Central, the GitHub Release shows the concise changelog as
Latest, `dev/vNEXT` is pushed with `NEXT-SNAPSHOT`, and the step 13 handover is reported.

## 1. Audit

Fetch, confirm the dev line is level with its upstream, find the last release tag, and launch
four read-only audits in parallel, each writing one report:

- **readiness**: release procedure, every version string to change, CHANGELOG coverage of
  `git log <last-tag>..HEAD`, release-blocking BACKLOG items, repository hygiene, CI on the tip;
- **docs-en** and **docs-zh**: every user page against HEAD source (removed or renamed API
  names, contradicted contracts, version framing, broken links, en/zh parity);
- **design-api**: proposals landed or due, contracts contradicting HEAD, the public API diff
  since the last tag (`scripts/check-api-surface.py`), ADR and `[beta]` markers to flip, and
  whether `demo/` and `integrations/` still compile against the snapshot.

Done when the four reports exist and are merged into one blocker / should / nice checklist with
the maintainer decisions listed separately.

## 2. Clean the checkout

Release builds run from a clean tree. Move untracked scratch (scratch tests, reports, drafts)
into the git-ignored `tmp/scratch/`, save stray diffs there as patches before restoring them,
stash unrelated in-progress work with a descriptive message, and delete tool output
(`.DS_Store`, `__pycache__`, `.idea`). Done when `git status --short` is empty.

## 3. Fix the development line

Land the audit's non-gated fixes on `dev/vX.Y.Z`, one logical change per commit, each with its
narrow check, under the project-delivery skill:

- `integrations/` and `demo/` compile and pass against the installed snapshot;
- live design contracts use the current API vocabulary;
- frozen migration guides match their tag (`git diff <tag> -- docs/*/migration-*.md` empty);
- CHANGELOG `[Unreleased]` covers every user-visible change, each breaking entry
  self-contained with its migration action (no new migration guides; published ones stay
  frozen);
- landed BACKLOG entries removed;
- READMEs carry only what a library user needs: build and maintainer detail lives in
  `CONTRIBUTING.md`.

Rebuild the interactive and HTML pages (`docs/en/interactive-demo.html`,
`docs/zh/visuals/*.html`, `design/runner-interrupt-explainer.html`) with a fresh agent that sees
only HEAD source, the user guide, the quickstart, the design contracts, and `demo/`, never the
old pages: it first writes a core-feature inventory, then every inventory item appears on the
guide and demo pages and every API name matches source. English for pages outside `docs/zh*/`.

Done when each fix has an approving different-family review and the pages pass a headless
browser console check.

## 4. Settle release blockers

Publication prerequisites, committed on the dev line before step 5:

- every published POM carries `licenses`, `developers`, and `scm`, and the GPG `release`
  profile signs every reactor artifact (verify with `mvn -Prelease help:effective-pom`);
- `release.yml`: the "Verify Java 8 consumers" `LIBRARY_VERSION` is `X.Y.Z` and the
  `workflow_dispatch` default tag is `vX.Y.Z` (a workflow edit: maintainer approval).

Maintainer decisions: for each public API alias or proposal that would freeze with the
release, give a recommendation with its trade-off and apply the answer. Removals take the
public-API route with PIT evidence.

Done when both prerequisites are committed and verified, and each decision is applied or
explicitly deferred by the maintainer.

## 5. Flip the version on a side branch

On `release-X.Y.Z-flip`, cut from the dev-line tip, one commit each: user documentation framed
for the released `X.Y.Z` (install examples, banners, links pinned to `vX.Y.Z`), demo
documentation, issue templates, contracts and ADRs marked stable, and `chore: set release
version X.Y.Z` (every POM, the consumer default, `scripts/verify-maven-central.sh`, CHANGELOG
`[X.Y.Z] - <date>`). Set the parent version in `verification/contract-tests/pom.xml` with a
one-line edit. This branch never merges into the dev line before the release.

Done when `mvn clean install`, the demo tests, `scripts/test-verify-maven-central.sh`, and
`mkdocs build --strict --config-file mkdocs/mkdocs.yml` pass on the flip tip.

## 6. Push the development line

`git fetch` and rebase onto the upstream. On a conflict, stop and report it; when the
maintainer directs a resolution, keep each side's own changes (ownership). Rerun the checks in
[verification](references/verification.md) and push. Rebase the flip branch with
`git rebase --onto <new-tip> <old-tip>` so only its own commits replay.

Done when `git rev-list --left-right --count origin/dev/vX.Y.Z...HEAD` prints `0 0` and
`git merge-base --is-ancestor origin/dev/vX.Y.Z release-X.Y.Z-flip` succeeds.

## 7. Build the release branch

Cut `release/vX.Y.Z` from `origin/main` and build it to the
[release tree](references/release-tree.md), in this order:

1. If the last release tag is not an ancestor of `main`, a baseline commit whose tree equals that
   tag.
2. `chore: remove agent and maintainer-process tooling from the release tree`.
3. One commit per feature, grouped by the CHANGELOG entries: each file is committed whole in the
   feature that changed it most on the dev line; a pure module move goes first so later diffs
   show only real changes.
4. Link rewrites from kept files into removed paths, folded into the commit that owns each file.
5. `docs: add the user-facing X.Y.Z changelog`: Highlights, Breaking changes (each with the
   one-line replacement), Fixes, Build; a link to the detailed dev-line section.

Fix review findings with `fixup!` commits and `git rebase -i --autosquash` so the per-feature
history stays clean. Done when `git diff <flip-tip> release/vX.Y.Z` is only the tooling
removal, the link rewrites, and the changelog section, the full
[verification](references/verification.md) list passes on the tip, and two different-family
reviewers approve.

## 8. Open the release pull request

Push `release/vX.Y.Z` and open `release: vX.Y.Z` into `main` with sections Summary, Commits,
Verification, and Maintainer steps. Done when every CI job is green except the base-comparison
gates listed in [release tree](references/release-tree.md#expected-gate-behavior), each
explained in the PR and accepted by the maintainer. Build, test, and release-safety failures
are fixed on the branch before merge.

## 9. Merge

The maintainer merges with a rebase merge, keeping the per-feature commits. Done when
`git diff origin/main origin/release/vX.Y.Z` is empty and CI, CodeQL, and Deploy Documentation
are green on `main`.

## 10. Tag and publish

```bash
git tag -a vX.Y.Z <main-tip> -m "vX.Y.Z" && git push origin vX.Y.Z
gh workflow enable release.yml            # a disabled workflow ignores the tag push
gh workflow run release.yml --ref main -f tag=vX.Y.Z   # when the tag push started no run
gh run watch <run-id> --exit-status
```

Done when every Release job step succeeds, including "Publish to Maven Central".

## 11. Confirm the publication

```bash
awk '/^## \[X.Y.Z\]/{f=1;next} f&&/^## \[/{exit} f' <(git show origin/main:CHANGELOG.md) > /tmp/notes.md
gh release edit vX.Y.Z --notes-file /tmp/notes.md --latest
bash scripts/verify-maven-central.sh X.Y.Z     # from the dev line
```

The release job's `--generate-notes` body is replaced because older tags sit on another
history. Done when the release is Latest with the changelog body and the verify script passes
for `parallel-in-scope` and `parallel-in-scope-parent`.

## 12. Open the next development line

On `dev/vNEXT`, cut from the dev-line tip:

1. Cherry-pick the flip commits.
2. `git merge -s ours origin/main`, so `vX.Y.Z` is an ancestor and the next release PR compares
   against this release.
3. `build: open the NEXT-SNAPSHOT development version`: every POM, the consumer, the
   contract-test parent, the verify script default and its test, core scm tag `HEAD`.
4. `chore: move the development line to dev/vNEXT` with `MUST:` / `MUST NOT:` lines:
   `.agents/project-baseline.json`, `AGENTS.md`, `operations.md` (stable examples now
   `X.Y.Z`), the scoped `AGENTS.md` files, skills, `refactoring-review/config.json`, and the
   gate default bases.
5. `ci: point workflows and Dependabot at dev/vNEXT` (`ci`, `codeql`, `dependency-audit`,
   `snapshot`, `dependabot.yml`; `release.yml` stays).
6. Published pages link `blob/main/`, not the old line.

Done when `git grep` finds the old line only in history records, the
[verification](references/verification.md) list passes, a review approves, and the branch is
pushed.

## 13. Hand over

Report to the maintainer what remains theirs: syncing `snapshot.yml` and `dependabot.yml` to
`main` (GitHub reads both from the default branch), closing superseded release PRs, retargeting
or closing dependency PRs on the old line, and keeping the old dev branch (release-tree links
point at it). Remove the release worktrees and local branches after committing any PIT evidence
to `llm-ledger`, and restore stashed work. Done when `git worktree list` shows no release
worktree, `git branch --list 'release*'` is empty, and `git stash list` holds nothing from this
release.
