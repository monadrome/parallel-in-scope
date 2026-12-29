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
| Java declarations | `CheckJavaPolicy.java` inspects compiler trees. Core production and test sources resolve separately with annotation processing disabled. Tests use the compiled library and Maven test classpath. Other modules are parsed separately without resolution. | Behavioral effects, reflection and obligations behind aliases or delegated calls |
| Java callers | The compile-contract step builds positive and deliberately invalid Java 8 batch, group, option and key uses, both quickstarts and both complete MDC bridge examples. | Incomplete fragments, runtime effects and user-supplied clients |
| Consumer migration | `check-consumer-migration.py` runs the 0.6.0 and development examples against their matching artifacts. The old example must fail against the development build on the removed report, failure, queue and batch APIs. | Other call shapes and application-specific admission policies |
| Public removals | The API gate requires new visible text in the Unreleased section. Deleted words, reflow, comments, headings, repeated paragraphs and fenced examples alone do not qualify. | Whether the entry actually explains each break, its replacement and migration |

The project policy compares the supported declarations in this checkout. It uses
the current Maven coordinates and workflow steps rather than trying to implement Maven
or execute workflow expressions. Change the corresponding fixture and check together
when a deliberate change replaces a protected boundary.

## Future reads after join <a id="future-reads-after-join"></a>

