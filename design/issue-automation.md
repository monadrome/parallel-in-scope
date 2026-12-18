# Issue Automation: Triage and the Unattended Agent

An optional mechanism: triage issues, hand suitable tasks to a local agent for completion, and
merge into the current dev line (`dev/vX.Y.Z`). When and whether to release to `main` is always
the maintainer's decision; this mechanism never touches `main`. Without running the runner or
using its labels, the repository process is exactly as before. The implementation is in
`scripts/issue_agent/`, with `scripts/issue-agent.py` as the entry (`--help` lists commands and
local configuration).

## 1. Motivation

The bottleneck is not generating code but verifying and merging: unattended output is valuable
only when it can be trusted without line-by-line human reading. So this mechanism automates
exactly two things: triage, and enforcing the verification regimen [AGENTS.md](../AGENTS.md)
already has (tests, formatting, PIT, independent re-review) without a human in the loop. It
lowers no existing gate except the project gates §6 lists as outside the runner.

- MUST NOT merge changes into any branch other than the dev line; the target branch is the
  remote's latest `dev/vX.Y.Z`.
- MUST NOT close an issue on triage judgment alone; an issue is closed only when its fix has
  landed, with a `Landed in <sha>` comment, matching the maintainer's manual-closing
  convention.
- An issue with neither maintainer authorization nor a triage recommendation is left untouched
  by the runner.

## 2. Trust boundary

In a public repository anyone can write an issue, and the execution agent has a local shell —
issue text is an injection carrier.

- Trusted identities: author association OWNER/MEMBER/COLLABORATOR, and not a bot.
- The execution agent MUST only see text written by trusted identities: external authors'
  titles and bodies are withheld, and the task is defined by a maintainer comment; an external
  issue with no maintainer comment MUST NOT be executed. Bot comments (including CI summaries)
  and the runner's own marker comments do not count.
- The triage agent may read external text, but it has read-only tools (no shell, no network),
  and its output is validated against an enum whitelist; an external author's issue MUST be
  assigned to a human, and comments MUST NOT echo the model's free text.
- `agent/ready` counts as authorization only when the labeler has write or higher permission on
  the repository.
- Triage also invokes the model for external issues, so anyone opening an issue can make the
  runner spend money: total triage spend per tick is capped, maintainer issues are processed
  first, and the rest defer to the next tick.
- Residual risk: auto-merged changes entering the dev line trigger snapshot publication. When
  the snapshot workflow runs tests, the signing private key is already in the keyring, so
  agent-written test code runs in an environment holding that key. The passphrase appears in
  only two steps: the setup-java step importing the key, and the deploy step; Central
  credentials appear only in the deploy step. The step running tests has neither; the deploy
  step skips tests, and plugins are decided by `pom.xml`, which requires human merging. This is
  the same risk as a maintainer committing test code directly, constrained by the trust
  boundary and the gates.
- MUST NOT run a code-executing agent on GitHub `issues`/`issue_comment` events: the snapshot
  and release workflows restore the maven cache and hold publishing credentials, and an
  issue-triggered job would write into the default branch's cache scope — the combination is a
  Clinejection-style poisoning chain. The runner runs only on the local machine.
- In the execution agent's environment, GitHub credentials are neutralized (an invalid token,
  the credential helper emptied, the clone's push URL invalidated), and push, gh, and network
  commands are denied; pushing, opening PRs, and merging are done by the runner itself.

## 3. The label state machine

| Label | Applied by | Meaning |
|---|---|---|
| `priority/p0`–`p2`, `bug`/`documentation`/`enhancement`/`question` | triage suggests; humans may change | priority and type |
| `agent/eligible` | triage | judged suitable for unattended handling |
| `needs-decision` | triage or humans | awaiting the maintainer's decision; a veto for the runner |
| `agent/ready` | maintainer | authorizes the runner until the issue closes |
| `agent/working` | runner | claimed |
| `agent/review` | runner | all gates passed; awaiting human merge per the rules |
| `agent/blocked` | runner | stopped this time; a human removing it allows retry |

