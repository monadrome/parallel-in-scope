# Release tree

The release tree is what users, the build, CI, the release job, and the site need. Everything
else stays on the development line.

## Remove

- `.agents/`, `.claude/`, `.worktreeinclude.yaml`
- every `AGENTS.md` except `design/AGENTS.md` and `adr/AGENTS.md`, which the design-route and
  ADR gates read
- `ledger/`, `tools/`, `refactoring-review/`, `semantic-review/`
- `BACKLOG.md`, `todo.md`
- `verification/delivery-ledger.md`, `verification/pit-audit/`, one-off review and
  burn-down records under `verification/`, and `verification/complexity-metrics.md`
- the issue runner (`scripts/issue_agent/`, `scripts/issue-agent.py`) and the scripts that serve
  only removed tooling: `refactoring-review.py`, `process-metrics.py`, `watch-delivery-ci.py`,
  `check-worktree-skills.py`, `check-project-baseline.py`, `complexity_metrics.py`,
  `extract_figures.py`
- their tests in `scripts/tests/`, including the tests that import skill scripts under
  `.agents/` (`test_verify_run.py` and its `test_c000*` dependants)

## Keep

`pom.xml`, `core/`, `.mvn/`, `LICENSE`, `README*`, `CHANGELOG.md`, `CONTRIBUTING.md`, `docs/`,
`mkdocs/`, `demo/`, `integrations/`, `.github/`, `design/`, `adr/`, the `verification/` test
infrastructure (contract tests, Maven Central consumer, adopt-compile contract, race claims,
SpotBugs exclusions, gate documentation), and the `scripts/` gates. `ci.yml`, `release.yml`,
and the POMs run or read these; before removing any other path, grep the workflows, the POMs,
and `mkdocs/mkdocs.yml` for it.

## Link repair

Rewrite every kept link into a removed path to
`https://github.com/monadrome/parallel-in-scope/blob/dev/vX.Y.Z/<path>`, and say "on the
`dev/vX.Y.Z` branch" in plain-text pointers (`CONTRIBUTING.md`, the PR template, POM and script
comments). The old dev branch therefore stays after the release.

## Expected gate behavior

The tooling removal deletes the issue-runner tests, so `verification-integrity` reports them
as V1 deletions on the release PR. Explain this in the PR. When `main` predates the reactor
layout, that gate and the API-surface step also fail on the old base; the `-s ours` merge in
step 12 prevents this for the next release.
