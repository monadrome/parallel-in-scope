# Code And Prose Conventions

Read when implementing or reviewing changes to project-authored code or prose;
Java-specific bullets apply only to Java.

## Key Conventions

### Comments and Javadoc <a id="comments"></a>

- Declaration Javadoc states the contract its reader can rely on: purpose,
  inputs and results, nullability, exceptions, concurrency, cancellation, and
  lifecycle. This includes internal declarations. Public Javadoc must make sense
  without reading package-private types; retain observable ordering and
  resource-lifetime guarantees in the contract.
- Do not add `@since` Javadoc tags before the 1.0.0 release: the pre-1.0.0 API
  changes too frequently for version tracking to help. Do not add `@author`
  tags; authorship is unambiguous and tracked by Git.
- Put maintainer-only algorithms and local protocol explanations in ordinary
  `/* ... */` comments inside the owning class or private mechanism. Use
  `@implNote` only for implementation details useful in generated API docs,
  after registering the tag in the Javadoc build. `@implSpec` states requirements
  on implementers or overrides, not a private algorithm.
- Keep ordering, race, lifetime, and dependency proofs beside the statements
  they justify. In tests, preserve the reason for unusual setup or assertions.
  Keep durable decisions and cross-method invariants in the owning design
  document. A private protocol in public Javadoc can look like an API guarantee.
- Keep test comment cleanup separate from fixture, helper and synchronization
  changes. Preserve the controlled interleaving. Verify a change to a gate or
  sleep independently. Check negative assertions against what the code can
  actually emit and what neighboring assertions cover.
- Write Javadoc and comments that make sense without following a reference.
  Replace pointers to repository Markdown files or numbered sections with the
  mechanism's name and its local effect. In Javadoc, link to Java symbols with
  `{@link}`. Keep links to specifications, papers, or upstream bugs when they
  add evidence.
- Express routine behavior through names, structure, and tests. Before moving
  or deleting a comment, preserve each distinct valid claim and correct claims
  that no longer match the code. Do not use comment count, density, or length
  as a deletion criterion or add mechanical gates for them. These rules apply
  to library, tests, and demo. A blanket ban can erase the reason two statements
  must stay in order. A length limit cannot distinguish that proof from narration.

### Language and Java conventions

- Java 8 APIs only in `core/src/main/java`.
- Use American English in code and prose, except the doubled-`l` family:
  `cancelled`, `cancelling`, `canceller`, `cancellable`, `signalling`, `labelled`.
  Respelled public members need changelog entries that name the replacement.
  Preserve third-party names and original spellings in dated records (released
  changelogs and published migration guides).
- For documentation language, including code/proper-name/historical exceptions and existing
  Chinese content, read Documentation Audiences in
  [documentation maintenance](documentation.md) before writing or editing that content.
- Accessors use the bare `x()` style everywhere (`token.state()`, `event.result()`);
  do not introduce `getX()`/`isX()` forms. Methods implementing JDK or
  third-party contracts keep their mandated names (`ExecutorService.isShutdown()`,
  `Monitor.Guard.isSatisfied()`).
- Every library package under `core/src/main/java` has `package-info.java` with JSpecify
  `@NullMarked`; consumer modules keep their own nullability policy.
  annotate only exceptions with `org.jspecify.annotations.Nullable`
  (TYPE_USE position, compile scope). NullAway enforces the annotations at
  compile time via Error Prone; the build requires JDK 25 (LTS) while the
  bytecode target stays at release 8.
- Do not annotate local variables with `@Nullable`; NullAway tracks local
  nullness through control flow. `@Nullable` on nested type uses, such as a
  collection's element type, remains valid.
- Prefer immutable data: `final` classes with `final` fields, and Guava immutable
  collections (`ImmutableList`, `ImmutableSet`, `ImmutableMap`) built with `of`,
  `copyOf`, a builder, or `toImmutableList()`, over `Collections.unmodifiable*`
  wrappers. A wrapper does not copy: it is a read-only view that changes with its
  backing collection, and its declared type does not tell callers it is immutable.
  Guava immutable collections reject null elements, keys, and values, so a
  collection whose contract allows them (for example `TaskBatchResult.completions()`)
  keeps a defensive copy wrapped with `Collections.unmodifiable*`.