- State lives only in labels and the runner's two marker comments (triage, run); the runner
  itself stores no state.
- `needs-decision`, `agent/blocked`, `agent/working`, and `agent/review` are all vetoes: with
  any of them present, the runner does not select the issue.

## 4. The triage contract

- Reruns only when the hash of the issue's content (title, body, non-runner comments) changes;
  marker comments are updated in place, not spammed.
- For each label family (type, priority, routing), triage manages only the one it applied: if a
  human changes a label in the family, triage leaves that family alone; if a human deletes a
  triage-applied label, that label is recorded as suppressed and never re-added.
- The reasons for assigning to a human are a fixed enum: direction unsettled, public API shape
  unsettled, sensitive, insufficient information, already resolved, duplicate, external author.
  "Sensitive" covers the categories AGENTS.md routes to maintainer review: dependencies and
  plugins, file deletion, releases and credentials, and low-level concurrency primitives.
  Interactive agents carry these on a PR with `Needs maintainer` items; the runner merges its own
  PRs, so it hands them to a human instead. It also covers issues whose fix changes observable
  library behavior, every `bug` fix included, because Contract-Derived Verification classifies
  them as run required and that run is outside the runner (§6). Behavior-preserving refactors of
  concurrency-sensitive code and test changes that weaken or replace behavioral evidence are run
  required too. The runner therefore takes documentation, tooling, added tests, and mechanical
  changes for which no run-required condition holds.
- Triage does not close issues and does not apply `duplicate`; suspected duplicates are only
  hinted in a comment.

## 5. Selection and claiming

- Candidates = no veto labels, plus one of: an authorized `agent/ready`; or `agent/eligible`, a
  trusted author, priority within the automatic set (default p0, p1), and a triage conclusion
  still valid for the current content.
- Ordering: priority, then explicit authorization, then smaller issue number.
- Backpressure: when agent PRs awaiting human merge reach the cap, no new tasks are started. An
  issue explicitly named on the command line counts as authorization and is exempt from this
  limit, but still subject to veto labels.
- Only one runner per machine at a time (a file lock). Across machines, the claim label
  `issue-agent-claim/issue-<n>` provides mutual exclusion: it is created atomically on GitHub,
  and a creation failure means giving up; it points at a claim commit recording the machine ID,
  the run, and the creation time. The machine ID is a random value stored in the state
  directory — not the hostname, because hostnames can collide; the creation time is written in
  the commit message, not relying on GitHub's date format.
- Deleting a claim MUST first confirm the label still points at this run's claim commit
  (compare-then-delete), never deleting someone else's claim. A claim whose ownership or time
  is unreadable is left alone, with the maintainer notified once; a claim created more than one
  hour in the future is treated as unreadable likewise.
- Each run's wall-clock time is shorter than the claim's time limit minus a margin; it stops at
  the limit. Before merging, it MUST confirm this run still holds the claim, otherwise abandon
  the merge.
- Recovery follows the claim label. A local claim is necessarily stale (while holding the lock,
  no run is running locally); it is settled per §8's recovery order and then the claim is
  deleted. Another machine's claim counts as expired only after its time limit.
  Recheck the claim SHA after reading the issue and again after recovery reads
  the outcome or PR state. If ownership changed, leave
  the claim, PR and issue alone. For a matching run marker, recover per §8.
  Block abandoned work with no marker. Never overwrite a different run's
  marker or labels. Release only the observed claim.
  An issue with no claim but a local `agent/working` label is
  recovered per its run marker likewise.

## 6. Execution and gates <a id="execution-and-gates"></a>

Each run uses an independent clone and a unique branch `auto/issue-<n>-<slug>-<run>`, never
touching the maintainer's working tree (a shared working tree gets rewritten by concurrent
sessions and jdtls).

