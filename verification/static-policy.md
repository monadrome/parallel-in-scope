# Static policy checks

Run the [repository checks](../contributing/commands.md) from the root. Use JDK 25 on
PATH, Python 3.12 with the site requirements installed, and a full Git checkout.
The Java checker runs on the build JDK. It does not ship in the library.

## Which rules block a change?

Policy checks MUST distinguish a failed structural check from a route that needs review.
They MUST NOT accept a route classification as proof of authorization, behavior or
independent review. Missing inputs and parse failures need investigation.

| Input | Check | What still needs review |
|---|---|---|
| Current files | `check-project-policy.py` reads the branch manifest, POM declarations, workflow structure, release examples, navigation, race registry, review configuration and verification safeguards. | Effective Maven profiles, indirect dependencies, remote settings and actual execution |
| Committed range | `check-change-policy.py --base <merge-base>` checks ordinary commit headers, selected governance body lines, visible proposal and ADR numbering, retirement records, refactoring rule IDs, public documentation anchors and frozen records. | Meaning of a contract, historical evidence outside the current tree and the completeness of a migration |
| Java declarations | `CheckJavaPolicy.java` inspects compiler trees. Core production symbols resolve against the Maven classpath with annotation processing disabled. Other modules are parsed separately without resolution. | Behavioral effects, reflection and obligations behind aliases or delegated calls |
| Java callers | The compile-contract step builds positive and deliberately invalid Java 8 group, option and key uses, both quickstarts and both complete MDC bridge examples. | Incomplete fragments, runtime effects and user-supplied clients |
| Public removals | The API gate requires new visible text in the Unreleased section. Deleted words, reflow, comments, headings, repeated paragraphs and fenced examples alone do not qualify. | Whether the entry actually explains each break, its replacement and migration |

The project policy compares the supported declarations in this checkout. It uses
the current Maven coordinates and workflow steps rather than trying to implement Maven
or execute workflow expressions. Change the corresponding fixture and check together
when a deliberate change replaces a protected boundary.

The CI check expects unfiltered pull requests and development pushes. It compares
three complete shell blocks in the docs job, including the merge base and script
test discovery. Keep those commands in order, with the default shell and working
directory. Review changes to the blocks alongside `DOCS_CHECKS`. The comparison
ignores blank lines and comments. It cannot detect a skipped workflow from
inside that workflow. Run `python3 scripts/check-project-policy.py` locally
when editing CI.

When a removed signature has a replacement that differs only by the
project's doubled-l spelling, name both identifiers in the same new entry.
Moving whole entries or deleting words does not count. Other matches are
ambiguous. The API report points out missing implementation, test and user
documentation changes for review.

The core checker also compares declared snapshot fields against known executable
and run-state types. It rejects direct shutdown on the executor bindings the
runtime borrows. It cannot follow references stored in opaque values or prove
the lifetime of aliases.

## Delivery preflight

Use `--direct` on the committed range before direct agent delivery. The checker reports
protected paths, workflow edits, dependency changes and Java syntax that require review.
It compares normalized Java trees, including synchronized bodies, before and after the
change. A call named `interrupt` can belong to a different class. Take a PR for an
ambiguous match or resolve it by reviewing the declaration. Supplying `--ff` applies
only the user's existing waiver for ordinary core code. No option authorizes a push.

The supplied base must be an ancestor. Cross-document anchors are read from
the committed tree. The range scan checks intermediate ordinary commits for
sensitive paths and new secret patterns. Public core declaration edits require
a PR even with a waiver. Source comparison sees declared types and modifiers.
Confirm the resolved public surface on compiled classes, especially when
imports, inherited members or implicit declarations change.

A PR prints route findings. The agent records maintainer decisions under
`Needs maintainer` and follows [delivery rules](../contributing/delivery.md).
Ordinary commits touching the selected governance contracts need both normative body
lines. Merge commits are excluded from the per-commit message check. The range scan
uses both paths of a rename, ignores hidden contents and does not print matched secrets.
Use `--maintenance` only for the path and ancestry part of a hidden recovery handoff.
That mode does not read the files, establish review status or replace the recovery job.

## Where judgment remains

The CI compiler pass uses the merge base for a PR and the previous tip for a
push. With no reachable previous tip it uses the first parent, or the current
revision on a root commit. An invisible proposal marker cannot record a
retirement. A retired ADR needs prior supersession and a destination with its
title and date. The checker can require a route edit but a reviewer must
confirm ownership. New ADR navigation and doubled-l spelling outside core
produce review notices so explicit requests and external names remain possible.

The compiler checks structure, while cancellation timing, interrupt restoration and
resource lifetime remain obligations of the owning contracts and tests. Review
diagnostics and complexity measurements remain advisory. Existing comment length and
density exclusions still apply. A generic score would conflate these questions and
let unrelated improvements mask a broken invariant.
