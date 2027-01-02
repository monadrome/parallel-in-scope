# Command Reference

## Commands

Run from the repository root. These are the project's own checks; review tooling and agent
skills are supplied by each contributor's workflow and are not part of this repository.

```bash
mvn test -Dtest='ClassName#methodName' # targeted test; replace class and method
mvn test                              # default reactor tests
mvn spotless:apply                    # format Java sources
mvn spotless:check                    # verify formatting without writing; CI runs this
mvn clean verify                      # tests + package checks; not a release build
mvn -Pspotbugs -Dmaven.test.skip=true verify  # opt-in SpotBugs High gate; not in default CI
python3 scripts/check-doc-refs.py     # documentation must not depend on hashes or line numbers
python3 scripts/check-adr.py          # compatibility check for legacy decision records
python3 scripts/check-design-routes.py  # design route tables, proposal identity, beta markers
python3 scripts/check-proposal.py     # proposal abstracts, id uniqueness across proposal/ and archive/, content bans
python3 scripts/check-design-content.py [--strict]  # dated test/review evidence in live design contracts; warns in CI, --strict fails
python3 scripts/check-local-links.py  # relative Markdown links resolve; no live links into design/archive/
python3 scripts/check-rendered-ids.py # after the strict build, check each HTML page in mkdocs/site
python3 scripts/check-english-docs.py  # English locations contain no Han characters
python3 scripts/check-java-conventions.py  # new library-source convention violations; see verification/java-conventions.md
python3 scripts/check-verification-integrity.py  # test weakening and verification-infrastructure protection; see verification/verification-integrity.md
python3 scripts/process-metrics.py report  # read existing delivery records
python3 scripts/process-metrics.py record --topic <topic> --route <route>  # only for an explicitly requested workflow evaluation
python3 scripts/check-pit-inventory.py  # after mvn -pl core -am clean compile
scripts/run-pit-core.sh --batch <A|B|C|D|E|all> --out <archive-dir>  # broad core PIT audit with archived evidence
gh run list --commit <sha>            # one status check for the pushed commit if still working after about 20 minutes
python3 scripts/watch-delivery-ci.py <sha>  # watch to completion only when requested
python3 scripts/check-all.py --working-tree  # preview file checks while editing
python3 scripts/check-all.py             # static preflight on a clean committed checkout
python3 scripts/check-all.py --direct    # also reject mandatory PR routes
python3 scripts/check-all.py --install-hook  # opt in locally, see static policy first
python3 scripts/check-project-baseline.py  # verify the development-line baseline is consistent
python3 scripts/check-project-policy.py   # POM, workflow, site and verification structure
python3 scripts/check-demo-articles.py    # links to supporting tests and retired claims
BASE=$(git merge-base HEAD origin/dev/v0.7.0)
python3 scripts/check-change-policy.py --base "$BASE"  # add --direct for direct agent delivery
python3 scripts/check-adopt-compile-contract.py --base "$BASE"  # after core compile
python3 -m unittest discover -s scripts -t scripts
```

Use `--working-tree` for a quick check of current files, including unstaged edits.
Each checker applies its usual file selection, so local scratch files can affect the result.
Preview reports the failing check and hides child output because diagnostics can quote
uncommitted content. Inspect the relevant files before running that checker directly.
After committing, run [static preflight](../verification/static-policy.md) without that flag
to check the committed range and run any required script tests in a clean clone.

For a PR, [select the affected methods](../verification/pit.md#pit-scope)
before running PIT. For a broad core audit, use `scripts/run-pit-core.sh`.
The runner archives each batch's `mutations.xml`, `pit.log`, `process-monitor.log`, and
`run-meta.txt` under `<archive-dir>/batch-<name>/`. Use `scripts/run-pit-core.sh --list-batches`
to inspect the selectors. The inventory check verifies the compiled classes
against them. Confirm the actual mutation results in the XML. Procedure, durability, and dispositions:
[PIT verification](../verification/pit.md).

The current development line and its upstream ref are declared once in
`.agents/project-baseline.json`. Review gates and their documentation are
checked with `python3 scripts/check-project-baseline.py`; update that manifest
and all reported consumers together when the development line changes. A
contributor's private workflow that hardcodes the development line keeps its own
copy in sync.

## Runtime metrics <a id="runtime-metrics"></a>

From the repository root with JDK 25, install core and then the standalone Micrometer
adapter. Both `integrations/` and `e2e/` resolve the adapter from the local Maven repository.

```bash
mvn -B -ntp -Dmaven.test.skip=true -Dmaven.javadoc.skip=true clean install
mvn -B -ntp -f micrometer/pom.xml spotless:check clean install
```

To reproduce the [`metrics-e2e` CI job](../.github/workflows/ci.yml), continue with
the selected Spring and cancellation tests and the HTTP and Prometheus checks.

```bash
mvn -B -ntp -f integrations/pom.xml -Dtest=ParRuntimeMetricsTest,QuoteServiceTest,HttpCancellationTest clean test
mvn -B -ntp -f e2e/pom.xml spotless:check clean test
```

## Java orphan report <a id="java-orphan-report"></a>

The default report resolves the integration classpath. With JDK 25, install core
and the adapter as the [orphan workflow](../.github/workflows/orphan-report.yml) does.
For core alone, use `--module core` and skip both installs.

```bash
mvn -B -ntp -pl core -am -Dmaven.test.skip=true -Dmaven.javadoc.skip=true install
mvn -B -ntp -f micrometer/pom.xml -Dmaven.test.skip=true install
python3 scripts/report-orphans.py     # advisory inventory across Java modules
BASE=$(git merge-base HEAD origin/dev/v0.7.0)
python3 scripts/report-orphans.py --base "$BASE"  # new candidates only
```

## Specialized routes <a id="specialized-routes"></a>

| Subject | Read when relevant |
|---|---|
| Demo and integrations | Follow `demo/AGENTS.md` or `integrations/AGENTS.md`. The `integrations/` module sits outside the default Maven reactor. CI runs selected integration tests in `metrics-e2e`. |
| Runtime metrics, `micrometer/` and `e2e/` | Use [observability and timing contracts](../design/AGENTS.md#executors-and-diagnostics) and follow [standalone setup and checks](commands.md#runtime-metrics). |
| Site pages | `mkdocs/mkdocs.yml` navigation, locales, redirects when adding/renaming/moving docs pages |
| Planned release | [Release checks](operations.md#release-verification-questions) |
| Site migration | [Migration deadline and comparison criteria](operations.md#site-migration) |
| Performance or executor identity probes | [Measurement questions](../verification/benchmarks/README.md#measurement-questions) |
| Reopening a deferred design or historical probe | [Deferred questions](../design/decision-log.md#deferred-questions) for design decisions and [historical probes](../design/decision-log.md#historical-probes) for experiment limitations |
| Issue automation | `design/issue-automation.md` before changing the runner, labels, or issue workflows |

## Verification routes <a id="verification-routes"></a>

| Subject | Read when relevant |
|---|---|
| Workflow metrics | `verification/delivery-ledger.md` for requested evaluations, historical reports or changes to the metrics tooling |
| Static gates | For changes or findings read [static policy](../verification/static-policy.md), including delivery classification |
| Java convention gate | `verification/java-conventions.md` for changes or findings |
| Verification integrity | `verification/verification-integrity.md` for test/infrastructure changes or findings |