1. Implementation: the agent completes per AGENTS.md and commits locally, returning a
   structured report (title, summary, contract items, verification, PIT classification,
   whether the issue is completed, whether compatibility is broken).
2. Local gates are executed by the runner, not trusting the report: a clean working tree; new
   commits exist; the path policy; `spotless:check` and `clean verify` on a clean export of
   HEAD, confirming javac really compiled the main sources; the repository check scripts;
   reverse verification for bug issues (revert only main sources, and the new tests must go
   red; main sources changed without test classes changed → inconclusive, to a human); changed
   main sources require a PIT report newer than the last edit, counted item by item by PIT's
   raw statuses (`TIMED_OUT`, `MEMORY_ERROR` count as detected per PIT convention but are not
   merged into `KILLED`); when a mutant has no test conclusion (such as `RUN_ERROR`) or the
   report evaluated no mutants at all, the conclusion is inconclusive → to a human; the title
   is a lowercase Conventional Commit. Failures go back to the same session for fixing, with a
   round cap.
3. Push and open a PR targeting the dev line; old agent PRs for the same issue are closed.
4. Independent re-review: another model and tool (codex, read-only sandbox) reviews the diff
   against the contracts. Blocker/major findings go back to the agent for reproduction and
   disposition (retain, downgrade, reject — rejection needs evidence) and fixing; re-review
   rounds are capped, and each round's conclusion is posted on the PR. The runner accepts
   a complete review object on its own or in a standalone Markdown JSON fence.
   An optional Review or Code Review heading may include a bracketed reference.
   Other surrounding prose goes to the maintainer because it may contradict
   the verdict. Keep readable notes from malformed replies for the same
   reason and stop for a maintainer. A partial finding cannot support approval.
   Nested or truncated wrappers can supply objections only. An unknown severity counts as major. A conclusion without a `findings`
   list is no conclusion.
   If a reply has no usable conclusion, finding, objection or readable notes,
   retry once with a "JSON only" requirement. A second missing verdict or invalid assessment blocks delivery.
   A timeout or nonzero reviewer exit cannot approve a change. After process
   cleanup, inspect any reply from that attempt. Preserve any explicit
   `run-required` objection from this attempt, even when the envelope is
   malformed or the process failed. Retain readable findings from any
   attempt. When findings accompany a failed process or incomplete
   assessment, record the assessment as unconfirmed and stop for a maintainer.
   Retrying a missing decision must never erase a finding or an explicit
   request for changes. Keep complete findings around a malformed item or
   in a truncated list. Retain the reasons from separate objections. A repeated JSON key invalidates
   approval. Decoding escaped text preserves objections in duplicate fields.
5. Read the check runs by commit SHA. Wait for the same check IDs on
   consecutive verified polls and require the final set to have completed.
   Each check must identify the reviewed PR, base branch, base SHA and head SHA.
   Hand off to a maintainer when that association is missing or the set is
   truncated. Failure logs go back to the agent, and re-review follows the fix. A workflow
   chained by `workflow_run` that appears later than other checks is outside the wait scope;
   this repository has none. Waiting on check suites instead was rejected: a suite that never
   runs would hang the wait.
6. Rebase onto the dev line's latest before merging. Recheck all gates including
   PIT evidence, independent review and CI for a new head. For changes under
   `core/src/main/java`, check the module report at
   `core/target/pit-reports/mutations.xml`. Only the implementer runs PIT.
   Reject reports older than a changed production, test, helper or build input.
   The raw XML does not identify a commit. A passing tally still needs a
   maintainer to confirm the final inputs before merge. A rebase requires
   fresh evidence on the new head. If local gates stop an unpublished rebase,
   report both the published head and the unpublished range. Save `held.patch`
   in the run directory unless path policy or the secret scan prohibited
   the change. The maintainer must recheck local gates, applicable PIT
   evidence, review and CI on the final commits. When only the base
   changes, refer the PR to a maintainer because head-keyed CI may be stale.
   A clean verdict on the previous range cannot confirm the new one. Stop for a
   human on conflict, any post-rebase finding or inconclusive results.

