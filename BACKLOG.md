# Backlog

Remove completed tasks. Keep open designs in `design/proposal/`.

## Site migration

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

## Executors and performance (P0021, P0027)

- Repeat the wait-graph probe with one pool registered bare and TTL-wrapped.
  Two identities can hide starvation. Changing identity requires a contract decision.
- Before publishing preparation or sliding-window numbers, measure TTL capture,
  preparation retention, simultaneous timeouts, blocked logging and cancellation-dispatch latency.
  The window bounds neither total requests nor memory.
- Before indexing `GroupValues`, compare [lookup times](verification/benchmarks/README.md)
  with construction cost and retained memory, including for small groups.
  `TaskGroupResult` already uses its member map for named reads.
- Successful batches and groups derive counts from their size. Measure repeated
  `terminationKindCounts` calls on mixed outcomes before caching them.
- Measure the benefit of removing the second member-value fold and of
  precomputing results for frequent graph queries.

## Documentation (P0022)

- Check task-group cancellation and lifecycle docs for retired listeners,
  direct CANCELLED observations and stale resolve signatures. Distinguish exit
  confirmation from observation publication and keep one source for each rule.
- Check whether failure is limited to user and submission failures in `task-group-api-and-options.md`. Show nested
  checked batch and unchecked group exception reads without adding throwing callbacks.
- Explain why a pure timeout can leave `failedTaskResult()` empty and why
  `ABORTED_BY_FAIL_FAST` covers both cancelled runs and unsubmitted tasks.
- Check suspect 0.2 changelog entries against introducing commits. Move 0.3
  items and remove duplicates. Leave published typos alone.
- Link `design/runner-interrupt-explainer.html` as teaching material or retire it.
- Share a useful compilable example with the demo or consumer without copying the entire API.
- Check that user guides describe `SubmissionException` as package-private.
- Review frontmatter, overlapping graveyard content and bilingual differences for unique value.

## Build and release (P0023)

- Compare jar SHA-256 and cache restore order across JDK 25 install and Java 8
  execution in current CI before attributing differences to cache overwrites.
- Reuse docs, format and Java 8 consumer results for release. Verify isolated
  resolution from Central after publication and record status, version and source revision.
- Match consumer sources to the stable version checked by `scripts/verify-maven-central.sh`.
- Pin Actions revisions and align the POM SCM tag with source. Compare two
  clean builds for reproducibility claims and require a real JPMS consumer before naming a module.

## Tests and static analysis

- Review ownership of the `CancellationTokenTest` wait helper and the
  convergence/`CheckpointsOutcome` helper docs (P0029).
- Check disputed `TaskFutureTest` negative assertions against the emitter and
  adjacent checks. Demonstrate regression detection or document removal (P0029).
- Verify and clean test usages before considering raising `MustBeClosedChecker` above WARN (P0030).
- Before proposing `RestrictedApi`, identify allowed tests and production delegation paths (P0030).
- Measure additional findings before extending `CheckReturnValue` from types to packages (P0030).
- Decide annotations for `submissionExecutorIsAdapter` and `TaskExecutionContext`
  timing queries and when callers may ignore `awaitQuiescence` or `awaitExecutionExit` (P0030).
- In `scripts/tests/test_check_proposal.py`, use a literal English fixture or
  assert that the replacement changed `VALID` (refactoring review R7/T2).
- Before 1.0 and after large core refactors, recheck internal comments against
  `verification/comment-burn-down-2026-11.md`. Include later edits and revisit
  which claims readers can infer from the current code.
