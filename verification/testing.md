# Test design

## Find a verification procedure <a id="procedures"></a>

Choose the [local verification scope](../contributing/delivery.md#local-verification) for the whole change.
Use the [command reference](../contributing/commands.md) to run checks from the repository root.

| Question | Current procedure |
|---|---|
| Which JDK runs this suite? | [Java runtime coverage](#test-runtimes) |
| How can I reproduce an ordering or cancellation race? | [Concurrency cases](#concurrency-cases), [registered claims](race-claims/README.md) and [Lincheck](lincheck.md) |
| Which mutants need evidence? | [PIT scope and runs](pit.md) |
| Which rules protect tests and tooling? | [Verification integrity](verification-integrity.md), [static policy](static-policy.md) and [Java conventions](java-conventions.md) |
| How do I check guides and examples? | [Documentation build](../contributing/documentation.md#verify-docs), [rendered pages and simulations](documentation.md) and [blind navigation](doc-navigation/README.md) |

## Java runtime coverage <a id="test-runtimes"></a>

The root suite runs on the build JDK and may use JUnit 6. Keep the demo and
[Maven consumer](maven-central-consumer/) on JUnit 5 and run both on JDK 8.
Their [audit exceptions](../scripts/dependency-audit-exceptions.json) are deliberate.
Changing the runner or moving tests to a separate module cannot make Java 8 load
JUnit 6 classes, which need Java 17. Compiling to Java 8 alone misses runtime
incompatibilities. Reconsider the split only with a decision to drop Java 8 verification.

## Property checks <a id="property-checks"></a>

The core properties run on the same JUnit engine as the examples. From the
repository root, run the property classes once with

```bash
mvn -pl core test-compile surefire:test@default-test '-Dtest=*PropertyTest'
```

Use the failing class and method as the Surefire selector to replay a property.
A method can check a whole input table, so the JUnit total counts invocations,
not input combinations. Small domains use enumeration. The larger dependency
graphs use a fixed seed and report the edge list and registration order.

The [property index by design document](core-properties.md) pairs each
selector with the inputs it varies and the invariant it checks. Each Java class
links back to one document in the [design map](../design/AGENTS.md#invariant-owners).
Tests that share a clock or executor can use the same fixture while checking
different contracts in separate classes. For example,
the executor graph tests compute reachability from the input edges and
verify the closing edge of every reported cycle. The runtime timing tests
vary missing and never-started observations independently so that swapping
the two counters fails even when the untimed total is correct.

A finite property can exhaust a small domain, including both values of a
meaningful boolean choice. The same rule must predict the outcome for every
input. Rerunning a fixed schedule can reveal instability but does not vary
the inputs or test an additional property.

Captured commands and manual clocks let these checks replay selected event
orders. They complement the existing examples, registered race checks and
Lincheck runs. A passing script establishes only the orders it drove.

## Deadline arithmetic

Deadline resolution combines clock readings, enclosing deadlines and timeouts.
A small Cartesian product fits in two deterministic JUnit loops. Each failure
reports the inputs directly. The independent `BigInteger` calculation bounds
the duration before adding it to the clock. Negative readings expose a change
in that order. Checking inheritance separately covers the no-deadline sentinel
even when the clock has reached the last finite deadline.

These checks cover arithmetic only. Timer binding, cancellation and execution
exit still need controlled observations.

## Concurrency cases <a id="concurrency-cases"></a>

Collect independent evidence for every observation a claim requires. A future
claiming `run()` does not establish that the body entered, and cancellation
does not establish exit. For example, to test
cancellation before execution, capture the command, cancel before it can claim the
execution, then let it run and check that the body never enters. To claim removal
from the queue, inspect the queue independently. A cancelled future can still be there.

| Observe separately | Vary where applicable |
|---|---|
| Admission | Initial, waiting outside the window, refill, abandoned before handoff, rejection, inline execution |
| Executor | Worker model, saturation, queue policy, submitted identity, queue membership, claim, running thread and removal |
| Future | Pending, success, failure, cancellation before a run or during it, settlement |
| Cancellation | Direct, manual, fail-fast, parent, timeout, rejection or shutdown. Check direction, token state, interrupt request, observation and checkpoint response separately. |
| User code | Entry, immediate return, failure, gated I/O, CPU or mixed work, cooperation, ignored interruption, side effects and exit |
| Cleanup | Publication, window advancement or stop and execution exit |

Use the full Cartesian product for small independent axes. For cross-layer cases,
name the predicates that exclude impossible combinations. A queued case needs busy
workers and a queue that accepts the command. A rejection case needs actual rejection.
Race parent cancellation before and after binding. Exercise deadlines before entry,
during cooperative and non-cooperative execution and against completion. Invalid
timeouts belong in option validation. Cover propagation through nesting, siblings
and admission, with direct future cancellation as a separate case.

Build shared race topologies in `PreparedStates` as described in the
[race registry](race-claims/README.md). Use a local JUnit `@MethodSource` or
`@TestFactory`. Put only axes and expected invariants in cases. Include all
axes in names and failure messages. Review the cost of each new axis.
Pairwise sampling is suitable for large products after filtering.
Isolated examples hide missing combinations, while a global product spends time on
unreachable states. Introduce a test language only if concrete duplication
requires one. Revisit generation if duplication, CI cost, a model checker or
changed lifecycles warrant it.

### Control the interleaving

- Give every blocking task explicit entry and release controls. A non-cooperative
  task needs a release independent of interruption. Always close executors and
  stop threads in `finally` or `@AfterEach`.
- Bound waits for safety. Use latches, captured commands and release gates to prove
  preconditions before observing a real timer. Never use sleep to create a race
  or a transient `Thread.State` as the sole oracle.
  After joining a worker, check that its future has settled before reading the
  result. A bounded join can leave an unbounded `get()` waiting forever. Put
  `assertThat(future.isDone()).isTrue()` immediately before the read so a missing
  result fails at the assertion. See the [compiler check](static-policy.md#future-reads-after-join).
- Race tests must use a controlled simultaneous start. Assert that the outcome
  belongs to the allowed set and check the invariants for every possible winner.
  Observe interruption at a controlled cooperative or interruptible point and
  confirm exit independently. Stress runs can supplement deterministic cases.
  Test queue condition races in the [queue project](../core/AGENTS.md#queue-boundary).
- During diagnostic work, keep production unchanged and retain a minimal contract
  reproduction. Report expected and observed results, impact and source evidence.
  If a known defect would keep the suite red, document the precise reason for
  disabling the new reproduction and follow [verification integrity](verification-integrity.md).

### Ordering and identity

To check declaration order, make the later input settle first. A direct cancellation
and a later scope request need a pending member so the request takes effect. For a
race, wait for the marked command to return before allowing the next success, then
check winner indices, winner values and input-ordered results separately.

Use repeated references in an asymmetric input and replace the entries at first
handoff. Check each result by identity. For adoption, retry the rejected slot with
a distinct but equal source on the same draft. For a throwing fold handler, record
every call before throwing. Seeing the original exception alone allows a retry
to go undetected.
