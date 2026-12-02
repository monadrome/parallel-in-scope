# Review context: feat/race-k, round 5 (test-only commit)

Range: a496ba15..ea580435. Implementer: claude-opus-5.5 (Claude). Do NOT read
verification/contract-tests/. Rounds 1-4 findings are settled and fixed; round 4 found none.

This commit only adds tests (BatchRaceKTest, BatchRaceFreezeOrderTest) and a PreparedStates
overload, to kill PIT survivors in Par.raceWhileOpen (trackAdmission, executor-wait recording)
and TaskBatch.finishRace (awaitElementsAndSubmission).

Attack surfaces: does each new assertion actually detect its target mutation; timing
dependence or flakiness (thread state polling, latches, runtime.close() inside a test whose
@AfterEach also closes); fixture correctness; whether the tests assert contract behavior rather
than implementation detail.