- Declare return types and fields as the most specific type whose contract adds or
  changes a behavior callers rely on: `ImmutableList` rather than `List`,
  `ListenableFuture` rather than `Future`. Implementation-only subtypes that add no
  such guarantee (`ArrayList`, a concrete future class) stay behind the interface.
  Parameters accept the most general type the method needs (`Iterable`,
  `Collection`, `Future`); a package-private parameter stored without copying takes
  the immutable type instead. Apply this to new declarations and to existing ones
  whose signature or implementation changes, not Javadoc-only edits; changing an
  existing public signature follows the public API rules below.
- For logging, follow the [provider and delivery rules](../design/task-group-api-and-options.md#logging).
- Runtime checks follow Guava's conditional-failure taxonomy: caller violations
  use `Preconditions.checkArgument` for arguments, `checkState` for state, and
  `checkNotNull` for nulls (prefer over `Objects.requireNonNull`); dependency and
  internal invariants use `Verify.verify`/`verifyNotNull`; platform
  impossibilities throw `AssertionError`.
  Keep hand-built checks for ordered validation, causes, custom exceptions,
  intended JDK exception types, or expensive message arguments. Migrate existing
  checks only when touched.
- Exception messages are lowercase sentence fragments without a trailing
  period; they interpolate the offending value or id and name the actionable
  alternative when one exists. A leading code identifier keeps its exact casing
  (`"ParRuntime is closed"`). Message templates use
  `%s` only (Guava `lenientFormat` supports nothing else).
- A test class's name matches its file name, so `mvn test -Dtest=<FileName>` selects
  the intended class.
- Suffixes: `Scope` is a lifecycle scope (public scopes are closeable;
  package-private scopes may be stack-installed); `Context` is a data carrier;
  `Step` is a one-shot builder stage (`GroupStart` opens the chain); `Id` is an
  immutable logical-entry identifier.
- `State` names a stage in a process: one situation inside an encompassing
  lifecycle that implies what may come next. Machine-position enums
  (`CancellationToken.State`, `ExecutionState`) use it. The object that holds such
  an enum and owns its transitions is named for what it is (`ExecutionRecord`),
  not as a second `...State`, so the holder and its enum never differ by one word.
  `Status` names the outcome of an operation: a final, resulting condition.
  Terminal task outcomes keep their own
  type (`TaskTermination`); live stage views are `State`, never `Status`.
- Public APIs and SPI may break between `0.x` releases without compatibility
  shims for meaningful improvements with documented rationale.
- For public API renames or signature changes, update the implementation,
  tests, user documentation, and the changelog entry as one change. Keep the
  rationale explicit so future maintainers can distinguish intentional API
  evolution from accidental breakage.
- The project does not maintain migration guides: each breaking change carries
  its migration action in its changelog entry, which must be self-contained.
  Migration guides published for released versions are frozen dated records.

## Test and static analysis follow-ups <a id="test-and-static-analysis-follow-ups"></a>

Recheck these questions when touching the associated helper, rule or fixture.

- Review ownership of the `CancellationTokenTest` wait helper and the
  convergence/`CheckpointsOutcome` helper docs (P0029).
- Check disputed `TaskFutureTest` negative assertions against the emitter and
  adjacent checks. Demonstrate regression detection or document removal (P0029).
- Verify and clean test usages before considering raising `MustBeClosedChecker` above WARN (P0030).
- Before proposing `RestrictedApi`, identify allowed tests and production delegation paths (P0030).
- Measure additional findings before extending `CheckReturnValue` from types to packages (P0030).
- Decide annotations for `TaskExecutionContext`
  timing queries and when callers may ignore `awaitQuiescence` or `awaitExecutionExit` (P0030).
- In `scripts/tests/test_check_proposal.py`, use a literal English fixture or
  assert that the replacement changed `VALID` (refactoring review R7/T2).
- Before 1.0 and after large core refactors, recheck internal comments against
  `verification/comment-burn-down-2026-11.md`. Include later edits and revisit
  which claims readers can infer from the current code.

Revisit full NullAway JSpecify mode when generic, array and varargs support
is sufficient. An annotation cannot stand in for a protocol proof. Add a
return-value check only when a specific misuse justifies its scope.

### Error Prone triage <a id="error-prone-triage"></a>

For new findings, reproduce diagnostics on the current
tree before grouping fixes. Preserve intentional identity comparisons, queue
boundaries, asynchronous failures, cancellation, runner handoff and test
interleavings. A condition adapter can wake on one signal and the caller still
owns the predicate loop. Mechanical replacement or global suppression can erase a
contract test. Verify each batch and suppress only proven false positives.
