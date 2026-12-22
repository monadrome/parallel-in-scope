# PIT record: remove the process-wide installation slot (2026-11-28)

The change deletes `ParRuntime.installGlobal(ParRuntime)`, `ParRuntime.global()`, and the static
slot behind them ([runtime ownership](../../design/task-graph.md#executor-binding)), with the tests that
exercised them. The deleted methods leave no mutation sites. It edits `ParRuntime.close()`, which
loses the compare-and-set that released the slot. The retained contract is the runtime lifecycle in
the `ParRuntime` Javadoc: `close()` is idempotent, rejects new work, and shuts down only
framework-owned services after admitted runs drain.

The runs look for lost evidence: a retained behavior whose only killing test was one of the deleted
installation tests. The 2026-11-27 record notes that the `ParRuntime.<init>` ticker-default site was
once killed by `closingTheInstalledInstanceReleasesTheGlobalSlot`, so that site is checked by name.

## Scope and configuration

- Production classes: `ParRuntime*` (including `ParRuntimeSnapshot`, `ParRuntime$Builder`, and
  `ParRuntime$DispatchingScheduledExecutorService`), the lifecycle mechanism the change edited.
- Tests: `io.github.monadrome.parallelinscope.*`; the `pitest` profile excludes `*LincheckTest`.
- Mutators: `CONDITIONALS_BOUNDARY`, `NEGATE_CONDITIONALS`, `INCREMENTS`, `INVERT_NEGS`,
  `NULL_RETURNS`, `FALSE_RETURNS`, `TRUE_RETURNS`, `PRIMITIVE_RETURNS`, `EMPTY_RETURNS`,
  `VOID_METHOD_CALLS`. Profile defaults for threads and timeouts. `INCREMENTS` and `INVERT_NEGS`
  found no sites in these classes, so neither run generated a mutant for them.
- Collaborators: none added. The edit removes a compare-and-set on a field only the deleted methods
  read, so no collaborator's input or call order changes; `ExecutorRuntime*` and `ExecutorIdentity*`
  were not reached by the deleted code.
- Toolchain: OpenJDK 25.0.4.1 (Homebrew), Maven 3.9.11 offline, PIT 1.30.1. No run used a history
  input.

| Label | Revision | Target classes | Target tests | Mutants | Raw statuses |
| --- | --- | --- | --- | --- | --- |
| `focused-par-runtime-narrow` | refactor commit | `ParRuntime`, `ParRuntime$*` | `ParRuntime*` only | 101 | 82 `KILLED`, 4 `SURVIVED`, 11 `NO_COVERAGE`, 3 `TIMED_OUT`, 1 `RUN_ERROR` |
| `focused-par-runtime-final` | docs fix commit (final production and test code) | `ParRuntime*` | root package | 107 | 98 `KILLED`, 3 `SURVIVED`, 2 `NO_COVERAGE`, 4 `TIMED_OUT` |

The narrow run is iteration feedback only: its test selection omitted the group and batch tests that
reach `ParRuntime`, which produced the extra `NO_COVERAGE` entries. Its `RUN_ERROR` is the removed
`Monitor::leave` after a satisfied wait in `awaitQuiescence`, a liveness mutant whose minion exited
abnormally; in the final run the same mutant is `KILLED`. The final run is the evidence.
Production and test code are identical between the two revisions; the final revision adds only a
documentation commit.

## Comparison with the 2026-11-27 final run

That run (`focused-par-runtime-final`, same scope and mutators) generated 113 mutants: 103 `KILLED`,
4 `SURVIVED`, 2 `NO_COVERAGE`, 4 `TIMED_OUT`. This run has six fewer mutants, all in removed code:
five previously `KILLED` and the `installGlobal` closed-runtime `checkState` survivor. Every other
non-killed entry has the same class, method, mutator, and status. No retained mutant changed from
`KILLED` to another status, so the deleted tests carried no unique evidence. The `close()` mutants
(negated first-close check, removed `shutdownServicesWhenAdmissionsComplete` call) are `KILLED` by
`ParRuntimeTest.quiescenceRetiresTheTimeoutActionThreads`.

## Dispositions

| Class and method | Mutation | Raw status | Disposition |
| --- | --- | --- | --- |
| `ParRuntime.<init>` | negated `builder.ticker == null` | `SURVIVED` | Equivalent (2026-11-27 record) |
| `ParRuntime.ticker` | null return | `SURVIVED` | Equivalent (2026-11-24 record) |
| `ParRuntime.awaitQuiescence` | zero-budget boundary | `SURVIVED` | Accepted residual limitation, pre-existing (maintainer, 2026-11-25) |
| `ParRuntime.enterAdmission` | negated last-back-out check | `NO_COVERAGE` | Accepted residual limitation, pre-existing (maintainer, 2026-11-25) |
| `ParRuntime.enterAdmission` | removed `shutdownServicesWhenAdmissionsComplete` call | `NO_COVERAGE` | Accepted residual limitation, pre-existing (maintainer, 2026-11-25) |
| `ParRuntime.awaitQuiescence` | removed `Monitor::leave` in the zero-budget branch | `TIMED_OUT` | Expected mutation-induced liveness failure |
| `ParRuntime.enterAdmission` | negated open-runtime return | `TIMED_OUT` | Expected mutation-induced liveness failure |
| `ParRuntime` execution-tracking listener (`lambda$trackExecutions$0`) | removed `Monitor::leave` | `TIMED_OUT` | Expected mutation-induced liveness failure |
| `ParRuntime$DispatchingScheduledExecutorService` scheduled action (`lambda$schedule$0`) | removed `ExecutorService::execute` | `TIMED_OUT` | Expected mutation-induced liveness failure |

- `ParRuntime.<init>`, negated ticker default: the 2026-11-27 equivalence argument still holds for
  every runtime the public API can build. The public builder cannot set a ticker, and a null ticker maps to `Ticker.systemTicker()` in
  `MultiTaskContext.domainFor`. That record already observed the site `SURVIVED` while the
  installation tests still existed, so this change loses no evidence there. The caveat carries over:
  under the package-private `Builder.ticker` test seam the mutant swaps a fake ticker for the system
  ticker and the two seam users do not detect it, a weakness of the seam rather than of a contract.
- The accepted limitations and timeouts are in methods this change did not edit, with the same raw
  statuses and liveness mechanisms as the 2026-11-24 and 2026-11-27 records.

## Overall status

**Pass**, with the limitations above: two equivalent survivors, three maintainer-accepted
pre-existing gaps, and four expected mutation-induced liveness timeouts, all in unchanged code
paths. The removal deleted the one accepted `installGlobal` survivor along with its code.
