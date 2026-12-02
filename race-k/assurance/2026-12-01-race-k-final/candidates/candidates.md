# `Par.raceK` contract-test candidates

These candidates are derived only from `contract.md` and the sanitized public Javadoc. They use the public API and are intended to run against a real implementation. In this isolated fixture, only test compilation is expected because the API bodies are stubs.

## CONTRACT-TDD-001: reject invalid race shapes before side effects

- **Test method:** `contractTdd001_rejectsInvalidRaceShapeBeforeExecutionOrSubscription`
- **Contract IDs:** C-001
- **Preconditions:** An open runtime has one `Par` backed by a real fixed thread pool. The mapping function increments a counter. Each invalid invocation has its own incomplete `TrackingFuture` as `cancelOn` source.
- **Operation sequence:** Invoke `raceK` separately with null elements, empty elements, `k == 0`, `k > elements.size()`, and `JoinPolicy.AWAIT_ALL`.
- **Observation points:** The thrown exception type, mapping-function call count, and public `ListenableFuture.addListener` registration count on each test source.
- **Assertions:** Every invocation throws `IllegalArgumentException`; the function is never called; no cancellation-source listener is registered.
- **Uncertainty notes:** The candidate gives each invocation exactly one relevant invalid condition. It does not assert validation order when several arguments are invalid together.

## CONTRACT-TDD-002: reject null collaborators and null inputs before execution

- **Test method:** `contractTdd002_rejectsNullCollaboratorsAndElementsBeforeExecution`
- **Contract IDs:** C-001
- **Preconditions:** An open runtime and real executor exist. A counting function and independently instrumented cancellation sources are available.
- **Operation sequence:** Invoke `raceK` separately with a null function, an input collection containing a null element, and null options.
- **Observation points:** The exception type, function call count, and listener registrations where a `cancelOn` source can be supplied.
- **Assertions:** Every invocation throws `NullPointerException`; the mapping function never runs; the null-function and null-element cases do not subscribe to their cancellation sources.
- **Uncertainty notes:** The invalid conditions are isolated, so the candidate does not choose an order among simultaneous validation failures. The null-options case cannot carry a cancellation source and therefore observes only exception type and non-execution.

## CONTRACT-TDD-003: reject orphan inherited timeout

- **Test method:** `contractTdd003_rejectsInheritedTimeoutOutsideScopedTask`
- **Contract IDs:** C-002
- **Preconditions:** An open runtime exists, and the call is made directly from the test thread rather than from a scoped task.
- **Operation sequence:** Call `raceK` with `BatchOptions.inheritTimeout(...)` and a counting function.
- **Observation points:** The thrown exception and function call count.
- **Assertions:** `raceK` throws `IllegalArgumentException`, and no candidate function runs.
- **Uncertainty notes:** The candidate does not inspect internal admission state or diagnostics.

## CONTRACT-TDD-004: reject work after runtime shutdown

- **Test method:** `contractTdd004_rejectsRaceAfterRuntimeCloseWithoutExecution`
- **Contract IDs:** C-003
- **Preconditions:** Build a runtime, obtain its `Par`, and close the runtime before invoking `raceK`.
- **Operation sequence:** Call `raceK` with otherwise valid arguments and a counting function.
- **Observation points:** The thrown exception and function call count.
- **Assertions:** `raceK` throws `IllegalStateException`, and the function is never called.
- **Uncertainty notes:** The candidate does not infer whether shutdown has progressed beyond the public `close()` boundary.

## CONTRACT-TDD-005: allow `parallelism < k` while enforcing the window

- **Test method:** `contractTdd005_parallelismBelowKStillWinsWithoutExceedingWindow`
- **Contract IDs:** C-004, C-010
- **Preconditions:** Three successful candidates run on a four-thread executor with `k == 3` and requested parallelism `2`. The first two candidates rendezvous at a bounded `CyclicBarrier`.
- **Operation sequence:** Track current and maximum active candidate counts, let the first window complete, and allow the third candidate to refill the window.
- **Observation points:** Race termination, winner positions, winner/value alignment, and maximum concurrent function executions.
- **Assertions:** The race succeeds with three distinct winner positions; each winner points to a successful result with the aligned value; maximum concurrency is exactly two.
- **Uncertainty notes:** Acceptance order among concurrently completing candidates is not asserted.

## CONTRACT-TDD-006: tolerate a miss while enough successes remain

