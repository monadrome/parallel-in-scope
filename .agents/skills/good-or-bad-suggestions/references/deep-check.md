# Deep check

The second mode of `good-or-bad-suggestions`, run only on the idea numbers the user picks.
Confidence labels, ROI buckets, the idea file, and rejected records are defined in
[../SKILL.md](../SKILL.md); this file uses them as defined there.

A checked idea is finished when its verdict would survive the user's next "are you sure?".

## Verdicts

- **GOOD**: every load-bearing premise is `probed` or `read`, and the fence's reason no longer
  holds or is covered elsewhere, shown with evidence.
- **CONDITIONAL**: good only if a named condition holds.
- **UNVERIFIED**: a load-bearing premise is still `reasoned` or `assumed`, or the fence's reason
  was not found. Name the cheapest probe that would settle it.
- **BAD**: a fact decided against it. Uncertainty alone gives UNVERIFIED, not BAD.

## Steps

1. **Open.** Find the idea file (the path given, else the newest file starting `# Ideas:` on
   the subject) and map each picked number to its row. A picked `R` number reopens a cheap kill
   for a full check. Stale-check any rejected row the picked ideas touch.
   _Done when_ every picked number maps to one idea, or the reply says which numbers do not
   exist.

2. **Premises and paths.** For each idea write its load-bearing premises, "the kill fact is
   false" first, and one question per premise whose answer differs depending on whether it is
   true. For each premise of a shape below, write the full **path list** before answering
   anything:
   - **Coverage** ("X already handles Y"): every path that reaches Y, meaning each caller, each
     producer of the input type, and each factory or adapter in the pinned dependency version.
   - **Type or class** of a dependency ("everything returning T is a U"): every object the
     project's users would build.
   - **Usage** ("unused"): main and test sources, documentation, examples, configuration,
     reflection and service-loader registration. Public API of a published library also has
     unknown external callers.
   - **Cost** ("unreleased, so free"): release tags, published artifacts, documents and
     examples that mention it, and every file the change touches.
   - **Behavior** ("this throws", "never null"): the existing test that covers it, or a probe.
   _Done when_ every premise has a question and every premise of those shapes has a path list.

3. **Fence.** For an idea that removes, narrows, loosens, or replaces something, find why it was
   put up, in this order: the owning contract or design document and its rejected alternatives;
   the introducing commit (`git log -S '<symbol>' -- <path>`, `git blame -L`); tests pinning the
   behavior or its error message; the issue tracker and changelog. Say whether the reason still
   holds and, if it does, what else covers it; that is a coverage premise for step 2. When the
   reason still holds, write a same-intent variant that keeps what the fence protects at lower
   cost, and add it to the idea file under the next free number.
   _Done when_ each fence has a reason with its source, or the four sources searched are listed
   and the verdict is capped at UNVERIFIED.

4. **Answer.** Answer each question from primary evidence, as if the listing did not exist:
   read the source, run the existing test, or probe. Answer for **every path on the list**, even
   after one path settles the verdict, because the follow-on fix and the revival condition
   depend on the rest. Reading a code path is `read`; running it is `probed`.
   _Done when_ every path on every list has an answer with evidence.

5. **Steelman.** Write the strongest case for today's design as its builder would make it, and
   what today's design costs its users. Reversal test: if your idea were the current design,
   would you propose changing it to today's? If yes, answer today's reasons or downgrade.
   _Done when_ both the steelman and today's cost are written and the reversal test is answered.

6. **Pre-mortem.** Assume the idea was adopted and reverted three months later; write the
   likeliest reason, and check it now if that is cheap. For a BAD idea, assume it was kept out
   and later adopted anyway; write why.
   _Done when_ each idea has a revert reason and a check result or the reason it is not cheap.

7. **Follow-up.** Write the sharpest question the user is likely to ask next ("what does it
   protect against?", "is there a better way with the same intent?", "did you check that?")
   and answer it with evidence. If the honest answer changes the verdict, return to the step
   it came from.
   _Done when_ each idea's follow-up is answered without changing its verdict.

8. **Verifier.** Start a verifier with fresh context on a different model family from yours.
   The user's choice of ideas asks for it. Send the subject, the grounding list, and for each
   idea its change, premises, questions, and path lists. Leave out your answers, labels, and
   verdicts. Ask it to answer each question with a command and output or `path:line`, and to
   refute each idea. If a run aborts, re-run once with the access it lacked; if that fails,
   mark the idea `self-verified only`. A factual disagreement is settled by a new probe, and the
   verdict cites it. An objection on wording or scope may be folded into the change when no
   fact is in dispute; record it in the appendix.
   _Done when_ every disagreement is settled by cited evidence, folded and recorded, or the idea
   is downgraded to UNVERIFIED.

9. **Verdict and calibration.** Give each idea a verdict and score its value, cost, window, and
   bucket. Compare with the listing on two counts:
   - Bucket: `held`, or `<old> → <new>` with the component that moved.
   - Confidence: `held` when every premise came out as listed; `fell as flagged` when a premise
     under a `reasoned` or `assumed` label came out false (the label was honest, the idea was
     not); `wrong` when a premise the listing called `read` came out false or its cited line did
     not settle it.
   A variant from step 3 has no listing to compare; its line says `not listed`.
   _Done when_ every idea has a verdict, a bucket, and a calibration line with both counts.

10. **Write.** Write the report below to `<idea file stem>-check-<date>.md` beside the idea
    file, or the caller's path. Then update the idea file itself: each picked idea's Status,
    every BAD idea moved to the idea file's rejected list with depth `deep` and "Checked at" set to the
    current commit and the dependency versions the evidence used, and every variant from step 3.
    The idea file is the record a new session reads; a side copy does not replace it. If the
    caller forbids editing it, report the deep check as incomplete and list the pending updates.
    Reply with the report section, not the appendix.
    _Done when_ every picked idea has one report block and one appendix entry; the idea file
    shows every new Status, BAD row, and variant; and every evidence item is a command with its
    output lines or a `path:line`.

## Report

The report is for a reader who has a minute. One block per idea, sorted GOOD, CONDITIONAL,
UNVERIFIED, BAD, then by bucket. Each line states a fact; the reasoning goes in the appendix.

```markdown
# Deep check: <subject> (<date>, <commit>)

Ideas <numbers> from <idea file>. Verifier: <cli and model> | self-verified only.

## <n>. <title>: <VERDICT> · bucket <A/B/C> · <probed/read>

- Deciding fact: <one sentence>. Evidence: `<command>` → `<output line>`, or `path:line`.
- Would change if: <the named fact or condition>.
- Listing said: bucket <X>, `<label>`. Bucket <held | X → Y: component>. Confidence <held | fell as flagged | wrong>: <the premise, one clause>.
- <CONDITIONAL: Condition: ... | UNVERIFIED: Cheapest probe: ... | GOOD/BAD: omit>

## Appendix

### <n>. <title>

- Change and benefit:
- Fence: <reason and source> / <why it no longer holds or what covers it>
- Premises:
  | Premise | Question | Path | Answer | Evidence |
  |---|---|---|---|---|
- Steelman and today's cost:
- Pre-mortem:
- Follow-up:
- Verifier: <agreed | disagreed on X, settled by Y | folded: Z>
- ROI: value <H/M/L>, cost <S/M/L>, window <open/closing>
- Variants added: <numbers, or none>
```

## Probe hygiene

- Probe in the scratch directory the caller names, else a new directory under the system temp
  directory.
- Build against the dependency versions the project pins, read from the build file or lockfile.
- Record the command, the versions, and the output lines that decided each answer.
