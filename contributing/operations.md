# Release And Issue Operations

Read only the section matching the operation. This is not authorization to release or change workflows.

## Current Development Line

- All new work targets `dev/v0.7.0`, including agent pull requests. Do not
  commit to `main` or target it with development pull requests; release
  integration is a separate maintainer action.
- The library, demo, and default verification consumer track `0.7.0-SNAPSHOT`.
  Keep stable installation examples on the latest published release, `0.6.0`.
- Preserve the snapshot publishing policy: pushes to `dev/v0.7.0`, the
  every-three-days scheduled Snapshot run, and manual Snapshot runs consult
  Central metadata and publish only when no snapshot exists or the branch tip's
  UTC date is later than the last publication's UTC date. Only a completed HTTP
  404 establishes absence. A 200 response must identify the requested Maven
  coordinates and supply a single valid UTC `lastUpdated`. Fail the gate without
  authorizing deployment on any other result, including transport errors.
  Verify the library and demo before deploying. The schedule lives in
  `.github/workflows/snapshot.yml`. GitHub fires `schedule` only from the default branch's copy of that file, so opening
  a development line or changing the workflow includes syncing that copy on
  `main` -- a maintainer action outside the development line. A matching
  `v0.7.0-SNAPSHOT` tag remains the manual publication path that bypasses this
  date gate; snapshot tags never create a GitHub Release.
