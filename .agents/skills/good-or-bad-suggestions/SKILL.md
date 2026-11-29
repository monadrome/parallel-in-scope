---
name: good-or-bad-suggestions
description: List ROI-ranked improvement ideas with confidence labels and kill facts, then deep-check the numbers the user picks. Invoked only explicitly by the user.
disable-model-invocation: true
---

# Good or bad suggestions

An idea is a claim about a system someone else built and still owns. This skill has two modes:

- **Listing** (the steps below): cheap grounding, then a numbered idea file, then stop.
- **Deep check**: when the user picks idea numbers ("explore 2, 5"), in this session or a new
  one, read [references/deep-check.md](references/deep-check.md) and follow it. Listing does not
  load it.

Both modes follow one rule of evidence: **kill on a fact, keep on a fact.** A doubt is not a
kill and a habit is not a reason to keep. Today's design is one more suggestion and gets the
same burden of proof.

## Shared terms

### Confidence label

How the idea's load-bearing premises are known. An idea gets one label, its weakest premise's:

- `probed`: running code in this session settled it: a probe, an existing test, or the system
  itself (deep check only).
- `read`: you read the line that settles it in this session; cite `path:line`, or the class and
  member for `javap` output.
- `reasoned`: inferred from things read, but the settling line was not read.
- `assumed`: recollection, convention, or another model's say-so.

The idea needs its kill fact to be false, so "the kill fact is false" is one of its premises. An
idea whose kill fact is unchecked is therefore at most `reasoned` or `assumed`, however well its
other premises are read. Do not give the kill fact a label of its own.

Library and runtime behavior is `read` only from the version the project pins: its source, or
`javap` output for its jar. Both are read-only, so listing may use them too.

### ROI bucket

Score against the goal sentence:

- **Value** H (removes a real hazard or lasting cost), M (noticeable improvement), L (tidiness).
- **Cost** S, M, L: implementation, user migration, tests and documents touched, change risk.
- **Window** `closing` when the change gets dearer after a known event (a release freezing API),
  else `open`. A closing window raises the bucket one step, up to A.

| Value \ Cost | S | M | L |
|---|---|---|---|
| H | A | A | B |
| M | A | B | C |
| L | B | C | C |

Sort by bucket, then confidence (strongest first), then cost (S first). The sort informs the
recommendation; when you would order differently (a dependency, a release requirement), keep
the sort and say why.

### Idea file

One Markdown file per subject, holding the numbered ideas and the **rejected list**. It is the
single canonical record for the subject, rejected rows included, and how a new session finds
"idea 5". Location: the path the caller names; else the existing idea file
for the subject; else `ideas-<subject-slug>.md` in the project's notes or task folder.

```markdown
# Ideas: <subject>

Goal: <goal sentence>
Listed: <date>, <commit or version>
Grounding:
- <path>: <what it establishes>

## Ideas

| # | Idea: change and benefit | Bucket | Confidence | Kill fact | Status |
|---|---|---|---|---|---|
| 1 | <one line> | A/B/C | read/reasoned/assumed | <the one fact that would kill it> | listed / <verdict>, see <report path> |

## Rejected

| # | Idea | Kill reason | Evidence | Checked at | Revives if | Depth |
|---|---|---|---|---|---|---|
| R1 | <one line> | <the fact that decided it> | `path:line` or command and output | <date>, <commit>, <dependency versions used> | <a concrete change> | cheap / deep |
```

Numbers are permanent: new ideas take the next free number, and a rejected idea keeps its `R`
number. A rejected row's kill reason is a fact a reader who missed this run can re-check; its
"Revives if" names a dependency version, contract section, release state, or requirement.

### Rejected records

The idea file's rejected list plus the project's own records of rejected directions: idea
graveyards, decision-log entries marked rejected or not adopted, contracts' rejected
alternatives, and proposals' rejected directions. An idea **matches** a record only when the
record rejected the same change for a reason that still applies to it; a record about a
different change with a similar name is grounding, not a match.

A rejected row goes **stale** when the files or dependency versions its evidence cites have
changed since "Checked at". Check with `git diff --stat <commit> HEAD -- <evidence paths>` and
the build file. Re-read a stale row's evidence before relying on it: if the fact holds, update
"Checked at"; if not, the idea returns to the list with a note on what changed.

## Listing steps

1. **Scope.** Write the goal sentence (for example, "public API to shrink or harden before the
   1.2 release"). Find the idea file for the subject (files starting `# Ideas:`, searched by
   subject keywords too) and the project's rejected records. Read each one, and stale-check
   every rejected row.
   _Done when_ the goal sentence is written, every idea file and rejected record found is read
   with its stale rows re-checked, and the searches that found nothing are recorded.

2. **Ground.** For each area the ideas will touch, read its owning contract or design document,
   including its rejected-alternatives and decision sections, and the project instruction files,
   which also say what you may not read. Pinned dependency sources and `javap` output may be
   read here; running code (probes, tests) and the verifier wait for the deep check.
   _Done when_ every area has an owning source in the grounding list, or a note that none
   exists.

3. **List.** Write the whole list before judging any of it: 8 to 15 ideas across kinds (delete,
   simplify, reshape, fix, add a guard, defer). For each, fill the four fields: the change and
   its benefit in one line, a bucket, a confidence label, and the kill fact. Then sort and
   number them. An idea that matches a rejected record, or whose kill fact you have already
   `read`, is a **cheap kill**: it goes to the rejected list with depth `cheap` and the line
   that decided it. A kill fact that is only `reasoned` or `assumed` keeps the idea on the list
   with that label.
   _Done when_ every idea has all four fields, and every cheap kill has a kill reason cited to
   `path:line`, or to the class and member of `javap` output.

4. **Save and stop.** Write the idea file, updating the existing one in place. Reply with the
   numbered list, the cheap kills with one-line reasons, and the file path, and ask which
   numbers to deep-check.
   _Done when_ the file is saved and the reply names its path and asks for numbers. Wait for
   the user's choice.

## Rules

- Project instruction files outrank this skill on what may be read, run, or written.
- When the user challenges a verdict or a label, reopen its premise with evidence. Change it
  only on new evidence, and name that evidence in the reply.
