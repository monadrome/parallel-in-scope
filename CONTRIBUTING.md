# Contributing to parallel-in-scope

We welcome bug reports, documentation fixes, tests, small bug fixes and design proposals.

| What are you working on? | Where to start |
|---|---|
| Library behavior | [Contracts by topic](design/AGENTS.md#invariant-owners) · [Core source](core/src/main/java/io/github/monadrome/parallelinscope/) · [Tests](core/src/test/java/io/github/monadrome/parallelinscope/) |
| User documentation | [English guide](docs/en/user-guide.md) · [Chinese guide](docs/zh/user-guide.md) · [Documentation conventions](contributing/documentation.md) |
| Runnable examples | [Demos](demo/README.en.md) · [Framework integrations](integrations/README.en.md) |
| Runtime metrics | [Micrometer adapter](micrometer/README.md) · [End-to-end example](e2e/README.en.md) · [Setup and checks](contributing/commands.md#runtime-metrics) |
| Verification | [Test design](verification/testing.md) · [Local checks](contributing/delivery.md#local-verification) · [Commands](contributing/commands.md) |

## Before you write code: file an issue first

For external contributors, most changes start with an issue — not as ceremony,
but because the issue is where the direction is agreed before anyone invests in
a pull request. (Maintainer-driven work may skip this step; see
[AGENTS.md — Issue Tracking](AGENTS.md#issue-tracking). Contributions arriving
as pull requests still follow the rules below.)

**An issue is required first for:**

- a new capability; a new public type, method, or option
- a change to existing behavior or to a documented contract
- a signature change; anything that needs a `design/` proposal

**No issue needed for:**

- renames, wording and typo fixes
- small bug fixes whose root cause is obvious
- test-only repairs
- internal refactors that leave public signatures and contracts untouched
- dependency or version bumps, and routine maintenance

When in doubt, file the issue — even for a change you think is small, letting
others know what you are doing helps.

Don't surprise the maintainers with a large pull request for something that
required an issue: open the issue, agree on the direction there, then code. If
you plan to work on an existing issue, leave a comment so effort is not
duplicated.

### Which form to use

The issue forms live in [.github/ISSUE_TEMPLATE/](.github/ISSUE_TEMPLATE/):

| Form | Use it for |
|---|---|
| **Bug report** | Something behaves differently from what the documentation promises |
| **Design proposal** | A new capability, or a change to existing behavior or API |
| **Documentation issue** | A page, Javadoc, or example that is wrong, missing, or misleading |

Blank issues are also enabled for anything that does not fit a form. The
new-issue page links the [user guide](docs/en/user-guide.md), the
[changelog](CHANGELOG.md), and
[design/first-principles.md](design/first-principles.md) — the criteria a
proposal is judged against. Before proposing a feature, check the
[API trade-offs](docs/en/design/idea-graveyard.md)
([Chinese](docs/zh/design/idea-graveyard.md)) and the relevant
[contract](design/AGENTS.md).

### Issue maintenance

Issues are an opt-in public surface for maintainer-driven work; whoever opens
one maintains it. The authoritative decision record is the implementing pull
request and any accompanying `design/` document.

- Keep an issue updated when the direction changes, and link the implementing
  PR with `Closes #NN` or `Refs #NN`.
- Use the current release milestone for findings that must land before that
  release; leave other backlog items un-milestoned.

### Labels and the optional agent runner

Maintainers may run an automated triage and agent pass over open issues
([design/issue-automation.md](design/issue-automation.md)). You do not need to
manage its labels; they are listed here so they are not a surprise:

| Label | Meaning |
|---|---|
| `priority/p0`, `priority/p1`, `priority/p2` | How soon it should land on the dev line |
| `needs-decision` | Waits for a maintainer decision; the runner leaves it alone |
| `agent/eligible` | Triage judged it fit for unattended agent work |
| `agent/ready` | A maintainer authorized the runner to work on it |
| `agent/working`, `agent/review`, `agent/blocked` | An agent run claimed it, waits for a maintainer merge, or stopped |

The runner acts only on text written by maintainers. An issue from outside the
maintainer team is triaged for a maintainer, never handed to an agent as is.

## Set up and verify locally

The library targets Java 8 (`core/src/main/java` must stay on Java 8 APIs); tests
compile at release 11. Build with JDK 25 (LTS) and Maven 3.9.x. Error Prone and
NullAway run at compile time, and the enforcer rejects older build JDKs such as
JDK 21; the published artifact is still Java 8 bytecode.

The [root POM](pom.xml) builds one module by default. The `core/` module produces
the published `io.github.monadrome:parallel-in-scope` library. Install it locally
to run the standalone, unpublished `demo/` project. For `integrations/` and `e2e/`,
[install the Micrometer adapter too](contributing/commands.md#runtime-metrics).

```bash
mvn test                               # default reactor tests
mvn test -Dtest='ClassName#methodName' # targeted test while iterating
mvn spotless:apply                     # format Java sources before committing
mvn clean verify                       # default reactor tests and package checks
mvn install -DskipTests -Dmaven.javadoc.skip=true  # install the library locally
mvn -f demo/pom.xml test               # build and test the demo against it
```

To measure a core optimization, run the [JMH benchmarks](verification/benchmarks/README.md).
The optional Maven profile builds them against the current checkout.

## Verification and review expectations

The gates are the same for every contributor, human or agent, whatever tools
you use:

- Use [AGENTS.md](AGENTS.md) for authorization and routing. Select checks from the
  [local verification matrix](contributing/delivery.md#local-verification) for the whole
  change, including applicable [mutation testing](verification/pit.md).
- Project conventions, commands, operations, documentation rules, and delivery
  rules live in [contributing/](contributing/):
  [conventions](contributing/conventions.md),
  [commands](contributing/commands.md),
  [operations](contributing/operations.md),
  [documentation](contributing/documentation.md), and
  [delivery](contributing/delivery.md).
- Follow the [review rules](contributing/delivery.md#review). Full CI and the
  [integrity gate](verification/verification-integrity.md) must pass before merge.
  See [Delivery And CI](contributing/delivery.md#delivery-and-ci) for remote checks.

The [consumer skill](skills/use-parallel-in-scope/SKILL.md) helps coding agents
use the library in applications. For contributions here, supply your own review
workflow through untracked local instructions such as `CLAUDE.local.md` or
`.kiro/steering/`. The same gates apply.

## Commits and pull requests

- Work on a branch; do not push to `main` directly. Open a pull request
  against the current development line (`dev/vX.Y.Z`, the newest such
  branch); maintainers decide when a development line merges into `main` for a
  release.
- For changes confined to agent instructions or delivery rules, contributors with write
  access follow the [direct delivery rule](AGENTS.md#current-development-line).
- Commit messages follow Conventional Commits with a lowercase summary, e.g.
  `feat: add batch deadline option`, `fix: drain queue before close`,
  `docs: clarify cancellation contract` (see
  [Commit And Preflight](contributing/delivery.md#commit-and-preflight)).
- Link the pull request to its issue: `Closes #NN` when the PR completes the
  issue, `Refs #NN` when it is one step of it. Changes that don't require an
  issue (list above) may omit the link.
- The pull request template asks for what changed and why, what is new (a
  feature, concept, convention, or workflow the base lacks, or `None`), the
  verification you ran, and any breaking changes — keep it short, but fill it in.
- A PR may be opened early to discuss direction, but it is merged only when
  the applicable verification above is green.

### Breaking changes

The library is in `0.x`: breaking changes are acceptable when they carry a
documented rationale. If your change renames or alters a public API or a
documented contract, add a self-contained entry to the `Unreleased` section of
[CHANGELOG.md](CHANGELOG.md) in the same pull request: what breaks and what to
do instead. The project maintains no separate migration guides; guides
published for released versions are frozen records. State the rationale in the
PR description.

CI enforces the signature half of this rule. On every pull request the `build`
job compiles the merge base and runs `scripts/check-api-surface.py`, which
compares the public and protected members of public types, nested types
included, between the merge base and the head. A removed member or a changed
signature fails the job unless the pull request updates `CHANGELOG.md`;
additions never fail. The job summary lists every addition, removal, and
changed signature. Behavior and contract changes leave no trace in the
signatures, so they still need a changelog entry without a reminder from CI.
`PublicApiSurfaceTest` still pins the set of public types at test time; the CI
check covers their members.

## Where to document a change

Start with the [reader's question](contributing/documentation.md) and the
[contract by topic](design/AGENTS.md). Keep the decision and the cost of its
alternative beside the rule. Update examples and translations where the change
affects users. For test cases and supported runtimes see [test design](verification/testing.md).

## Design proposals

Direction discussions happen either in a design proposal issue (form above) or
in a tracked proposal under `design/proposal/` — the maintainer chooses the
venue. Drafts enter the repository and the proposal route table immediately;
the [proposal lifecycle](design/proposal-lifecycle.md) defines the abstract and
removal when the implementation lands. Whether in an issue or a PR, a proposal
that touches public API or a documented contract must state specifically: the best code a user can write
today, the same code with the change applied, and the failure mode the change
removes; breaking changes additionally name the migration path. Before changing
execution-engine, cancellation, task-group, or queue behavior, read
[design/AGENTS.md](design/AGENTS.md) — it routes you to the current design
contracts, which are the authority for how the library behaves.

## License

parallel-in-scope is licensed under the [Apache License 2.0](LICENSE). By
submitting a contribution, you agree that it is licensed under the same terms.
