# Review context: immutable collection return types

Change: public and package-private collection accessors in `core/` whose contents are never null
now declare Guava `ImmutableList` / `ImmutableMap` (and `ImmutableList<ImmutableSet<ParId>>` for
`ExecutorWaitReport.Component.members()/cycle()`). Accessors whose elements may be null keep
`List`. The maintainer accepted breaking `0.x` API changes for this. Commit c5eb99fc is the
behavior commit; 083a9f22 is a refactoring-review commit (BatchRaceResult retains its
TaskBatchResult and delegates; winnerIndices parameter takes ImmutableList without copying).
The refactoring-review report (settled: R1, R3 applied; R2 deferred) is
`.agents/reviews/refactoring-immutable-public-accessors-2026-12-05/report.md` in the working
checkout, not in the snapshot.

Attack surfaces:
- Contract vs implementation: every narrowed accessor must already return an immutable instance of
  the declared type with the same contents, order, equality, and snapshot timing; check each
  backing assignment, including `Maps.immutableEnumMap` and builders.
- Nullability: no narrowed accessor may hold null elements, keys, or values (Guava rejects them);
  check that each accessor left as `List` truly can contain null, and that none was missed.
- Generics and source compatibility: invariance of nested types (`List<Set<ParId>>` callers),
  overload resolution at call sites, Java 8 target.
- Behavior preservation of 083a9f22 (identity of returned instances, exception messages using the
  batch name).
- Tests: the `@SuppressWarnings("DoNotCall")` additions keep runtime UnsupportedOperationException
  checks; check they are not hiding anything else in those methods.
- Documentation: CHANGELOG entry accuracy and completeness against the diff, and the two design
  table edits.
