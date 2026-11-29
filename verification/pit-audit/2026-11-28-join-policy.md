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
  `VOID_METHOD_CALLS`. Threads 8, timeout constant 60000 ms, factor 1.25.
- Revision: the last code commit of the branch (`run-meta/final.txt`); later commits change
  documentation only. Toolchain: OpenJDK 25.0.4.1 (Homebrew), Maven 3.9.11 offline, PIT 1.30.1. No
  history input.

| Label | Mutants | Raw statuses |
| --- | --- | --- |
| `final` | 489 | 469 `KILLED`, 11 `SURVIVED`, 8 `NO_COVERAGE`, 1 `TIMED_OUT` |

The first attempt of the same command aborted in PIT's coverage phase because the unrelated timing
test `ParRuntimeQuiescenceTest#awaitQuiescenceAfterCloseWaitsOutStillRunningExecutions` did not pass
without mutation; it passes in every full `mvn test` of the change. It was retried once as a known
transient.

Earlier focused runs during the change found survivors in new code (the batch derivation's
direct-cancel priority and an unobservable token read, the await-all combine skip's success-count
boundary, the `GroupStart.joinPolicy` thread check, the combine-failure `failFastCancel()` call, and
the await-all all-success combine path). Each was fixed by a test or by removing the unobservable
code before this final run.

## Dispositions

Every `SURVIVED`, `NO_COVERAGE`, and `TIMED_OUT` entry is on a line this change did not modify
(checked against `git diff -U0` of the base), and each matches an entry, by class, method, mutator,
and description, in the earlier audits under `verification/pit-audit/`:

- `TaskGroup`: `abandonStartup` (`CancellationToken::cancel` removal survives; both
  `addSuppressed` calls have no coverage), `awaitExecutionExit` (true return, no coverage),
  `bindTokens` (`RequestCancellationLink::sever` removal), `cancelGroupAndUnfinishedMembers` (two
  negated conditionals survive, the member-token `cancel` has no coverage), `cancelPrepared`,
  `converge` (the `values.isDone()` guard on the publication-failure path), `memberAt` (boundary),
  `prepare` (one negated conditional, the `cancelPrepared` call), `submitPrepared`.
- `TaskBatch`: `finishCombined` (`awaitElementsAndSubmission` removal), `reportString`,
  `valuesOrThrow` (package-private).
- `TaskGroupDefinition#admitCancellation` (null return).

These are unchanged from before this change and stay recorded gaps of the existing audits; this
change neither adds nor removes their evidence.

The `TIMED_OUT` entry (`TaskGroup#prepare`, negated conditional) is on an unchanged line and is
**inconclusive**: no focused reproduction attributed it.

## Status

`pass` for the changed code (every mutant on a modified line is `KILLED`), with the pre-existing
gaps above unchanged and one inconclusive timeout on an unchanged line.
