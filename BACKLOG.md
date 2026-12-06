# Backlog

Changes planned before a specific release. Landed items are removed rather
than struck through; the changelog and Git history keep the record. Open
design questions live in `design/proposal/`, not here. Entries cite the
retired inventory ids once for traceability.

## Maintenance and verification (no release target)

Each entry is a verification or maintenance task, not an open design question;
entries harvested from reclassified proposals cite the retired proposal id.

- Re-verify the bare-vs-TTL-wrapper identity probe against the current
  runtime-level executor wait graph: one pool registered both bare and
  TTL-wrapped is two executor identities, so a missing cycle between them
  reflects the identity contract, not the absence of starvation. Any change to the
  resource-identity projection is a separate contract decision (was P0021).
- Clarify borrowed-executor shutdown ordering (runtime close, awaitQuiescence,
  then pool shutdown) in user-facing docs before evaluating any fast
  stable-shutdown diagnosis; a shutdown preflight is not race elimination
  (was P0021).
- Measure TTL capture cost, preparation retention, simultaneous timeout
  expiry, blocked logging backends, and cancellation-dispatch latency before
  writing performance numbers about full preparation or the sliding window;
  the window is not a global request or memory bound (was P0021).
- Review task-group-cancellation and task-group-lifecycle for stale claims:
  removed listener/direct-CANCELLED observation wording, the resolve-signature
  enumeration, and conflation of execution-exit confirmation with observation
  publication; keep cancellation and observation single-sourced (was P0022).
- Review the over-strong "failure only means user/submission failure" wording
  in task-group-api-and-options and explain nested checked (batch) versus
  unchecked (group) exception reads with concrete consuming code; do not add
  a throwing-callback family to unify the surface (was P0022).
- Teach in the user guide that an empty batch `failedTaskResult()` for a pure
  timeout does not mean all tasks succeeded, and that `ABORTED_BY_FAIL_FAST`
  covers both ran-then-cancelled and never-submitted elements, so the
  termination alone cannot reconstruct execution history (was P0022).
- Verify CHANGELOG entries for 0.3 development items misplaced in the 0.2
  section against their introducing commits, de-duplicate, and re-home them;
  published wording typos stay (was P0022).
- Decide whether `design/runner-interrupt-explainer.html` stays as reachable
  teaching material or is deleted (was P0022).
- Co-source compilable documentation examples with the demo/consumer where a
  narrow sample shows real value, instead of a full-surface API cache
  (was P0022).
- Re-check user-guide wording that names the package-private
  `SubmissionException`; user docs must not present package-private types as
  user-facing API (was P0022).
- Handle the zh philosophy int-code narrative, the frontmatter and duplicate
  graveyard overlap, and the docs bilingual length differences by content
  value (was P0022).
- Verify jar identity in the CI Java 8 job across the JDK 25 install and the
  JDK 8 switch (SHA-256 output and cache-restore order); the historical
  cache-overwrite explanation needs current runs, not old logs (was P0023).
- Make the release path reuse the documentation, format, and real Java 8
  consumer results, and add a post-release isolated-resolution smoke proving
  Central serves the deployed artifact; record actual status, version, and
  source revision — a successful deploy summary is not download evidence
  (was P0023).
- Keep consumer sources aligned with the API generation they verify, so
  `scripts/verify-maven-central.sh` can check old stable coordinates without
  compiling mismatched sources (was P0023).
- Pin GitHub Actions revisions, align the POM SCM tag with source identity,
  and decide Automatic-Module-Name only when a real JPMS downstream exists;
  reproducibility claims need two clean rebuilds compared (was P0023).
- Plan the docs-site move off Material for MkDocs before its end of life on
  2027-05-05 (https://zensical.org/upcoming-changes/). Its successor, Zensical,
  cannot build this site yet: it does not support `mkdocs-static-i18n`, which
  builds the `en`/`zh` folders, the `zh` navigation, and the language switch
  (https://github.com/zensical/backlog/issues/1, open as of 2026-12-06). Its
  search engine replaces the Lunr-based plugin and takes the search language
  from `theme.language`, so check Chinese search quality. Until then, keep
  taking 9.8.x security patches. When that backlog item lands, run `zensical build` on a branch and compare both locales' pages,
  navigation, search, and the `zh-CN` redirects. Re-check by 2027-03 at the
  latest. If i18n support is still missing, choose between pinning the last
  Material release, splitting the build per locale, and another multilingual
  generator.
- Measure before choosing any of: a shared name index for
  `TaskGroupResult`/`GroupValues` lookups, cached `terminationKindCounts`,
  member-value double-fold elimination, or derived projections for frequent
  graph queries. No caching or index without current-version measurements;
  linear lookup in small groups is not a proven regression (was P0027).
- Review ownership of the `CancellationTokenTest` wait helper and the
  convergence/`CheckpointsOutcome` helper documentation (was P0029).
- Rule on `TaskFutureTest` placeholder negative assertions against the real
  emitter and neighboring behavior assertions: prove they detect regressions
  or record the deletion reason; the historical audits disagree, so neither
  is authoritative (was P0029).
- Verify and clean the `MustBeClosedChecker` test usages, then evaluate
  raising the check from WARN (was P0030).
- If `RestrictedApi` is proposed, first name the test allowlist and the
  production delegation call paths (was P0030).
- Package-level `CheckReturnValue` needs fresh real-hit evidence over the
  current class/interface-level rules (was P0030).
- Decide the annotation use for `submissionExecutorIsAdapter` and
  `TaskExecutionContext` timing queries, and the ignore policy for
  `awaitQuiescence`/`awaitExecutionExit` boolean results (was P0030).
- Replace the derived `VALID_EN = VALID.replace(...)` fixture in
  `scripts/tests/test_check_proposal.py` with a literal English fixture, or
  assert the replacement happened, so the English-heading case cannot
  silently pin the Chinese fixture (was refactoring-review R7/T2).
- Re-run the internal-comment burn-down on the core sources before the 1.0
  release and after any large refactor of `core/src/main/java`: renames and
  restructures change what is derivable from code, so deleted claims can
  become load-bearing and kept ones derivable. The adjudication baseline
  through 2026-11 is `verification/comment-burn-down-2026-11.md`; comments
  added or modified since are unadjudicated.