Three project gates are outside the runner, because their tooling belongs to each contributor's
workflow rather than the repository (`contributing/delivery.md`):

- Contract-derived verification: triage routes behavior-changing issues to a human
  (`sensitive`) before an implementation run is spent, and the implementing agent stops with `needs-decision` when its change is
  run required. Otherwise its first commit body and the start of its summary carry the
  `assurance: SKIPPED` disposition, so the PR description and the squash commit keep it after
  truncation. The independent reviewer MUST assess the entire diff and explicitly
  confirm eligibility with a reason. The PR comment records the reviewer, base and
  head, decision and rationale. A clean finding list alone cannot establish eligibility.
  Missing or incomplete records, a reviewer objection or a required run result in
  `run-required` and `needs-decision`. The runner MUST NOT merge or let the implementing
  agent downgrade that decision. Giving the runner its own contract-derived run was
  rejected for now: it would bring the assurance tooling back into the repository. Reverse by
  adding that run to a contributor workflow the runner invokes and narrowing the triage rule.
- Refactoring review: the runner does not run it, and the agent's report says so. Runner PRs
  therefore merge without that pass. Requiring a human merge for every code change was rejected
  for now because it would end unattended merging of code; the maintainer may reverse this by
  adding the pass to a contributor workflow the runner invokes.
- Adversarial review: the runner does not run it for public API, documented-contract, or
  concurrency-sensitive changes; the codex re-review is the only independent review. Triage
  sends unsettled API shapes and behavior-changing issues to a human, so what remains is a
  pinned, mechanical API shape.

Path policy:

- Forbidden (stop immediately, do not push): suspected secret files; suspected credentials in
  added lines; modifying an existing ADR.
- Local-only (gates still run, but MUST NOT be pushed): `.github/workflows/`,
  `.github/actions/`. GitHub would run their workflows on push with repository secrets, before
  a human ever looks. Such changes are saved as patches in the run directory, transitioned to
  `needs-decision`, and pushed by the maintainer personally. The runner's token should also
  lack the `workflow` scope, so GitHub rejects such pushes as a backstop.
- Human-merge-required: deletions or renames, `.github/`, `.mvn/`, `pom.xml`, new ADRs,
  `scripts/` (the runner and gate scripts), `contributing/` (the mandatory
  delivery rules and references), `.agents/` (the development-line baseline), `verification/verification-integrity.md` (the
  protected integrity contract), any `AGENTS.md`/`CLAUDE.md`, and this document. An agent must
  not loosen its own guardrails, rewrite its gates, or rewrite its own instructions unattended.
  Other `design/` documents stay outside this list, because a contract change must land in the
  same commit as its implementation. `mkdocs/mkdocs.yml` stays outside it too: adding a documentation
  page must change it, so requiring a human for it would block ordinary documentation work.

These guardrails defend against mistakes and naive injection, not a sandbox: the execution
agent still has local filesystem read access. The trust boundary (§2) guarantees the
instructions fed to it come only from the maintainer, with credential scanning and GitHub's
push protection as backstops.

When triaging a maintainer-opened issue, only maintainer comments are given to the model:
external comments must not speak through a maintainer issue's public comments.

## 7. Merging

- When no human is needed, squash-merge into the dev line with `--match-head-commit` pinning
  the verified head; the merge commit carries contract items and `Closes`/`Refs`.
- Before review and before reporting a confirmation, compare the published PR
  head and assurance summary with the last published local record. Before
  replacing a PR description during a fix, check the entire previous body
  both before and after pushing. If the remote record cannot be read before
  pushing a rebase, hold the unpublished range. Before merging, MUST recheck
  the head, assurance summary and reviewed base SHA. A mismatch stops automatic landing. Edited
  remote prose never becomes reviewer input.
