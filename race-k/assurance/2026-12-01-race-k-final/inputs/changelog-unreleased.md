## [Unreleased]

### Added

- Add `Par.raceK(k, elements, function, options)` and its frozen result `BatchRaceResult`: the
  first `k` successful elements win, and every unfinished element is cancelled with
  interruption. A won race's `termination()` is `SUCCESS`, and the cancelled elements read the new
  `CancellationReason.Kind.QUORUM_REACHED`. A failure, rejection, or cancellation is a miss. The
  miss that leaves fewer than `k` successes reachable ends the race with its own cause. The
  deadline, `cancelOn`, and enclosing-scope cancellation stop the race as for `map`.
  `winnerIndices()` lists the winners in acceptance order, and `winnerValuesOrThrow()` returns
  their values. Before, a caller signalled `cancelOn` from inside the `k`th element, which
  cancelled that winner too, and the batch then read `CANCELLED`.
  Exhaustive `switch` statements over `CancellationReason.Kind` need a `QUORUM_REACHED` case.

## [0.5.0] - 2026-11-30
