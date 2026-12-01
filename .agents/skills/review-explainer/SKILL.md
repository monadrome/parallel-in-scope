---
name: review-explainer
description: Explain how a change works as a standalone HTML walkthrough with diagrams of its new concepts, decisions, and thread interleavings. Use when asked for an HTML or visual explanation of a branch, commit range, or PR, or to help a reviewer understand a mechanism before reading the diff. For what a PR changes or what to approve, use pr-brief.
---

# Review explainer

`pr-brief` tells the maintainer what to decide without reading code. This skill does the
opposite job: it reads the change so a reviewer can **understand the mechanism** before
reading the diff, and draws the parts prose explains badly: state machines, decision flows,
and which thread does what in which order.

Done when `scripts/check_page.py` passes on the page, every concept from step 3 and every
ordering claim appears on it, every claim names its source, every identifier was found at its
recorded path and revision, and every delivery gate the sources mention carries a status, plus
a reason for each non-pass.

## 1. Fix the range

Resolve both endpoints to commit SHAs and keep them for every later read:

- **Commit range** given by the caller: use its two endpoints as given.
- **Branch**: the head is the branch tip; the base is `git merge-base <head> <upstream>`, with
  `upstreamRef` from `.agents/project-baseline.json`.
- **PR**: the PR number must be all digits. Read
  `gh pr view "$pr" --json baseRefName,baseRefOid,headRefOid` and check the base name with
  `git check-ref-format --branch "$base_ref"`. Fetch both sides into sibling refs:

  ```bash
  git fetch -q origin "+refs/heads/$base_ref:refs/review-explainer/$pr-base" \
                      "+refs/pull/$pr/head:refs/review-explainer/$pr-head"
  ```

  Each fetched tip (`git rev-parse "refs/review-explainer/$pr-base"`, and `-head`) must equal
  its `baseRefOid` / `headRefOid`; when either differs the PR moved, so read the metadata and
  fetch once more, and stop if they still differ. The head is the fetched head tip, and the
  base is `git merge-base "refs/review-explainer/$pr-base" "$head"`. Stop and say so when a
  fetch fails.

Branch names, paths, and identifiers come from the repository or the PR, so pass them to
commands only as quoted shell variables, and give every path to Git as a literal pathspec.
Record `git log --oneline "$base..$head"` and
`git diff --name-status -M "$base..$head"`. Every tree read is pinned to a revision: new and
current code with `git show "$head:$path"`, old, deleted, or renamed-from code with
`git show "$base:$path"`, and the change itself with
`git --literal-pathspecs diff "$base..$head" -- "$path"`. The working tree is never a source.

## 2. Read in source order

Read until every claim the page will make has a source, in this order:

1. Commit bodies: `MUST:` / `MUST NOT:` lines, assurance dispositions, stated decisions.
2. Changed live contracts under `design/`, the `CHANGELOG.md` entry, and changed user docs.
3. The full diff of production code, files with the most added logic first, plus the base
   version wherever behavior changed.
4. Tests: their class Javadoc names the invariants and interleavings they pin.
5. `verification/race-claims/claims.json` entries whose `file` the range touches.

`verification/contract-tests/` stays unread (root `AGENTS.md` Context Loading); report its CI
job as pass or fail only. Mechanical bulk (renames, link rewrites, generated files) needs
one sample to prove the pattern.

## 3. List what a reviewer must learn

Build the **concept list** before writing anything. Account for every changed file: each one
contributes a concept below, is recorded as mechanical with a reason, or, under
`verification/contract-tests/`, is recorded as **unread by policy** with only the count of such
files and the hidden-contract job's pass or fail. A concept is
something the base lacks or behaves differently in:

- a new state, enum constant, reason, or result type;
- a new public method or type, or a changed precondition, exception, or default;
- a new ordering rule, wait, lock, thread handoff, or listener registration;
- a changed algorithm or computed result;
- a departure from how neighbouring operations or contracts behave;
- a defect found and fixed during the work (from commit bodies or the session).

For each concept record its definition site (path, symbol, revision), which existing
invariant it relies on or bends, and a grade: **review hard** when it touches cancellation,
interruption, deadlines, visibility, context propagation, executor binding, or queues, or
bends an invariant; otherwise **new**. Separately list what reviewers might assume changed but
did not, graded **unchanged**, with the evidence. Every ordering claim gets a diagram in step 4.

## 4. Write the page

Create `.agents/tasks/<topic>/` (git-ignored), copy [the template](references/template.html)
there as `explainer.html`, and replace every `@@REVIEW_EXPLAINER_...@@` field. Fill these sections in
order; write `none` in a section rather than dropping it.

| Section | Content |
|---|---|
| What it does | Purpose in two sentences; a before/after code pair when the change replaces a workaround |
| The decision | A state or decision diagram when the change has outcomes or states, plus a rules table |
| New concepts | One card per concept from step 3, with its grade tag and definition site, then the **unchanged** cards |
| Interleavings | One sequence diagram per ordering claim or fixed race: threads as lifelines, the window boxed, the old and new behaviour marked; name the test or race claim that pins it |
| Public API | Table of each public change, its kind (additive, source-affecting, behavioral), and what callers must do |
| Known limits | What the change deliberately does not cover, from the contract's rejected alternatives |
| Workflow lessons | Process facts a later contributor needs: gates that broke, commands with traps |
| Status | Each delivery gate named by the sources, with `pass`, `fail`, `blocked`, `pending`, or `skipped`, plus a reason for each non-pass |

**Escaping.** Every value taken from the repository, PR, or session (titles, commit text,
paths, symbols, code, diagram labels) is HTML-escaped: `&`, `<`, and `>` in text, and also `"`
and `'` in attributes. Such values go only into element text and the inert `title` and
`aria-label` attributes; ids, classes, links, styles, and SVG geometry are written by you,
never copied from a source. The page has no `<script>`, and its CSP allows inline styles alone.

Diagram rules:

- Draw inline SVG by hand. Keep a diagram to a dozen boxes; split a larger one.
- Use a diagram for states, decisions, and interleavings only; everything else is a table or card.
- Colour carries one meaning per page: green for the success or fixed path, red for the failing
  or old path, amber for a window or caveat.

Writing rules:

- Every claim names its source: a path and symbol, a test method, or a race-claim id.
- Define each term before using it; a reviewer without the session must follow the page.
- Quote at most a short code excerpt per card.

## 5. Check and deliver

- Run `python3 .agents/skills/review-explainer/scripts/check_page.py <file>`. It fails on a
  missing section, an unfilled field, a duplicate id or repeated attribute, unbalanced tags, a
  script or other active element, a CSP outside `<head>`, a dangling fragment link, a CSS escape,
  or anything that could load or navigate outside the page.
- Verify each identifier at its recorded path and revision, `<head>` for current code and
  `<base>` for removed code:
  `git --literal-pathspecs grep -q -F -e "$identifier" "$revision" -- "$path"`. A path under
  `verification/contract-tests/` is never recorded or searched.
- Open it (`open "$file"` on macOS) and give the path and a one-line summary per section in the reply.

Post nothing to a PR or chat; the page is a review aid, not a record. The pull-request skill
owns the PR description.