A worker can exit without completing its future. The [test rule](testing.md#concurrency-cases)
makes a missing result fail at the read instead of consuming the mutation timeout.

In core tests the compiler check MUST reject a zero-argument `future.get()` after
a direct `worker.join(...)` statement unless the immediately preceding statement
in the read's block asserts completion of the same local variable or parameter.
The recognized forms are AssertJ `assertThat(future.isDone()).isTrue()` from
`Assertions` or `AssertionsForClassTypes`, and JUnit Jupiter
`Assertions.assertTrue(future.isDone())`. For other expressions use `Futures.getDone` to
require completion, or a timed `get` when waiting is part of the test.

A direct join occupies its own statement in a block or switch group. The check
covers later statements there and in their nested blocks. For a direct join
in `finally` the rule also applies after the enclosing `try`. This repeats
through consecutive enclosing `finally` blocks. The receiver and arguments of
the join are evaluated first. The check resolves `Thread` and `Future` so it
MUST NOT flag an atomic reference read or treat `CompletableFuture.join()` as a
thread join. Text matching would confuse these calls.

The check stops at lambda, method and class boundaries. It tracks neither
worker ownership nor data flow. Review callbacks, aliases, reassignment within
expressions and control flow between switch groups separately.

## Internal execution dependencies

The compiler pass checks [lifecycle ownership](../design/task-group-submission.md#lifecycle-ownership)
in core production sources. The preparation classes cannot reference either scope's
orchestration. They may reference result types for shared helpers. Review those calls
for purity separately. Batch and group coordinators cannot reference each other or the other
scope's result container. Group orchestration includes connecting an `AdoptedSource`.
Group results include the internal `TaskGroupReport` and the public `TaskGroupResult`.
The checker resolves type, field and method uses, including
method references and calls through static imports. Nested classes count toward their
outer type. An unused import has no reference inside a coordinator and falls outside the check.
The checker covers both scopes' declaration stages and drafts. On `Par` and `ParRuntime`
it checks the scope factories and execution methods so both paths can still use
executor bindings and runtime services.

The sets in `CheckJavaPolicy` name the covered coordinators and entry points. Update
them and the positive and negative fixtures when moving a responsibility. Review
indirect calls and new helpers separately. A package-wide ban would also prohibit
sharing pure result helpers and the token's explicit race binding.

## Java orphan report

The default inventory covers core, demo, integrations and benchmarks, each with
its own Maven classpath. Follow the [report commands](../contributing/commands.md#java-orphan-report)
with JDK 25 to install core and the Micrometer adapter for integrations.
Use `--module core` to scan just the library without either install.

The Java orphan report workflow compares the PR merge tree with its base or a
development push with its previous tip. A manual run scans the selected revision.
The Monday 03:17 UTC schedule scans the development line once a maintainer
syncs the workflow to the default branch. Review the job summary for file,
line, declared access, qualified type and erased method signatures.

Read access and reachability separately. For example, a package-private method
marked `unreferenced` can still have a caller in the same package in another
artifact. A `public` method can appear when its declaring type has no production
path. The access label describes the declaration alone. External usage is unknown.

- **lost production path** means a declaration reachable from a production
  entry point in the base still exists but no longer has such a path.
- **new declaration** means an unreachable signature first appears in the
  compared tree. A rename can produce this result.
- **inventory** includes older candidates. New modules and pushes with an unavailable previous tip get a full scan.
- **test-only** means a reference from module test sources reaches the
  declaration, possibly through other helpers. **unreferenced** means neither
  root set reaches it. Neither classification proves that a test ran.

The report uses javac symbols because name searches confuse overloads, imports
and comments. Public top-level types, package annotations and Java main methods seed production reachability. Reachable
owners retain public and protected members and compiler-resolved overrides. Each method
retains its declaring type. Constructors, field initializers and local classes
share the enclosing node. Test references seed a separate traversal, so even
a cycle of helpers can lose its last production path. A declaration's use
inside its own test cannot conceal that loss.

Findings are advisory. Check reflection, framework callbacks, services, generated
code, intentional test seams and consumers outside the module before removal.
The graph approximates dispatch and can retain unused members. It compiles production at release 8, then resolves tests
at release 11 against those classes with annotation processing disabled.
Comparisons compile the old core sources for standalone consumers. Both trees use
current third-party dependencies. An incompatible baseline or unresolved
symbol fails analysis and needs investigation. This report does not replace the
Java 8 compilation or authorize deleting a test.

## How the checks are tested

The project policy compares mandatory command blocks in the docs, build,
verification integrity, hidden regression and dependency audit jobs. The supported
forms include the PR merge base, the compiler's previous tip and the audit's
saved exit status. Start each of these jobs with one checkout in the workspace.
Use the event revision for CI, full history for docs, build and integrity, and
the configured development ref for the audit. Keep the expected commands
in order, with the default shell
and working directory. When changing a block, review its matching expectation
in `scripts/check-project-policy.py`. Blank lines and ordinary comments are ignored.

Run the focused tests from the repository root with
`python3 -m unittest discover -s scripts/tests -p 'test_check_*policy.py'`
and `python3 -m unittest discover -s scripts/tests -p test_check_all.py`.
The regular script suite runs both. The tests exercise three distinct boundaries.

| Boundary | Evidence |
|---|---|
| Local preflight | Disposable Git repositories use recording scripts. The tests compare calls and arguments to the registered modes and inject failures to check that the next command never runs. |
| Workflow wiring | Tests remove or echo each checker invocation in memory, disable its step and allow failure. Every case must produce a policy finding. |
| Checker implementation | Tests alter temporary launchers to skip a tree or range check, combine two arguments or ignore a failed child. A separate in-memory change forces a successful policy exit on invalid input. The expected assertion must detect each fault. |

These checks cover the supported workflow forms. They do not execute arbitrary
shell or prove that GitHub started a job. Inspect the actual run for that evidence.
A workflow cannot report its own absence. Run `python3 scripts/check-project-policy.py`
locally when editing CI.

## API and Java checks

When a removed signature has a replacement that differs only by the
project's doubled-l spelling, name both identifiers in the same new entry.
Moving whole entries or deleting words does not count. Other matches are
ambiguous. The API report points out missing implementation, test and user
documentation changes for review.

The core checker also compares declared snapshot fields against known executable
and run-state types. It rejects direct shutdown on the executor bindings the
runtime borrows. It cannot follow references stored in opaque values or prove
the lifetime of aliases.

## Running the static preflight

From a clean checkout, fetch the development branch and run `python3 scripts/check-all.py`.
Use `--base <ancestor>` to override the development merge base. The command checks the
committed range, then the tree in a temporary local clone. Ignored scratch files stay out. Changes under scripts or workflows and changes to the
site requirements also run the script tests. The first failing check stops the run.
The registry test accounts for each `check-*.py` entry point. Build outputs, the hidden
suite, compiler probes, the dependency audit and race tests keep their separate jobs.
The preflight cannot replace those jobs or independent review.

To opt in on a trusted clone, run `python3 scripts/check-all.py --install-hook`.
This installs a local Git pre-push hook shared by the clone's worktrees. It runs
the checked-out code with `python3` on PATH. Do not enable it in a clone used for
untrusted branches. An existing hook or custom hooks path is left alone. In that
case arrange for the existing hook to pass Git's original stdin to
`python3 scripts/check-all.py --pre-push`. To uninstall, remove only the hook
printed by the installer, after checking it still belongs to this tool.

The hook skips tags and deletions. Push one checked-out branch tip at a time.
A development branch update uses the remote's actual prior tip and direct policy.
Other branches use the development merge base. Mixed pushes check both ranges. A missing prior tip, a different
local commit or a dirty checkout blocks the branch push. Older branches without
the script cannot use this hook. Only after the user grants an explicit core
waiver, prefix that one Git push with `PIS_FF_FOR="$(git rev-parse HEAD)"`.
The installed hook only applies it when the development update consists of
one non-merge commit whose sole parent is the remote tip. Never
persist the variable. Local hooks cannot enforce server permissions.

The CI docs job runs the range checks on development pushes against the previous
tip and on manual runs against the development merge base. On a branch creation
event CI accepts a root commit as its own base. If the new branch already has
history, CI reports the missing range. Check it locally with an explicit ancestor. If the selected manual
revision is already on that line, compare with its first parent. Use the Actions
**Run workflow** control once the default branch carries the manual trigger.
Manual runs do not replace PR-only checks such as the compiled API comparison.
PR and manual runs use separate concurrency groups. Each push has its own
group so that a later push cannot cancel an earlier range. A maintainer must configure
required checks on GitHub to enforce merging restrictions.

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
retirement. The legacy ADR check requires prior supersession and a destination with the record’s
title and date. The checker can require a route edit but a reviewer must
confirm ownership. Links to legacy ADR paths in site navigation and doubled-l spelling outside core
produce review notices so explicit requests and external names remain possible.

The compiler checks structure, while cancellation timing, interrupt restoration and
resource lifetime remain obligations of the owning contracts and tests. Review
diagnostics and complexity measurements remain advisory. Existing comment length and
density exclusions still apply. A generic score would conflate these questions and
let unrelated improvements mask a broken invariant.
