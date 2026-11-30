---
name: pr-brief
description: Brief the maintainer on a pull request so they can decide without reading the diff. Use after a PR is opened or refreshed (the pull-request skill calls this), and when asked what a PR changes, what to read first, what is new, or whether it is safe to approve.
---

# PR brief

The pull-request skill writes the permanent record for history. This skill writes the
**briefing**: what the maintainer must learn, read, and decide, in about a page, from the PR's
metadata. Code stays unread unless step 3 names a core file.

Done when the maintainer can say what the PR is for, what is new to them, what to read first,
what could go wrong, and what is waiting on them, and every claim in the brief names where it
came from.

## 1. Gather without reading code

```bash
gh pr view <n> --json number,title,body,isDraft,additions,deletions,changedFiles,files,commits,reviews,comments,statusCheckRollup,updatedAt
git log --reverse --format='%h %s%n%b' <base>..<head>   # contract lines live in commit bodies
```

Read the description, commit subjects and bodies, the file list with sizes, check results,
open reviews and comments. Classify each touched path with the root `AGENTS.md` task routes and
mark protected paths (Protected infrastructure in
[verification-integrity](../../../verification/verification-integrity.md)).

## 2. Check the description against the diff

A refreshed PR drifts first in its description. Recount one number the body states (files,
ids, commits), confirm each commit falls under a commit-map row, and confirm each `Needs
maintainer` item is still open. Report a mismatch as the first line of the brief.

## 3. Read at most the core

Skip code when the description, commit bodies, and tests already state the behavior.
Otherwise read up to three **core** files: the changed non-test file with the most added
logic, plus the contract or test it is checked against. Skip mechanical bulk (renames, id or
link rewrites, generated files) after one sample proves the pattern. Name each file read.

## 4. Write the brief

Save to `tmp/pr/<branch with / replaced by ->-brief.md` and show it in the reply. Use these
sections, one to three lines each, and write `none` rather than dropping one:

- **What**: one sentence of purpose, size (files, +/-), route, and risk (low, medium, high with
  the reason).
- **New**: each feature, concept, or convention a reader must learn that did not exist
  before, with where it is defined. A concept the reader already knows is not new.
- **Read first**: up to three paths in order, then what to skip and how to recognize it.
- **Reader impact**: what existing readers, callers, or agents see differently afterward, what
  they lose, and what could confuse them.
- **Needs you**: each approval, protected-path review, decision, or open checkbox, with its
  effect.
- **Evidence**: checks passed, skipped (with reason), and not run; which claims were verified
  here against the diff and which are taken from the author.
- **Could break**: the likeliest failure and the cheapest check the maintainer can run to see
  it, as a command or a file to open.

Keep the brief standalone: define every term before use, give a pointer's target in words,
and quote no more than a line of code.

## 5. Deliver

Show the brief in the session. Post nothing to the PR (a comment notifies reviewers and the
body already holds the record). Send it to Feishu only when the maintainer asked for
notification, with the first three sections and the PR link.