- **Test method:** `contractTdd006_toleratesReachableMissAndKeepsInputOrderedResults`
- **Contract IDs:** C-010, C-012, C-016
- **Preconditions:** `k == 2`, three inputs, parallelism `2`. One initial candidate is gated to fail only after the other initial candidate starts. That successful candidate waits until the third input is handed off after the miss.
- **Operation sequence:** The first candidate throws a known exception; the miss permits a refill; the two remaining candidates then return distinct values.
- **Observation points:** Scope termination, all three input-ordered result slots, retained failure identity, winner positions, winner values, and winner/result alignment.
- **Assertions:** The race succeeds; results are `[FAILED, SUCCESS, SUCCESS]` in input order; the failed slot retains the exact throwable; winner positions are exactly `{1, 2}` and align with `"one"` and `"two"`.
- **Uncertainty notes:** The relative acceptance order of the two successful candidates is intentionally not asserted.

## CONTRACT-TDD-007: count positions, repeated inputs, and null successes

- **Test method:** `contractTdd007_countsRepeatedPositionsAndSuccessfulNullsIndependently`
- **Contract IDs:** C-010, C-011
- **Preconditions:** Three equal input values run with `k == 3`; every function invocation returns null successfully.
- **Operation sequence:** Execute all three positions and count mapping-function calls.
- **Observation points:** Call count, scope termination, winner positions, winner values, every candidate result, and winner/result alignment.
- **Assertions:** All three positions run and succeed; the three winner indices are distinct and cover all input positions; all three winner values are null.
- **Uncertainty notes:** No winner acceptance order is required because all values are equal and the contract does not prescribe concurrent completion order.

## CONTRACT-TDD-008: stop an unwinnable race on the deciding miss

- **Test method:** `contractTdd008_decidingFailureEndsUnwinnableRaceAndInterruptsLoser`
- **Contract IDs:** C-013, C-021
- **Preconditions:** `k == 2`, three candidates, and parallelism `2`. Latches force the first failure to be processed before a third candidate is refilled, then allow the second known failure while that third candidate is running.
- **Operation sequence:** Candidate 0 throws the first miss; candidate 2 starts and blocks; candidate 1 throws the deciding miss; the race cancels candidate 2 with interruption.
- **Observation points:** Scope failure payload, `winnerValuesOrThrow`, all candidate terminations, cancellation reason of the running loser, and interruption signal.
- **Assertions:** The scope fails with the deciding throwable by identity; `winnerValuesOrThrow` throws that same unchecked throwable; the running loser is interrupted and reads `CANCELLED` with `ABORTED_BY_FAIL_FAST`.
- **Uncertainty notes:** C-013 leaves concurrent deciding-miss identity unspecified. The gates avoid concurrent misses and make candidate 1 unambiguously deciding.

## CONTRACT-TDD-009: wrap a checked deciding failure

- **Test method:** `contractTdd009_wrapsCheckedDecidingFailureInCompletionException`
- **Contract IDs:** C-013
- **Preconditions:** A single candidate uses a test-only generic throw helper to throw one known checked exception through the `Function` signature.
- **Operation sequence:** Run `raceK(1, ...)`, inspect the failed scope, then call `winnerValuesOrThrow`.
- **Observation points:** Scope failure identity and the exception produced by the aggregate accessor.
- **Assertions:** The scope records the exact checked throwable; `winnerValuesOrThrow` throws `CompletionException` whose cause is that same object.
- **Uncertainty notes:** The candidate makes no assertion about exception messages or stack-trace shape.

## CONTRACT-TDD-010: classify executor submission rejection

- **Test method:** `contractTdd010_classifiesDecidingSubmissionRejection`
- **Contract IDs:** C-013
- **Preconditions:** Build the runtime while its registered real executor is open, then shut down that borrowed executor before calling `raceK` for one input.
- **Operation sequence:** Attempt the single candidate handoff and inspect the returned failed race.
- **Observation points:** Function call count, scope failure category and throwable, candidate failure category, and `winnerValuesOrThrow`.
- **Assertions:** User code does not run; both scope and candidate expose `SUBMISSION_REJECTED`; the throwable is a `RejectedExecutionException`; the aggregate accessor rethrows that same unchecked object.
- **Uncertainty notes:** The executor owns the rejection object's message and concrete implementation details, so neither is asserted.

## CONTRACT-TDD-011: stop through `cancelOn`

- **Test method:** `contractTdd011_cancelOnStopsRaceWithCallerAttribution`
- **Contract IDs:** C-014
- **Preconditions:** Two candidates start on real threads and block on a bounded latch. `raceK` runs on a separate caller thread with an incomplete `SettableFuture` as `cancelOn` source.
- **Operation sequence:** Wait until both candidates start, complete the caller-owned source, and retrieve the race result with a bounded `Future.get`.
- **Observation points:** Candidate interruption, scope termination and cancellation kind, accepted winner positions, and `winnerValuesOrThrow`.
- **Assertions:** Both running candidates are interrupted; the race is `CANCELLED` with `CANCELLED_BY_CALLER`; no success was accepted; the aggregate accessor throws `CancellationException`.
- **Uncertainty notes:** The diagnostic source string is not specified and is not asserted.

