---
name: dependency-audit
description: Triage the monthly dependency audit. Use when the user asks about outdated dependencies, wants to review the dependency-audit issue, or plans a Maven, GitHub Actions, or docs dependency upgrade.
---

# Dependency audit triage

## Context

- `.github/workflows/dependency-audit.yml` runs
  `scripts/check-dependency-updates.py` on the first of each month and updates the
  rolling `dependency-audit` issue.
- The script is the source of truth for current and latest versions. It is
  deterministic and never edits files.
- The schedule lives on GitHub Actions, not on the local machine. The workflow
  file must be on `main` to be scheduled; the job checks out `dev/v0.6.0`.
- The build JDK is 25 (current LTS) and the runtime target is Java 8. Java 8 is a
  hard constraint from `AGENTS.md`; never propose a dependency that requires a
  newer Java without an explicit migration plan.

## Steps

1. Read the latest report, in this order:
   - `gh issue list --label dependency-audit --state open --json number,body`
   - or `python3 scripts/check-dependency-updates.py --format json`
2. Do not re-check items with `status: current`, `managed`, `accepted`,
   `not_used`, or `unpinned`. They are already classified. `accepted` items are
   recorded in `scripts/dependency-audit-exceptions.json`; do not re-open them.
3. For each `status: needs_review`, `unknown`, or `outdated` item:
   - Find the release notes and the minimum Java version.
   - Check for removed or changed APIs, deprecations, and behavior changes that
     affect this repository.
   - Record the source URL and a one-line conclusion.
   - Do not put a patch or minor in "Safe to upgrade now" until its release
     notes and minimum Java version have been checked; a minor release can
     raise the Java baseline.
4. Render the triage table in the output format below. Keep the script's
   `current`, `latest`, and `delta` values; add an `assessment` column.
5. Group upgrade proposals by patch, minor, and major.
6. Apply "Safe to upgrade now" items in the audited POMs without asking, as the
   root `AGENTS.md` Permissions section allows, and deliver them like any other
   change. Majors, minimum-Java changes, new dependencies, workflows, and
   `mkdocs/requirements.txt` that the assessment supports go on a PR, with each
   item's effect, compatibility risk, and reversal under `Needs maintainer`.
7. If a lookup fails twice, mark the item `unknown`. Never guess a version.

## Output format

```markdown
# Dependency triage — YYYY-MM-DD

| Component | Current | Latest | Delta | Assessment | Source |
|---|---|---|---|---|---|
| com.google.guava:guava | 33.6.0-jre | 33.7.2-jre | minor | Java 8 compatible; patch-level risk | https://github.com/google/guava/releases |
```

End with three short sections:

- **Safe to upgrade now**: patch/minor whose release notes and minimum Java
  version have been checked and show no relevant breaking changes.
- **On a PR for maintainer review**: major upgrades, minimum-Java changes, or behavior
  changes, applied per step 6 or reported with the reason they were not applied.
- **Unknown**: anything the script or the lookup could not resolve.

## Guardrails

- Stable releases only; ignore SNAPSHOT, RC, alpha, beta, M, EA, and preview.
- Keep the build JDK 25 and the Java 8+ runtime compatibility baseline unless the
  assessment shows a migration is needed; then change it only on a PR with its
  effect, compatibility risk, and reversal under `Needs maintainer`, never as a
  side effect of another upgrade.
- Do not upgrade a major dependency just because it is newer; check the Java 8
  contract and the CI `runtime-consumer` matrix.
- The audit reports; the root `AGENTS.md` Permissions section decides which
  upgrades land directly and which go through a PR.
