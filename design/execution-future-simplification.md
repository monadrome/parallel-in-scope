# Execution Future Simplification and Phase Queries

> This document is the live contract of the execution-phase hint (`ExecutionPhase` and the
> non-blocking `phase()` query) and of the decision to move automatic queue purge off the main
> line: the user migration, the cancellation/terminality race rules, and the trade-offs of the
> simplified mechanism.

## Decision

Remove the automatic purger, the public purge configuration, and the general phase
notifications from the main line; keep the package-private `ExecutionPhaseHintFuture`, the
five-state `ExecutionPhase`, and the non-blocking `phase()` query.

The original implementation, configuration, tests, and documentation are kept on the
`dev/experimental` branch. The main line no longer propagates pre-execution cancellation
signals into the executor's/runtime's maintenance services.

## User code and migration

Before, a user could enable cancellation-driven automatic queue maintenance:

```java
ParRuntime runtime = ParRuntime.builder()
        .register(ParId.of("io"), ioPool)
        .purgePolicy(ParRuntimePurgePolicy.builder().enabled(true).build())
        .build();
```

After, the runtime only manages structured execution; any needed physical-queue cleanup is the
executor owner's responsibility:

```java
ParRuntime runtime = ParRuntime.builder()
        .register(ParId.of("io"), ioPool)
        .build();
ioPool.purge(); // the application's own maintenance boundary
```

One JDK purge call is not equivalent to the former automatic maintenance; sustained traffic
requires the application to manage the maintenance cycle and shutdown itself. See the
[v0.3 migration guide](../docs/en/migration-v0.3.md#executor-queue-cleanup) for the concrete
removed entries.

The removed maintenance failure surface is the coordination of phase-notification ordering,
capture release for observers, cancellation estimation, and maintenance-service shutdown. This
is not a claim that new defects were found in those paths. Cancellation, interrupt delivery,
and execution-exit semantics are unchanged; cancelled items may remain in the physical queue
and occupy bounded capacity, causing later rejections. Applications that never enabled
automatic purge already had this behavior.

## The phase query contract

`ExecutionPhase` is a hint about execution rights and exit progress, independent of the
future's completion state. It does not prove physical queueing, actual entry into user
execution, or that the thread has been handed back to the executor.

| Phase | Meaning |
| --- | --- |
| SUBMITTED | Execution rights not yet claimed by run, cancellation cleanup, or submission failure; fully prepared does not mean enqueued |
| RUNNING | run acquired execution rights and has not finished exit cleanup; does not guarantee user execution was entered |
| CANCELLED_BEFORE_RUN | Cancellation cleanup claimed execution rights; a later run will not enter execution; keep this classification |
| CANCEL_REQUESTED_RUNNING | run has acquired execution rights and the future has been cancelled; does not prove the execution has exited |
| TERMINAL | run's exit cleanup finished (including exceptional exit), or a submission failure acquired execution rights; the latter can precede the future's settlement |

- `phase()` MUST be non-blocking, MUST NOT read or clear the calling thread's interrupt flag,
  and MUST NOT depend on callbacks.
- While a running future is cancelled but exit cleanup has not completed, a query MUST be able
  to report `CANCEL_REQUESTED_RUNNING`, even if the cancelling thread is blocked in interrupt
  delivery, or the delivery threw and afterDone never ran.
- After exit cleanup publishes `TERMINAL`, a late cancellation cleanup MUST NOT regress the
  state to `CANCEL_REQUESTED_RUNNING`.
- Exit cleanup MUST publish `TERMINAL` even when restoring the entry interrupt flag throws (a
  custom `Thread.interrupt` can): publication sits in the `finally` around the restore, so a
  completed task never stays `RUNNING`.
- A query is a concurrent snapshot, not a complete phase history; callers may miss intermediate
  phases. Concurrent phase/future reads are not a cross-field transaction and MUST NOT be used
  as proof of "certainly running at cancellation" or "the thread was certainly handed over".
- `cancel()`'s boolean still only means whether that call successfully cancelled the future;
  it MUST NOT be used to determine before-run cancellation.
- The library MUST NOT automatically purge the user's executor because a task was cancelled;
  cancellation MUST NOT be interpreted as physical queue removal.

The authoritative requirements for execution exit and interrupt delivery remain in the
submission/lifecycle contracts and the
[interruption contract, "cancel-interrupt delivery stays within bounds"](interruption-contract.md#24-cancel-interrupt-delivery-stays-within-bounds)
respectively; their protocols are not duplicated here.

## The simplified mechanism and its trade-offs

Keep the existing AtomicReference arbitration of execution rights. run, before-run
cancellation, and submission failure still race once from SUBMITTED for the claim.
Cancellation cleanup uses CAS to advance the running state, and run publishes the terminal
state on exit, so after deleting the two synchronized regions used for notification ordering,
a late cancellation cannot overwrite the terminal state.

Queries read the phase; when RUNNING coincides with observing the future cancelled, they
return the running-cancelled hint. This makes the window — cancellation committed but
interruptTask not yet returned — queryable, without adding notifications, polling, or a second
copy of cancellation state.

Keep AbstractFuture responsible for results and listeners; keep the
ExecutionRecord/TaskObservation execution-completion barrier; keep the runner delivery
handshake, inline isolation, the two-round submission-failure attribution, and capture
release.

The original draft's single claimed bit is not adopted: it cannot provide the phase queries
the user required. Nor is this change a replacement with FutureTask + ExecutionList: that
direction would reuse standard execution/interruption mechanisms, but this change did not
verify its adaptation of submission-failure claim-before-settle, inline isolation, the
execution barrier, or post-cancellation exception diagnostics, so it cannot be regarded as a
proven alternative. The existing interrupt handshake already has independent proofs and
regressions; removing notifications does not change that protocol.

Of the A/B/C trade-offs, a dedicated cancellation callback could keep automatic purge but
would leave estimation and maintenance lifecycles; periodic scanning could remove cancellation
estimation but introduces periodic cost and cleanup latency. The user chose A and explicitly
kept the queries, so this keeps the phase state, removes the notification and maintenance
dependencies, and adds no new cleanup entry.

The root AGENTS.md confirmation requirement for low-level concurrency mechanisms is satisfied
by this explicit implementation request: the removed monitor was previously used for
notification ordering, the retained delivery protocol is unchanged, and CAS continues to
arbitrate execution rights as before.

## Regression locks

`ExecutionPhaseHintFutureTest` owns the phase query contract. The cancellation supplement in
`phase()` and the `TERMINAL` publication after a throwing restore are registered as
`phase-query-reports-cancel-requested-running` and
`terminal-phase-published-after-failed-restore` in the
[race-claim registry](../verification/race-claims/README.md). A late cancellation cleanup is
released by a test-side gate only after the runner publishes `TERMINAL`, rather than by scheduling
races, so the no-regression rule is checked deterministically without a production hook.