## CONTRACT-TDD-012: stop at the batch deadline

- **Test method:** `contractTdd012_deadlineStopsRaceWithDeadlineAttribution`
- **Contract IDs:** C-014
- **Preconditions:** Two real-thread candidates block longer than a one-second explicit race timeout, with enough cleanup grace to observe their exits.
- **Operation sequence:** Start both candidates, let the framework deadline fire, and have each candidate record interruption.
- **Observation points:** Start and interruption latches, scope termination and cancellation kind, winner positions, and aggregate accessor behavior.
- **Assertions:** Both candidates started and were interrupted; the race is `CANCELLED` with `DEADLINE_EXCEEDED`; no winners are recorded; `winnerValuesOrThrow` throws `CancellationException`.
- **Uncertainty notes:** The candidate asserts the stable reason kind, not deadline diagnostic text or exact nanosecond timing.

## CONTRACT-TDD-013: propagate an enclosing scope stop to a nested race

- **Test method:** `contractTdd013_enclosingScopeCancellationStopsNestedRace`
- **Contract IDs:** C-014
- **Preconditions:** An outer `map` task calls a nested `raceK` that inherits the outer deadline. The outer batch has a caller-owned `cancelOn` source. Both inner candidates are running and blocked.
- **Operation sequence:** Run the outer batch on a separate caller thread, wait for the nested candidates, complete the outer source, and retain the nested race result from the outer task as it unwinds.
- **Observation points:** Outer and nested scope terminations plus nested aggregate accessor behavior.
- **Assertions:** The outer scope reads `CANCELLED_BY_CALLER`; the nested race reads `CANCELLED_BY_PARENT_SCOPE`; nested `winnerValuesOrThrow` throws `CancellationException`.
- **Uncertainty notes:** Diagnostic source strings are not asserted. The candidate distinguishes scoped parent propagation from the caller thread's interrupt, which alone is not an external race stop.

## CONTRACT-TDD-014: freeze a win despite an interrupt-ignoring loser

- **Test method:** `contractTdd014_freezesWinWhileInterruptIgnoringLoserRemainsUnexited`
- **Contract IDs:** C-015, C-020, C-025
- **Preconditions:** Two candidates run concurrently. The winner waits until the loser is running. The loser records and ignores interruption until a test latch releases it. `closeGrace(Duration.ZERO)` prevents cleanup waiting.
- **Operation sequence:** Win with input 0; inspect the returned result while input 1 still executes; snapshot public outcome values; release the loser so it returns a late success; close the runtime and await quiescence.
- **Observation points:** Winner data, loser cancellation kind, `executionExitConfirmed`, `unexitedExecutions`, physical-exit latch, runtime quiescence, and repeated result reads.
- **Assertions:** The scope is successful with winner 0; the loser is terminally `QUORUM_REACHED`; execution exit is unconfirmed and the batch name has one unexited execution; after physical exit the closed runtime becomes quiescent; the termination, winner positions, result branch kinds, and loser reason remain unchanged.
- **Uncertainty notes:** The candidate does not require a final `TaskExitObservation` or object identity for repeated accessors. It compares the contractually meaningful public values.

## CONTRACT-TDD-015: forbid handoff after the winning decision

- **Test method:** `contractTdd015_doesNotHandoffCandidatesAfterWinningDecision`
- **Contract IDs:** C-020, C-022
- **Preconditions:** A real-thread executor wrapper accepts exactly one `execute` call and rejects every later handoff. The race uses `k == 1`, three inputs, and parallelism `1`.
- **Operation sequence:** The first candidate succeeds immediately and decides the race. Inspect executor handoff count and all candidate outcomes.
- **Observation points:** Scope termination, winner index, function invocation count, registered executor `execute` count, loser terminations, and loser failure payloads.
- **Assertions:** Exactly one handoff and one function call occur; the race succeeds with input 0; both never-started losers read `QUORUM_REACHED`, not `SUBMISSION_REJECTED`.
- **Uncertainty notes:** The test observes only calls made through the public `ExecutorService.execute` boundary. It does not assume an internal queue or refill implementation.

## CONTRACT-TDD-016: cancel a nested direct scope through its losing parent

