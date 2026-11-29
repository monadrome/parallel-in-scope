# Generation notes

## Assumptions where the contract or API was silent

- `GroupStart` drafts are thread-confined to the thread that created them. For direct member
  cancellation the draft is therefore created and `runAll()` is called on the same worker thread,
  while the test thread cancels the adopted `SettableFuture` source. A member-start latch proves
  the source was admitted before the cancellation.
- Blocking members and batch elements use `Checkpoints.checkAwait(latch)` so that a cancellation or
  deadline interrupt is acknowledged as a cancellation rather than reported as a user failure.
- For the "returns well before the deadline" observations a 10-second absence window is used
  against a 30-second deadline; no candidate relies on sub-second wall-clock precision.
- The several-failures logging test attaches a handler to the root `java.util.logging` logger and
  filters by the candidate id, since the verifier runs all test classes in one JVM and unrelated
  tests may log through the same loggers.
- Every `ParRuntime` is closed with try-with-resources and every executor is shut down in a
  `finally` block. Blocking latches are released in `finally` blocks even when assertions fail.
- The executor wait-report warning that may be logged when nested calls run on the same registered
  executor is not part of the contract and is not asserted.
- `TaskGroupResult.terminalValueOrThrow()` is treated as throwing a recorded member failure as-is
  (unchecked), matching the `BatchCombinedResult.terminalValueOrThrow()` behavior described in the
  contract for the combine-skipped case.

## Contract ambiguities found

- C-7's "a recorded failure outranks every cancellation" lists deadline, cancelOn, and direct
  member cancellation, but a deadline or cancelOn would also cancel the still-unsettled failing
  member before it can fail. Only the direct-member-cancellation variant leaves the failing member
  runnable, so only that variant is exercised.
- C-7 notes that two failures in one `FAIL_FAST` batch cannot be forced deterministically through
  the public API; the settle-order candidates therefore use `AWAIT_ALL`, where both elements
  always run.
- The contract's "combiner runs exactly once" and "elements not yet submitted still run" are
  observed through user-code counters; these are treated as contract-observable behavior rather
  than library invocation counts.
- The logging contract does not specify the logger name or message format, so attribution is done
  by tagging the batch name and throwable messages with the candidate id and filtering captured
  records on that id.