- CI and Release compare the jar loaded by the public consumer with the
  library built from that checkout. A [tag push runs the workflow in the
  tagged commit](https://docs.github.com/en/actions/concepts/workflows-and-actions/workflows#workflow-triggers).
  Push a publication tag only for a commit that includes the loaded-jar check.
  Before using an earlier tag, compare its tree with
  [Release](../.github/workflows/release.yml). The tag must provide the
  documentation checks and MkDocs files, the `core/target` jar layout, the
  demo and the Java 8 verification consumer. For example, `v0.4.0` lacks
  the core module. Stop if any prerequisite is absent.
  For a compatible earlier tag, the maintainer must [run Release manually](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)
  on a trusted branch containing the updated workflow with the existing tag
  as the `tag` input. This is a publication action. Pushing the old tag again
  cannot add the check.
- The consumer POM disables its Central snapshot repository by default.
  Local Maven settings can still supply other repositories. To check an
  already published artifact, `scripts/verify-maven-central.sh` enables the
  public repository with a fresh cache and empty user and global settings.
  Run it where Central is reachable directly. A private mirror or a proxy
  configured only in those settings cannot satisfy the probe.
- The Snapshot run's summary claims publication only from the deploy step's
  successful outcome, never from the gate decision, and distinguishes a failed
  or skipped deploy from a skipped gate. It does not claim that Central already
  serves a byte-identical artifact.
- Dependabot reads `.github/dependabot.yml` from the default branch. Sync that
  file to `main` as a maintainer action; its update entries target `dev/v0.7.0`.
  The scheduled dependency audit also reads its workflow from `main`. Sync
  `.github/workflows/dependency-audit.yml` and check that any `DEV_BRANCH`
  override points to the current development line.
- The Greetings workflow runs on `pull_request_target` and `issues`, which read
  `.github/workflows/greetings.yml` from the default branch, so sync that file to
  `main` as a maintainer action. GitHub blocks `pull_request_target` on public
  repositories unless an Actions event policy allows it; without that policy every
  newly opened pull request shows a Greetings `startup_failure`.

## Development-line rollover <a id="development-line-rollover"></a>

1. Compare the last development tip, published tag, default branch and prior rollover.
   Account for release-only fixes, metadata and tests as well as development-only tooling.
   Check the published tag's ancestry after integration. An ancestry-only merge cannot
   prove that the release contents survived.
2. The optional issue runner defaults to the highest numbered remote development
   branch. Before publishing the new branch, have the maintainer pause any active
   runner or pin `ISSUE_AGENT_BASE_BRANCH` to the previous line until activation.
   For a scheduled runner, set the pin in its active `$ISSUE_AGENT_HOME/config.env`
   (default `~/.issue-agent/config.env`). Check the effective base in the job's
   environment before publishing. An environment variable set only in the
   installer's shell does not persist, and job variables override the file.
   Create the requested branch from the verified development tip. For the rollover PR
   only, use the fetched new branch as the development tip for ownership, rebase,
   verification and review. Keep the normal path protections and maintainer merge
   authority. Ordinary work moves when the baseline change lands. At that point
   restore the runner's default or update its pin.
3. Apply the [ADR stability rule](../adr/AGENTS.md#file-and-status-rules) and route any hidden
   regression reconciliation to a separate maintenance context. Verify that renumbered
   cases still exist and retain their assertions.
4. Update the tracked baseline, gate defaults, development snapshots, stable examples,
   branch targets and contributor workflow copies. Run the baseline check and the
   [refactoring maintenance checks](../refactoring-review/AGENTS.md#maintenance-rules)
   when changing the review configuration. Verify the committed diff under the matching
   delivery routes before requesting a merge.
5. Compare the effective default-branch workflows, Dependabot targets and any
   `DEV_BRANCH` override with [Current Development Line](#current-development-line).
   List outstanding syncs and old-line PRs for the maintainer. A green development
   push alone says nothing about scheduled jobs. Opening the line authorizes no
   release, manual publication or edit to `main`.

## Issue Tracking

- Maintainer work needs no issue. Record decisions in the implementing PR or, for direct
  delivery, the commit body. Use a `design/` document for extended reasoning.
- Every public API or documented-contract proposal and PR must show the best
  user code today, the same code after the change, and the failure mode removed.
  Breaking changes must name the migration path in their changelog entry; PRs
  missing this rationale are not mergeable.
- Open issues for public input, downstream discoverability, or deferred work.
  Use `.github/ISSUE_TEMPLATE/`: `design_proposal.yml` for capabilities/contracts,
  `bug_report.yml` for defects, `documentation.yml` for guides/Javadoc.
- External contributors file an issue first except for the trivial changes
  listed in `CONTRIBUTING.md`.
- PRs implementing issues link them with `Closes #NN` / `Refs #NN`; otherwise
  the PR description must be self-contained. Before opening or updating an
  issue, read `CONTRIBUTING.md` section "Issue maintenance" for ownership,
  direction updates, and milestone rules.
- PR descriptions follow the sections of `.github/pull_request_template.md`.
  Summarize significant decisions, review findings and their disposition. State what each
  verification checked and what it found. Omit round-by-round history and include the
  counts required by the applicable verification rules.
- Issues may opt into the agent runner. Triage suggests `priority/*`, a type,
  and `agent/eligible` or `needs-decision`; a maintainer's `agent/ready`
  authorizes a run and `needs-decision` vetoes one. The runner is optional:
  nothing in the normal flow depends on it. Its trust boundary, labels, and
  gates are in `design/issue-automation.md`.

## Release verification questions <a id="release-verification-questions"></a>

Recheck these points against the release candidate before relying on a prior result.

- Compare jar SHA-256 and cache restore order across JDK 25 install and Java 8
  execution in current CI before attributing differences to cache overwrites.
- Reuse docs, format and Java 8 consumer results for release. Verify isolated
  resolution from Central after publication and record status, version and source revision.
- Match consumer sources to the stable version checked by `scripts/verify-maven-central.sh`.
- Pin Actions revisions and align the POM SCM tag with source. Compare two
  clean builds for reproducibility claims and require a real JPMS consumer before naming a module.

## Site migration <a id="site-migration"></a>

- Plan the docs-site move off Material for MkDocs before its end of life on
  2027-05-05 (https://zensical.org/upcoming-changes/). Its successor, Zensical,
  cannot build this site yet: it does not support `mkdocs-static-i18n`, which
  builds the `en`/`zh` folders, the `zh` navigation, and the language switch
  (https://github.com/zensical/backlog/issues/1, open as of 2026-12-06). Its
  search engine replaces the Lunr-based plugin and takes the search language
  from `theme.language`, so check Chinese search quality. Until then, keep
  taking 9.8.x security patches. When that backlog item lands, run `zensical
  build` on a branch and compare both locales' pages, navigation, search, and
  the `zh-CN` redirects. Re-check by 2027-03 at the latest. If i18n support is
  still missing, choose between pinning the last Material release, splitting the
  build per locale, and another multilingual generator.

## Public entry points <a id="public-entry-points"></a>

Verify published site and demo entry points, repository
description, homepage and topics, private vulnerability reporting, support
and conduct channels. Reconcile guidance with public issues, PRs and history.