- **Test method:** `contractTdd016_propagatesLoserCancellationIntoNestedDirectScope`
- **Contract IDs:** C-023
- **Preconditions:** One outer race candidate enters `Par.map` on a registered Guava direct executor. Its inline child blocks. The other outer candidate waits for that child to start and then wins.
- **Operation sequence:** Start both outer candidates, enter the direct nested batch on the losing candidate's thread, win from the sibling, and observe interruption and nested convergence.
- **Observation points:** Outer winner and loser attribution, direct child interruption, nested batch scope termination, and nested child result.
- **Assertions:** The outer race succeeds through input 1; the outer loser reads `QUORUM_REACHED`; both the nested batch and its unfinished child read `CANCELLED_BY_PARENT_SCOPE`.
- **Uncertainty notes:** No diagnostic source string or thread name is asserted. Direct execution is used only to exercise the explicitly contracted inline propagation case.

## CONTRACT-TDD-017: ignore a deadline that arrives after a win

- **Test method:** `contractTdd017_lateDeadlineCannotReplaceWinOrLoserAttribution`
- **Contract IDs:** C-024
- **Preconditions:** A two-second race has one prompt winner and one loser that records but ignores the quorum interruption. Cleanup grace is zero so the result returns while the loser remains active.
- **Operation sequence:** Obtain the successful result, then use a scheduled latch to wait more than the full configured timeout after return while the loser is still running. Inspect the frozen result and finally release the loser.
- **Observation points:** Pre-deadline quorum interruption, elapsed-time gate, scope termination, winner index, and loser cancellation reason.
- **Assertions:** After the original deadline is certainly past, the scope remains `SUCCESS`, winner 0 remains selected, and the loser remains attributed to `QUORUM_REACHED` rather than `DEADLINE_EXCEEDED`.
- **Uncertainty notes:** The scheduled gate establishes only that the deadline is late; the candidate does not assert timer callback order or exact firing time.

## CONTRACT-TDD-018: keep cancellation within the won race boundary

- **Test method:** `contractTdd018_winDoesNotCancelSourceEnclosingOrUnrelatedScopesOrExecutor`
- **Contract IDs:** C-026
- **Preconditions:** One runtime has separate registered executors for an inner race, its enclosing map, and an unrelated map. The unrelated scope is already running and blocked. The inner race has a pending caller-owned `cancelOn` source.
- **Operation sequence:** Start the unrelated scope; run the inner race from the enclosing map; let one inner candidate win and cancel only its loser; then submit a probe batch through the same race `Par`; finally release the unrelated scope.
- **Observation points:** Enclosing scope outcome, inner race outcome, cancellation-source state, unrelated call completion and interruption state, probe outcome, and final unrelated outcome.
- **Assertions:** The inner race and enclosing map both succeed; the source remains incomplete and uncancelled; the unrelated scope remains running without interruption and later succeeds; the registered race executor accepts and completes new work.
- **Uncertainty notes:** The candidate does not infer executor ownership from thread state. Continued successful submission is the public behavioral observation that the borrowed executor was not cancelled or shut down by the win.

## CONTRACT-TDD-019: record a nested same-pool race as a wait-graph self-loop

- **Test method:** `contractTdd019_nestedRaceRecordsSelfLoopWaitGraphAdmission`
- **Contract IDs:** C-030
- **Preconditions:** One `Par` is registered on a two-thread fixed pool. An outer `map` task synchronously invokes `raceK` on the same `Par`, leaving a worker available so the candidate completes rather than deadlocking.
- **Operation sequence:** Run the nested race with an inherited timeout, verify both scopes succeed, and read `ParRuntime.executorWaitReport()`.
- **Observation points:** Outer and nested outcomes plus cyclic component members and concrete cycle nodes.
- **Assertions:** The report contains a cyclic component whose member set includes the registered `ParId` node and whose concrete cycle is the one-node self-loop.
- **Uncertainty notes:** The candidate does not assert JUL warning emission, diagnostic rendering, or whether the structural risk would deadlock under a different worker load.

## CONTRACT-TDD-020: expose quorum vocabulary

- **Test method:** `contractTdd020_exposesQuorumReachedVocabularyAndSource`
- **Contract IDs:** C-032
- **Preconditions:** A runtime and executor are created for uniform fixture cleanup; no race execution is required.
- **Operation sequence:** Call `CancellationReason.quorumReached("candidate-race")`.
- **Observation points:** The reason's public `kind()` and `source()` accessors.
- **Assertions:** The kind is `QUORUM_REACHED`, and the source is exactly the supplied string.
- **Uncertainty notes:** No diagnostic `toString()` format or equality semantics are assumed.
