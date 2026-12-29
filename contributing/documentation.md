# Documentation Maintenance

## Documentation Audiences

Choose the reader and the question before adding a page. Start in the existing
section for that topic. Split only when readers need different tasks or a guide
would otherwise hide the rule they need.

| Reader's question | Where to write |
|---|---|
| How do I start? | Keep a minimal stable example in the READMEs and the complete quickstart in each user guide. |
| How do I use or diagnose it? | Use the [English](../docs/en/index.md) and [Chinese](../docs/zh/index.md) guides for observable behavior and alternatives. Put runnable examples in the demo or integrations and migration actions in the changelog. |
| How do I contribute? | Start at [CONTRIBUTING.md](../CONTRIBUTING.md). Keep commands, conventions, operations and delivery procedures in their subject guides. |
| What must the implementation guarantee, and why? | Use the [contract by topic](../design/AGENTS.md). Put verification methods and required evidence under `verification/` and directory boundaries in the scoped instructions. |

User documentation must stand alone. Keep the English and Chinese answers aligned
when behavior changes. Each language may use examples suited to its readers.
New agent and maintainer material, including tooling docs and issue and PR
templates, is in English. Preserve proper names, code, quotes and dated records
where translation changes meaning. Existing Chinese material need not be translated.
Chinese user guides, examples and READMEs can be written in Chinese.

## Document maintenance principles

1. **Write the guarantee.** State behavior, constraints and failure modes even
   when tested. Refer to mechanisms or symbols. Leave inventories, signatures
   and volatile versions in source and configuration.
2. **Give each rule one owner.** Put the complete rule, its limits and its
   rationale together. Link from other topics only where readers need a local
   consequence or exception. Avoid chains of one-line pointers.
3. **Keep a short trade-off with the rule.** Name the real alternative, why it
   fails here, the cost accepted and what evidence would change the choice.
   For example, the [queue policy](../design/task-group-api-and-options.md#queue-admission)
   explains why an idle worker cannot guarantee admission. Keep this note in the subject guide.
   Do not start a separate ADR. Chasing successive records makes it too easy to
   apply an old rule.
4. **Replace outdated text in place.** Use Git for old wording and chronology.
   Keep only reasons that still guide a choice. Readers must be able to apply
   the rule without reconstructing its history. Keep closed boundaries and the
   conditions for reopening them with their owners.
5. **Separate evidence from policy.** Put test names and counts, command output,
   reviewers and round outcomes in verification records or delivery notes.
   Preserve required evidence, including [PIT records](../verification/pit.md).
   Leave transcripts and completed work plans out of live guides.
6. **Update all readers together.** Commit each behavior change and its
   contract update in the same commit so a checkout at that point is accurate.
   Check callers, both languages, examples, route tables and inbound links.
   Preserve published URLs or add redirects in [MkDocs](../mkdocs/mkdocs.yml).
   Before changing a heading or table, find the scripts, tests and configuration
   that depend on it. Update those references in the same commit. For example,
   the design checker recognizes `### Invariant owners` at that depth.
7. **Check what deletion would lose.** Locate every surviving requirement,
   exception, trade-off and open question at its destination before removing a
   page. Record the destinations in the change. Keep a rule even when a test
   asserts it. Remove duplicate explanations and obsolete details.

## Design Documents <a id="design-documents"></a>

Start with the [invariant owners](../design/AGENTS.md#invariant-owners) for
shared decisions. Only live contracts bind implementation. Write a single-PR
decision directly in its owner. Use the [proposal lifecycle](../design/proposal-lifecycle.md)
for multi-PR work, retirement and deferred questions. Keep only live contracts
and in-flight proposals in the two route tables. Review the actual meaning of
moved clauses. The [design gates](../design/proposal-lifecycle.md#design-gates)
check structure and identity.

Before editing, check `git status --short design/` for drafts. Commit analysis
only on explicit request under `design/analysis/`. Open with the request,
date, purpose and a statement that it is advisory. Check local links and
preserve each conclusion before removal. Keep uncertain untracked inputs and
report what remains unresolved.

For proposed changes, keep review findings with the proposal during review.
Fold accepted findings and still-relevant objections into the owner at landing.
Use the [review rules](delivery.md#review) and
[commit requirements](delivery.md#commit-and-preflight). Follow
[issue tracking](../AGENTS.md#issue-tracking) for the before and after example,
failure mode and migration requirements.

## Documentation References

- Cite a symbol, stable section, release, date or proposal ID. Never cite
  commit hashes or file line numbers. The delivery retrospective may give an
  optional recovery command for its raw sample.
- Link directly to a section with a Markdown link and an explicit heading
  anchor such as `<a id="queue-admission"></a>`. Keep the ID on rename.
  Use section numbers only within one file.
- Label examples with the release or development line they target. Prefer linking
  to a tested example over maintaining copies. Verify the commands and examples
  against the stated version. Keep breaking changes and migration steps together
  in the changelog.
- Run the [documentation checks](commands.md). For site moves and regrouping,
  compare rendered paths and IDs in both languages. An automatically generated
  heading ID can collide with a preserved bookmark even when the source links pass.
- Historical exemptions in `scripts/check-doc-refs.py` cover older analysis, the changelog and dated records.
  Never add new hash references. The retired root `todo.md` exemption and its
  test must be removed before that path can hold a live document.
- Walk the affected route from the reader's entry point. A link check can
  confirm that the destination exists even if it answers the wrong question.
  After regrouping topics or changing entry points, try the
  [blind navigation check](../verification/doc-navigation/README.md).

## Verify documentation <a id="verify-docs"></a>

From the repository root, preview the [static checks](commands.md) with
`python3 scripts/check-all.py --working-tree`. For site changes, use a virtual
environment and build both languages with the repository's pinned dependencies.

```sh
python3 -m pip install -r mkdocs/requirements.txt
python3 -m mkdocs build --strict --config-file mkdocs/mkdocs.yml
```

For navigation changes, [check rendered IDs and search results](../verification/documentation.md#rendered-site).
For simulator changes, [compare both pages with Java outcomes](../verification/documentation.md#simulators).
After committing, follow the [delivery checks](delivery.md#commit-and-preflight).

## Instruction Layout

The root `AGENTS.md` owns permissions, invariants and routing.
[Delivery rules](delivery.md) own checks, review and delivery. Scoped instructions
own directory-specific guidance. Preserve root entry anchors. Keep tracked
instructions independent of contributor tooling. Contributors supply their own
workflows through local, untracked harness files and must satisfy all tracked gates.
Putting safeguards in optional skills would hide them before tool selection.
Tracking a contributor's workflow would force it on every checkout.

## Documentation follow-ups <a id="documentation-follow-ups"></a>

When updating the corresponding subject, check these outstanding questions from P0022.
Remove a question once the owning document and its examples resolve it.

- Check task-group cancellation and lifecycle docs for retired listeners,
  direct CANCELLED observations and stale resolve signatures. Distinguish exit
  confirmation from observation publication and keep one source for each rule.
- Check whether failure is limited to user and submission failures in `task-group-api-and-options.md`. Show nested
  checked batch and unchecked group exception reads without adding throwing callbacks.
- Share a useful compilable example with the demo or consumer without copying the entire API.
- Check front matter when editing the bilingual design articles.
