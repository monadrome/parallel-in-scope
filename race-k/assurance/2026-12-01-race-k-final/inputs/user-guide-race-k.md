### Take the first k successes {#race-k}

When several elements are interchangeable, such as replicas of the same record, and you need
`k` replies rather than all of them, use `Par.raceK`. The race stops as soon as `k` elements have
succeeded and cancels the rest, interrupting any that are running:

```java
BatchRaceResult<Reply> race = replicaPar.raceK(
        2, replicas, this::readReplica,
        BatchOptions.timeout("read", Duration.ofMillis(200)));
List<Reply> replies = race.winnerValuesOrThrow();   // exactly two, in acceptance order
```

A failed, rejected, or cancelled element is a miss. The race keeps going while `k` successes
are still reachable. The miss that makes them unreachable ends the race with that miss's own
failure or cancellation, without waiting for the elements still running. The deadline, `cancelOn`,
and an enclosing scope's cancellation stop the race as `CANCELLED`, as for `map`. On a win,
`termination()` is `SUCCESS` and the cancelled elements read `QUORUM_REACHED`. `winnerIndices()`
names the winning input positions, and `results()` keeps every element's own outcome in input
order. An element that finished before the cancellation reached it keeps its result, so read the
winners from `winnerIndices()`, not by filtering successes.

`k` counts positions, and a `null` return counts as a success. `parallelism` limits how many
elements run at once, not how many win, and `JoinPolicy.AWAIT_ALL` is rejected because the race
decides when the batch ends. All elements are admitted through the window at once: if your
client already hedges requests with its own timing, keep that in the client. As with `map`, every
result is terminal on return. Check `executionExitConfirmed()` before releasing resources shared
with an element that may ignore interruption.

### Combine a batch into one result {#batch-combine}