- Before merging, MUST re-read the PR's target branch: a PR may have been retargeted, and
  anything other than the current dev line refuses the merge. A window remains between reading
  and merging (GitHub's merge API cannot be conditioned on the target branch), so read once
  more after merging; if the target is not the dev line at that point, judge failure and
  notify the maintainer.
- When the maintainer merged the same PR first, treat it as merged, not as a failure.
- When a human is needed, stop at `agent/review` with the PR kept mergeable; after the
  maintainer merges, the next tick closes the issue.
- When the report says "issue not completed", merge without closing, transitioning to
  `needs-decision`.

## 8. Failure and recovery

- Each agent call's spend cap is the smaller of "the per-call cap" and "the run's remaining
  budget"; no further calls once the remaining budget is exhausted. The re-review side (codex)
  has no spend parameter, is bounded only by timeout, and does not count into run spend.
- Wrap-up:
  1. Write the terminal state into the local run directory first.
  2. Confirm the claim. When taken over, only notify the maintainer; MUST NOT rewrite the
     successor run's markers and labels. Reading a claim: only 404 means no claim; other
     failures count as "unknown" and wrap-up proceeds as usual (claim deletion is
     compare-then-delete and cannot hurt a successor).
  3. Write the run marker, change labels, convert blocked PRs to drafts.
  4. Delete the claim last.

  A GitHub failure at any step only leaves the claim for the next tick — it never crashes the
  tick.
- Wrap-up, recovery, timeout reclamation, and post-maintainer-merge cleanup share one settling
  step: write the marker, change labels, convert blocked or needs-decision PRs to drafts. When
  a draft conversion fails on an open, ready PR, keep the claim for recovery.
  On expiry, retry the draft transition for that run’s terminal marker even
  after the working label is gone. Fetch an issue missing from the open list
  directly, since it may have closed before its PR. Leave any successor run alone.
  When the PR state is unreadable, no draft conversion. When the PR is already merged or closed,
  draft conversion is rejected by GitHub and the runner does not treat it as a failure.
- When recovering a locally stale run, take the terminal state in this order:
  1. The local terminal-state record. The record must belong to the same issue and this
     machine, or it counts as absent.
  2. The terminal state on the run marker.
  3. Read the PR recorded on the run marker:
     - merged: transition to `needs-decision`, not `agent/blocked`, to avoid redoing landed
       work;
     - still open: convert to draft, transition to `agent/blocked`;
     - unreadable: keep the claim for the next retry; only after 3 consecutive unreadables
       transition to `agent/blocked`.
- Cleanup is isolated issue by issue: one issue's error only defers it to the next tick, never
  interrupting the others.
- When the target branch is unreadable after merging, transition to `needs-decision` rather
  than closing the issue as "merged into the dev line".
- On stop: apply `agent/blocked` (or `needs-decision`), convert the PR to draft, state the
  reason in the run comment, keep the local log; when a notification command is configured,
  receive a one-line summary.
- Retry = the maintainer removes `agent/blocked`; `agent/ready` is kept as authorization and
  need not be re-applied.
- Scheduled tasks (launchd) carry only a minimal environment like `PATH` and `HOME`: model
  credentials are read from `~/.claude/settings.json`'s `env`, gh uses the keychain login, and
  codex reads its own configuration.

## 9. Rejected alternatives and reasons

- Cloud execution (gh-aw, claude-code-action, etc.): this repository's release workflows share
  a cache scope with issue events, and the independent re-review depends on the local codex
  configuration. Cloud suits read-only triage at most, and the current issue volume does not
  need it.
- Unconditional auto-merge: builds, CI, dependencies, and the runner's own changes must be seen
  by a human. Everything else only enters the dev line, with the maintainer as the gate before
  release to `main`.
- Auto-closing (dedup, expiry): the lesson from the Claude Code repository is that bot closing
  scatters real problems. This mechanism closes no issue without a landed fix.
- One long-lived session looping over the queue: a session can be silently interrupted by
  external causes such as Stop hooks. Replaced by an external loop, one bounded headless
  session per task, judging progress by side effects like pushes and PRs.
