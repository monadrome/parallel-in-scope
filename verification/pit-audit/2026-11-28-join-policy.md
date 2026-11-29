# Scope-termination determinism and JoinPolicy.AWAIT_ALL: PIT record, 2026-11-28

This record covers mutation testing for the change that derives the scope termination from frozen
results (removing `ScopeTerminationAccumulator`) and adds `JoinPolicy.AWAIT_ALL`. The evidence is
archived under [`2026-11-28-join-policy/`](2026-11-28-join-policy/README.md). Every count below
comes from its raw XML.

## Applicability and contract

PIT applies because the change edits executable production code in the cancellation and scope
convergence mechanism. The contracts are `design/task-termination-and-scope.md` section 4 (the scope
termination is a function of frozen results, failures first) and `design/cancellation-propagation.md`
section 1.1 (the join policy decides only when the outcome is decided; the await-all combine skip).
`ScopeTerminationAccumulator` was deleted and leaves no mutation sites.

## Scope and configuration

- Production classes: every changed executable class and its nested classes: `TaskBatch*`,
  `TaskBatchResult`, `TaskGroup*`, `CancellationToken*`, `Par*`, `BatchOptions`, `GroupDraft*`,
  `TokenOutcomes`, `TaskGroupDefinition*`, `ScopeTermination*`.
- Tests: `io.github.monadrome.parallelinscope.*`; the `pitest` profile excludes `*LincheckTest`.
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`,
  `VOID_METHOD_CALLS`. Threads 8, timeout constant 60000 ms, factor 1.25, except the focused run.
- Toolchain: OpenJDK 25.0.4.1 (Homebrew), Maven 3.9.11 offline, PIT 1.30.1. No run used a history
  input. Revisions and commands are in `run-meta/`.

| Label | Revision | Target classes | Target tests | Mutants | Raw statuses |
| --- | --- | --- | --- | --- | --- |
| `final` | last code commit before the execution-exit test | changed classes | root package | 489 | 469 `KILLED`, 11 `SURVIVED`, 8 `NO_COVERAGE`, 1 `TIMED_OUT` |
| `head-9bbeee48` | with the execution-exit test | changed classes | root package | 603 | 580 `KILLED`, 11 `SURVIVED`, 8 `NO_COVERAGE`, 4 `TIMED_OUT` |
| `focused-timeouts` | same | `TaskGroup*` | `TaskGroupExecutionExitTest`, `TaskGroupAdoptedFutureTest`, `AwaitAllJoinPolicyTest` | 154 | 116 `KILLED`, 18 `SURVIVED`, 14 `NO_COVERAGE`, 6 `TIMED_OUT` (focused mutators `NEGATE_CONDITIONALS`, `NULL_RETURNS`, timeout constant 15000 ms) |

The `final` run mutated only the top-level classes: its command was passed through `sh -c`, which
expanded each `$*` nested-class pattern to nothing (its XML covers 10 classes and no nested class).
`head-9bbeee48` was run without that expansion and covers the nested classes as well (114 more
mutants, all in nested classes), so it is the authoritative run; `final` is kept only as the
earlier record. The first attempt of `final` aborted
in PIT's coverage phase because the unrelated timing test
`ParRuntimeQuiescenceTest#awaitQuiescenceAfterCloseWaitsOutStillRunningExecutions` did not pass
without mutation; it passes in every full `mvn test` of the change and was retried once.

Earlier focused runs during the change found survivors in new code (the batch derivation's
direct-cancel priority and an unobservable token read, the await-all combine skip's success-count
boundary, the `GroupStart.joinPolicy` thread check, the combine-failure `failFastCancel()` call, and
the await-all all-success combine path). Each was fixed by a test or by removing the unobservable
code before these runs.

## Dispositions

### `TIMED_OUT`: expected mutation-induced liveness failures

All four `head-9bbeee48` timeouts are in `TaskGroup` preparation, on lines this change did not
modify. The `focused-timeouts` run reports each of them `KILLED` by a deterministic test, so each
is detected; the full run timed out because PIT ran a test that hangs on the mutant first.

| Mutant | Liveness mechanism | Focused rerun |
| --- | --- | --- |
| `TaskGroup#prepare`, negated `definition.combineSlot() == null` in the execution-exit slot count | A group without a combine registers one slot more than it has tasks; no execution releases it, so `runAll`'s bounded cleanup wait runs out its whole close budget (the remaining group deadline) | `KILLED` by `TaskGroupExecutionExitTest#emptyGroupReportsImmediateExecutionExit` |
| `TaskGroup$PreparationContext#prepareMember`, null return for an adopted member | Admission fails with `NullPointerException` after the member's execution-exit slot was registered; a manual application of this mutant hung `TaskGroupAdoptedFutureTest` for over 20 minutes (`logs/manual-prepareMember-adopted-null.log.gz`) | `KILLED` by `TaskGroupExecutionExitTest#groupWithoutCombineConfirmsExitOnceEveryMemberSettled` |
| `TaskGroup$RunBindings#adoptedAt`, null return | Same admission failure for an adopted member, raised one step earlier | `KILLED` by the same test |
| `TaskGroup$MemberState#adopted`, null return | Same admission failure, raised one step later | `KILLED` by the same test |

Disposition: **expected mutation-induced liveness failure** (`EXPECTED_MUTATION_LIVENESS`). The raw
status stays `TIMED_OUT`; acceptance is recorded in the assurance run.

### `SURVIVED` and `NO_COVERAGE`: pre-existing gaps

Every `SURVIVED` and `NO_COVERAGE` entry is on a line this change did not modify (checked against
`git diff -U0` of the base), and each matches an entry, by class, method, mutator, and description,
in the earlier audits under `verification/pit-audit/`:

- `TaskGroup`: `abandonStartup` (`CancellationToken::cancel` removal survives; both
  `addSuppressed` calls have no coverage), `awaitExecutionExit` (true return, no coverage),
  `bindTokens` (`RequestCancellationLink::sever` removal), `cancelGroupAndUnfinishedMembers` (two
  negated conditionals survive, the member-token `cancel` has no coverage), `cancelPrepared`,
  `converge` (the `values.isDone()` guard on the publication-failure path), `memberAt` (boundary),
  `prepare` (one negated conditional, the `cancelPrepared` call), `submitPrepared`.
- `TaskBatch`: `finishCombined` (`awaitElementsAndSubmission` removal), `reportString`,
  `valuesOrThrow` (package-private).
- `TaskGroupDefinition#admitCancellation` (null return).

Disposition: **residual nonblocking limitation**, unchanged by this change; the change neither adds
nor removes their evidence. The maintainer accepted all nineteen as residual nonblocking
limitations on 2026-11-29.

## Status

`pass`. For the changed code every mutant on a modified line is `KILLED`. The four `TIMED_OUT`
entries are expected mutation-induced liveness failures detected by deterministic tests; the
independent review of 2026-11-29 (GLM-5.4) approved those four dispositions. The nineteen
pre-existing gaps are accepted residual nonblocking limitations (maintainer, 2026-11-29).
