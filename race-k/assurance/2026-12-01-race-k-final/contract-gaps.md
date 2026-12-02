# Contract gaps (initial, before verification)

- **Validation order** (C-001): when several argument violations hold at once, which exception
  wins is unspecified. Candidates must not assert one ordering.
- **Concurrent deciding misses** (C-013): which of two concurrently settling misses names the
  termination is unspecified; only that it is one of them.
- **Acceptance order vs. observation** (C-010): "acceptance order" of `winnerIndices()` is
  defined internally; a caller cannot observe it except through the list itself. Assertions
  should rely on set membership and size, not order, unless the scenario forces an order.
- **Cancelled-race prefix** (C-014): a success that settled after the external stop committed
  but before cancellation reached it may or may not appear in `winnerIndices()`; the contract
  only promises the list is frozen at return.
- **Nested scope inline timing** (C-023): the contract does not say whether a nested element
  that ignores the interrupt but checks a checkpoint reads `CANCELLED_BY_PARENT_SCOPE`; it says
  only that unfinished nested work does.

## Written back after verification

- **G-6 Rejection throwable** (C-013, from CONTRACT-TDD-010): the frozen contract said only
  "`SUBMISSION_REJECTED` for a rejection". The implementation records a `SubmissionException`
  whose cause is the executor's `RejectedExecutionException`, which the user guide (Execute a
  batch) documents for every batch. The race contract (`design/batch-race.md`) should say the
  deciding rejection keeps that shape. Classification: missing contract detail, not a defect.
- **G-7 Double enforcement of inherited timeouts** (C-002, from CONTRACT-TDD-003): an orphan
  `inheritTimeout` is rejected both by `requireDeadlineSource` and at admission, so disabling one
  check leaves the observable behavior unchanged. No contract change needed; noted so mutation
  results on either site are read together.
- **G-8 Late deadline after return** (C-024, from CONTRACT-TDD-017): at the public API, a
  deadline that expires after `raceK` returned cannot change the frozen result, so C-024 is
  implied by C-015 there. Its non-trivial part (a deadline racing the decision) is observable only
  below the public API and is covered by `BatchRaceFreezeOrderTest`.
