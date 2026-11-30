---
name: pr-brief
description: Brief the maintainer on a pull request so they can decide without reading the diff. Use after a PR is opened or refreshed (the pull-request skill calls this), and when asked what a PR changes, what to read first, what is new, or what to check before approving.
---

# PR brief

The pull-request skill writes the permanent record for history. This skill writes the
**briefing**: what the maintainer must learn, read, and decide, in about a page, from the PR's
metadata. Code stays unread unless step 3 names a core file.

Done when all seven sections of step 4 are present, every claim names its source, and every
non-pass check, open review request, and `Needs maintainer` item appears under Evidence or
Needs you.

## 1. Gather without reading code

```bash
gh pr view <n> --json number,url,title,body,isDraft,baseRefName,baseRefOid,headRefName,headRefOid,additions,deletions,changedFiles,files,commits,reviewDecision,reviewRequests,latestReviews,comments,statusCheckRollup,mergeStateStatus,updatedAt
gh api graphql -f query='query($o:String!,$r:String!,$n:Int!){repository(owner:$o,name:$r){pullRequest(number:$n){reviewThreads(first:100){nodes{isResolved}}}}}' -f o=<owner> -f r=<repo> -F n=<n> --jq '[.data.repository.pullRequest.reviewThreads.nodes[]|select(.isResolved|not)]|length'
git fetch -q origin pull/<n>/head:refs/pr-brief/<n>   # read files with git show refs/pr-brief/<n>:<path>
```

`<base>` is `baseRefOid` and `<head>` is `headRefOid`. Read the description, each commit's
`messageHeadline` and `messageBody` (contract MUST lines live there), the file list with
sizes, check results, the review decision, `mergeStateStatus`, requested reviewers, the count
of unresolved review threads, and comments. Classify the PR
as a whole: apply every root `AGENTS.md` task route its paths match, report the strictest,
and mark protected paths (Protected infrastructure in
[verification-integrity](../../../verification/verification-integrity.md)).

## 2. Check the description against the diff

A refreshed PR drifts first in its description. Recount one number the body states (files,
ids, commits) when it states any; when it has a commit map, confirm each commit falls under a
row; confirm each `Needs maintainer` item is still open. Report a mismatch as the first line
of the brief.

## 3. Read at most the core

Skip code when the description, commit bodies, and tests already state the behavior.
Otherwise read up to three **core** files: the changed non-test file with the most added
logic, plus the contract or test it is checked against. Skip mechanical bulk (renames, id or
link rewrites, generated files) after one sample proves the pattern. Name each file read.

## 4. Write the brief

Run `mkdir -p tmp/pr`, save to `tmp/pr/<headRefName with / replaced by ->-brief.md`, and show it
in the reply. Use these
sections, one to three lines each, and write `none` rather than dropping one:

- **What**: one sentence of purpose, size (files, +/-), route, and risk (low, medium, high with
  the reason).
- **New**: each feature, concept, convention, or workflow the PR adds that the base branch
  lacks, with where it is defined. Start from the description's `New` section and check it
  against the diff. A missing, incomplete, or unsupported item is a description mismatch: report
  it first and send the PR back through the pull-request refresh, which owns the description.
  A runner-rendered PR (`auto/issue-*`) has no `New` section by design; derive New from the
  diff and report no mismatch.
- **Read first**: up to three paths in order, then what to skip and how to recognize it.
- **Reader impact**: what existing readers, callers, or agents see differently afterward, what
  they lose, and what could confuse them.
- **Needs you**: each approval, protected-path review, decision, or open checkbox, with its
  effect.
- **Evidence**: each check with a status of `pass`, `fail`, `blocked`, `inconclusive`, or
  `skipped` and a reason for every non-pass, including pending required checks and the review
  decision; which claims were verified here against the diff and which are taken from the author.
- **Could break**: the likeliest failure and the cheapest check the maintainer can run to see
  it, as a command or a file to open.

Keep the brief standalone: define every term before use, give a pointer's target in words,
and quote no more than a line of code.

## 5. Deliver

Show the brief in the session. Post nothing to the PR (a comment notifies reviewers and the
body already holds the record). Send it to Feishu only when the maintainer asked for
notification, with the first three sections and the PR `url`.
