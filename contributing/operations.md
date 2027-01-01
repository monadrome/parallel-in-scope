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
  UTC date is later than the last publication's UTC date. Check the evaluated
  Maven coordinates against the root POM before skipping a stable version
  or requesting metadata. An empty or mismatched version fails the run.
  Only a completed HTTP 404 at that path establishes absence. A 200 must
  match all three coordinates and supply a single valid UTC
  `versioning/lastUpdated`. Snapshot filenames and build timestamps can
  differ from the publication date. Each extension and classifier pair
  may occur only once. A missing classifier and an empty one identify
  the same artifact. Fail on transport errors, malformed records and
  other status codes.
  Verify the library and demo before deploying. GitHub runs the schedule
  from the default branch's copy of `.github/workflows/snapshot.yml`.
  Maintainers must sync that copy on `main` when opening a development line
  or changing the workflow. A matching `v0.7.0-SNAPSHOT` tag bypasses the
  date check. Snapshot tags never create a GitHub Release.
- CI and Release compare the JAR loaded by the consumer with the JAR
  built from the checkout. The installed copy can match even when Maven
  resolves another file. Each CI runtime job requires a fresh report from
  the consumer test matching the selected Java version. Release runs an
  extra test in a temporary consumer copy to support older tags.
  A tag push uses the workflow in that tag. For an earlier tag without
  the check, maintainers must first confirm it has the required core JAR
  layout, Java 8 consumer, demo and documentation checks. Use manual
  Release from a trusted revision with the updated workflow and the
  existing tag as input. Stop if any prerequisite is missing.
- For published artifacts, `scripts/verify-maven-central.sh` uses an empty
  cache and empty user and global Maven settings so a private mirror
  cannot supply the artifact. Run it where Central is directly reachable.
  Set `JAVA_HOME` to JDK 8 before running the script. It skips Maven
  startup files, including `~/.mavenrc`, to keep local overrides out.
  The successful attempt must report Java 8 from the consumer test itself.
  A successful Maven exit alone can hide skipped tests or a different JVM.
  Only this probe enables the consumer POM’s Central snapshot repository
  by default. Local settings can still supply other repositories.
- The Snapshot run's summary claims publication only from the deploy step's
  successful outcome, never from the gate decision, and distinguishes a failed
  or skipped deploy from a skipped gate. It does not claim that Central already
  serves a byte-identical artifact.
- GitHub reads Dependabot version updates and scheduled workflows from the
  default branch. A green development build alone cannot confirm their targets.
  On pushes to the configured development branch and PRs targeting `dev/*`,
  CI warns about differences in the three files below and a conflicting
  `DEV_BRANCH` override. The default branch can still carry the old baseline
  during the separate sync.
- The Greetings workflow runs on `pull_request_target` and `issues`, which read
  `.github/workflows/greetings.yml` from the default branch, so sync that file to
  `main` as a maintainer action. GitHub blocks `pull_request_target` on public
  repositories unless an Actions event policy allows it; without that policy every
  newly opened pull request shows a Greetings `startup_failure`.

### Verify a development line change

1. Update `.agents/project-baseline.json` and the branch references on the
   development line, including the push filter in `.github/workflows/ci.yml`.
   Run `python3 scripts/check-project-policy.py` there.
2. Check the policy on the latest `main`. If it enforces an older development
   baseline, coordinate the baseline and its dependent references with the
   maintainer before syncing. Keep the checks enabled. When policy allows,
   sync only the three files below from the new development tip in a separate
   maintainer PR based on the latest `main`.
   Check every scheduled workflow on `main` that reads `DEV_BRANCH`, even
   when the Actions variable is unset. Include the audit and, if deployed,
   `.github/workflows/orphan-report.yml`. Point any existing override at the
   new branch. If a fallback still targets an old branch after the sync, set
   the override to the new branch until a separate sync fixes that fallback.
   Verify all fallbacks before removing the override.
3. Compare the two tips before opening a sync PR and again after merge.
   Check out the newly opened `dev/*` branch by name and run this from the
   repository root. A clean sync produces no diff and exits zero. Only an
   actual file diff identifies drift. Investigate other failures before
   deciding whether a sync is needed.

```bash
line="$(git branch --show-current)" && [[ "$line" == dev/* ]] &&
git fetch --atomic --no-tags origin \
  refs/heads/main:refs/remotes/origin/main \
  "refs/heads/$line:refs/remotes/origin/$line" &&
baseline="$(git cat-file blob "refs/remotes/origin/$line:.agents/project-baseline.json")" &&
jq -e --arg line "$line" '.developmentLine == $line' <<< "$baseline" >/dev/null &&
git diff --exit-code refs/remotes/origin/main "refs/remotes/origin/$line" -- \
  .github/dependabot.yml \
  .github/workflows/dependency-audit.yml .github/workflows/snapshot.yml
```

## Issue Tracking <a id="issue-tracking"></a>

- Maintainer work needs no issue. Record decisions in the implementing PR or, for direct
  delivery, the commit body. Use a `design/` document for extended reasoning.
- Every public API or documented-contract proposal and PR must show the best
  user code today, the same code after the change, and the failure mode removed.
  Breaking changes must name the migration path in their changelog entry; PRs
  missing this rationale are not mergeable.
- Open issues for public input, downstream discoverability, or deferred work.
  For [eligible tooling follow-ups](delivery.md#finding-severity), a retained
  delivery report or review ledger satisfies the deferred-work requirement,
  including for direct delivery. Other issue requirements still apply.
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

### Development-line rollover

After a stable release, include bot updates in the work to open the next
development line. Snapshot publications and releases that keep the same line
do not change the targets.

1. Before pushing the new line, update every Dependabot version-update target,
   the audit checkout and report ref, and the snapshot checkout and push
   filter to match the new baseline. Run the development policy check in
   [Verify a development line change](#verify-a-development-line-change).
2. As soon as the new line is pushed, use that section's comparison and
   check the effective `DEV_BRANCH` override. If the files differ, follow
   the sync procedure there. Link an existing matching PR or open one
   against `main` for the maintainer to merge. A variable change alone
   cannot retarget Dependabot. If the files already match, skip the PR.
3. Record the intended branch, sync PR or matching refs, effective targets
   and any old-line Dependabot PRs for triage in the release handover.
   Mark the switch pending if the sync is open, the comparison fails or
   the override is stale or unverified. After merge, repeat the checks.
   Confirm the next Dependabot version PR's base when one appears.
   Publication can succeed while this follow-up is pending.

## Site migration <a id="site-migration"></a>

Keep site edit links on the publishing branch. Changing them for each development
line risks sending readers to that line after a manual release merge. A deploy-time
rewrite would hide the published value from reviewers of the site configuration.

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
