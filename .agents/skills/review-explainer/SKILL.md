---
name: review-explainer
description: Explain a change to its reviewers as a standalone HTML page with diagrams of its new concepts, decisions, and thread interleavings. Use when asked to explain a branch, commit range, or PR for review, to help a reviewer understand a change, or for an HTML explanation of one. For a one-page decide-or-approve brief from PR metadata, use pr-brief.
---

# Review explainer

`pr-brief` tells the maintainer what to decide without reading code. This skill does the
opposite job: it reads the change so a reviewer can **understand the mechanism** before
reading the diff, and draws the parts prose explains badly: state machines, decision flows,
and which thread does what in which order.

Done when the page has every section in step 4, every concept from step 3 appears on it,
every identifier on it was found at the head commit, every evidence item carries a status,
and the page loads with no network access.

## 1. Fix the range

Name the base and head as commit SHAs. For a branch, the base is
`git merge-base <head> <upstream>`, with the upstream from `.agents/project-baseline.json`; for a
PR, use its `baseRefOid` and `headRefOid`. Record `git log --oneline <base>..<head>` and
`git diff --stat <base>..<head>`. Every later read uses `git show <head>:<path>`, so a dirty
or moved checkout cannot leak into the page.

## 2. Read in source order

Read until every claim the page will make has a source, in this order:

1. Commit bodies: `MUST:` / `MUST NOT:` lines, assurance dispositions, stated decisions.
2. Changed live contracts under `design/`, the `CHANGELOG.md` entry, and changed user docs.
3. Production code: the changed files with the most added logic first.
4. Tests: their class Javadoc names the invariants and interleavings they pin.
5. `verification/race-claims/claims.json` entries whose `file` the range touches.

`verification/contract-tests/` stays unread (root `AGENTS.md` Context Loading); report its CI
job as pass or fail only. Mechanical bulk (renames, link rewrites, generated files) needs
one sample to prove the pattern.

## 3. List what a reviewer must learn

Build the **concept list** before writing anything. A concept is something the base lacks or
behaves differently in:

- a new state, enum constant, reason, or result type;
- a new public method or type, or a changed precondition, exception, or default;
- a new ordering rule, wait, lock, thread handoff, or listener registration;
- a departure from how neighbouring operations or contracts behave;
- a defect found and fixed during the work (from commit bodies or the session).

For each concept record where it is defined (path and symbol), which existing invariant it
relies on or bends, and a grade: **review hard** when it touches cancellation, interruption,
deadlines, visibility, context propagation, executor binding, or queues, or bends an
invariant; otherwise **new** or **unchanged**. Every ordering claim gets a picture in step 4.

## 4. Write the page

Copy [the template](references/template.html) to
`.agents/tasks/<topic>/explainer.html` (`.agents/*` is git-ignored) and fill these sections in
order. Write `none` in a section rather than dropping it.

| Section | Content |
|---|---|
| What it does | Purpose in two sentences; a before/after code pair in tabs when the change replaces a workaround |
| The decision | A state or decision diagram when the change has outcomes or states, plus a rules table |
| New concepts | One card per concept from step 3, with its grade tag and definition site |
| Interleavings | One sequence diagram per ordering claim or fixed race: threads as lifelines, the window boxed, the old and new behaviour marked; name the test or race claim that pins it |
| Public API | Table of each public change, its kind (additive, source-affecting, behavioral), and what callers must do |
| Known limits | What the change deliberately does not cover, from the contract's rejected alternatives |
| Workflow lessons | Process facts a later contributor needs: gates that broke, commands with traps; `none` when there are none |
| Status | Checklist of every delivery gate with `pass`, `fail`, `blocked`, `pending`, or `skipped` and a reason for each non-pass |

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

- Confirm each code identifier on the page exists at the head:
  `git grep -n -F '<identifier>' <head> -- core design docs`.
- Confirm the page parses and stays offline:
  `python3 -c "import html.parser,sys; html.parser.HTMLParser().feed(open(sys.argv[1]).read())" <file>`
  and `grep -nE 'https?://' <file>` returns no script, style, font, or image source.
- Open it (`open <file>` on macOS) and give the path and a one-line summary per section in the reply.

Post nothing to a PR or chat; the page is a review aid, not a record. The pull-request skill
owns the PR description.
