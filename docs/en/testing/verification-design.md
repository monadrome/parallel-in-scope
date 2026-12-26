# How Parallel in Scope checks its concurrency guarantees

Imagine a price lookup that times out. A moment later, an unrelated inventory lookup on the same worker
thread fails with an interrupt. Your dashboard shows the expected timeout for the first
request. A test that checked only that result would pass. The second customer could still see an
empty cart.

This is the kind of failure to look for when evaluating a concurrency library. **What
happens to the next request after this one fails?** The answer depends on what the library
guarantees, whether its tests can detect a violation, and what your executor and clients do
under load. The strongest evidence here is that the tests catch specific mistakes in how
the library hands work from one task to the next. Your application still owns the
decision to retry a request that might have taken effect.

These examples follow the [development guide](../user-guide.md). Compare the
guide and [release notes][changes] for the version you intend to deploy with the
evidence you inspect. A test added on the development branch says little about an older binary until
you run it against the corresponding code.

[![Verification design. Project instructions and contracts guide static checks and behavior tests. Safety and liveness sit at the center, supported by performance experiments, fault analysis and review.](verification-map.svg)](verification-map.svg)

*Read from the center out. Safety asks what must never happen. Liveness asks what must
eventually happen, and under which assumptions. The surrounding checks answer different
parts of these questions. The areas have no quantitative meaning.*

## One timeout, three different events

Suppose a batch element runs on a worker shared by many requests. Keep three events
separate when you read a trace.

| Event | What you know | What you still need to find out |
| --- | --- | --- |
| The result settles as cancelled | The caller has an outcome for this element. | Is the client call still running? |
| The execution exits | The task body has stopped running. | Has the library finished dealing with an interrupt already in flight? |
| The worker moves on | The next task can run on that thread. | Did the client or a remote service continue work elsewhere? |

There is no universal ordering between result settlement and execution exit. In
particular, cancellation can settle a result while the body is still running.
A batch’s `runAll()` attempts bounded cleanup. Its frozen `unexitedExecutions()` count tells you how
many direct executions still lacked confirmed exit at that point. The count cannot tell
you whether a remote write committed. A retryable operation still needs an application
strategy for duplicate effects.

### Safety when an interrupt arrives late

Imagine that the canceller has identified the thread running task A. It pauses just
before delivering the interrupt. A finishes normally in the meantime. A very plausible
cleanup routine would clear the thread's interrupt flag and start B. There is no flag
to clear yet. The next interrupt the thread sees is A's, delivered while B is running.

The library records that delivery is in progress **before** the canceller looks up the
worker. The exiting task withdraws the worker from that lookup and waits for registered
delivery to finish before handing the thread back. If the canceller already found the
worker, exit accounts for that delivery. If withdrawal wins, the canceller cannot find
that worker through A. Merely checking the flag again would leave another interval
between the check and the handoff.

The [worker handoff test][handoff] makes the bad timing repeatable.

1. A enters its body. A separate thread requests cancellation. The test holds the call
   to `interrupt()` just before it would deliver the signal.
2. The test lets A finish and observes cleanup. It checks that the worker has not
   entered B during a bounded wait while delivery is still held.
3. It releases the interrupt, verifies that B starts, and checks that B did not receive
   the interrupt.

Now remove the exit wait in a temporary checkout. The assertion about **early entry
into B** fails. This is a more useful observation than waiting for B to report an
exception. B might finish before the signal arrives or never call an interruptible
operation. Starting B during the delivery window already exposes the next caller.

### Liveness when the interrupt fails

The fix introduces a second risk. A worker waiting for delivery can get stuck if the
canceller never announces completion. What happens if a custom thread throws from
`interrupt()`? A normal return and a thrown exception must both release the waiter.
The canceller clears the pending flag in `finally`.

A [second test in the same class][handoff] makes `interrupt()` throw. It verifies the
failure, lets the task body return and waits up to five seconds for the worker to exit.
Moving the reset outside `finally` leaves the worker alive at the assertion. The five
seconds bound the experiment. Your service needs its own latency budget.

These tests pull in opposite directions. Removing the wait looks attractive if you
only care about progress. Waiting forever looks safe if you only check for early
handoff. Each test rules out a broken solution that could satisfy the other. Neither
can force a custom `interrupt()` implementation that never returns to make progress.

Read the [interrupt protocol][protocol] for the ordering argument and
[cooperative cancellation](../reference/cooperative-cancellation.md) for the behavior
you can rely on in your code.

## When the author and the test agree on the wrong answer

An AI assistant given both the implementation and a request to test it can infer
the intended behavior from the code it just wrote. If it equates cancellation with
exit, it may write a test that waits for cancellation and then stops observing the
worker. The test can be tidy, deterministic and completely insensitive to the failure
above. Adding more examples of cancellation would preserve that blind spot.

The project separates three decisions that are easy to conflate.

**Which promise changed?** [Project instructions][instructions] route work by the effect
of a change. Removing a single wait affects every caller that reuses the thread.
That calls for analysis of possible event orders, race checks and adversarial review.
Correcting a typo can take a lighter path. Local agent skills organize this work.
Whether a required assertion actually ran is a separate, observable fact.

**What would a caller expect?** For behavior changes and changes to shared concurrency
mechanisms, a fresh test author gets the frozen contract and public API. The
[contract-derived tests][assurance] run against the real implementation. The author
can independently ask what the next caller should observe. A public test may have no
way to pause a thread inside a private handoff. A focused internal test can force that
window. Both perspectives matter. Both can miss a requirement that nobody wrote down.

**Can the patch weaken its own checks?** Selected regressions live in a separate suite.
The implementation agent sees pass or fail for checks that could expose those tests.
CI checks metadata and execution evidence as well as running the suite. This makes
it harder to optimize a fix for one visible example or to mistake an empty run for
success. Hidden tests still cover a finite set of cases. They cannot certify an
unwritten requirement either.

## Which failures would the tests notice?

[![A chord diagram connects six areas of the library to the tests or reasoning cited for their race claims. A single test class can exercise several code areas.](race-claims.svg)](race-claims.svg)

*The [race registry][registry] as examined on December 19, 2026. The left side groups
claims by primary code area. The right side groups their evidence. Each colored strand
joins a claim to one distinct test class or to the code argument. Numbers count distinct
claims in that group. The groups are for reading this figure.*

There are **46 claims** in this snapshot. Of these, 44 prescribe a deliberate fault
called a mutation, one cites an existing test, and one records a code argument.
Twenty distinct test classes appear. One claim cites three classes and two cite two
each, so the diagram has 50 strands. These are counts of selected claims and their
connections. They do not estimate the fraction of all possible races covered.

Follow the strands into *Join policy*. A decision about whether to wait for every
member involves cancellation tokens, groups and batch operations. A test of the
token alone can pass while a combine step still runs after a member failed. The
[tests for waiting for all members][join] also check the caller-visible decision to
run or skip the combine. The shared destination in the figure points to a useful
question for any refactor. Which other callers depend on the line being changed?

### Different experiments answer different questions

| Method | What it can reveal | What can escape |
| --- | --- | --- |
| Repeated races on real threads | A failure that occurs on this runtime under one of the sampled schedules. | A rare window the scheduler never opens. |
| Latches and shared fixtures | The result when a particular participant is held at a known boundary. | An interval between operations with no controllable pause. |
| Lincheck | A failing schedule under a chosen memory model, with a trace to inspect. | Behaviors outside the model and the operations explored. |
| Reverse verification | Whether a regression test fails when just the fix is undone. | Nearby mistakes that undoing this fix never exercises. |
| Named race mutations | Whether the cited test reacts to a particular change in ordering or visibility. | Other edits and other schedules. A failure still needs attribution. |
| PIT mutation testing | Weak or missing assertions across a wider set of affected classes and callers. | Changes the mutators never generate, including some multi-step protocol errors. |

Consider a cancellation registration racing with a decision to cancel. One side
publishes a link and reads the state. The other commits the state and reads the
link. If both miss each other's update, the link can outlive the decision that
should have disconnected it. Removing `volatile` from the link can leave the test
green under sequential consistency. [Lincheck's relaxed Java model][lincheck] can
expose the stale reads. More runs under the first model cannot add an execution its
rules exclude.

The reverse limitation matters too. The relaxed search used here cannot model the
timed wakeup needed by the worker's exit wait. It can report a deadlock for the intact
implementation. The handoff tests use real threads. Model choice is part of the
evidence, just as much as the assertion.

### A test can run the right lines at the wrong time

The library captures thread-local context for a scoped call. Suppose an AI assistant
suggests clearing the captured reference in a `finally` block. That generally sounds
like good resource hygiene. Call the wrapper once and then try it again. The first
call succeeds and the second fails, exactly as expected. A line coverage report can
look excellent.

Now pause the first call **inside the context replay hook**. The deferred clear leaves
the snapshot available to a second call while the first is still in progress. Both
can enter the hook. The implementation takes the snapshot and empties its slot in
one atomic operation before replay begins. The [overlapping-call test][replay]
attempts the second call during the pause and again after completion. It also counts
replays. Moving the clear back to the end makes the overlapping call succeed when
it should have been rejected.

This test protects a one-use internal wrapper. It cannot tell you whether the tenant
identifier you chose to propagate was the right one for the next request.

### A passing job can still contain an open question

The [race checker][race] changes code in disposable checkouts. A result of
`PROVEN` means a cited test failed after the edit. Inspect the assertion in the
log. A different test failure could produce the same label. A mutation timeout
needs a separate investigation into where progress stopped. A compile error gives
no information about test sensitivity.

A mutation that leaves all cited tests passing is `UNPROVEN`. CI records it and
can stay green. A broken harness fails the step. When a change touches
a guarantee you depend on, inspect the race artifact for that run and the relevant
claim. The summary alone loses that distinction.

The sliding window shows how a code argument can become a repeatable check.
With two elements, cancellation can move the cursor to 2 after the refill loop
checks the range. The next increment returns 2, which is already past the end.
The [debugger experiment][probe] forced that ordering. The registry now runs
a test that cancels immediately before the increment and records every attempted
list access. Weakening the guard from `>=` to `>` makes the test catch the read
at index 2 even if the completion listener catches the exception.

[PIT][pit] asks maintainers to explain surviving mutations and uncovered sites.
An unchanged result can mean that the test missed a fault. It can also mean that no
supported caller can observe the difference. A maintainer claiming equivalence has
to trace the callers, including error paths. A future caller that starts using a
previously ignored return value can invalidate yesterday's argument.

### Reproduce one result

On a development checkout with the build JDK (25), Maven, Python 3 and Git, run
the intact test first. Then ask the race checker to remove the wait. Run these
commands from the repository root on a clean checkout. The checker uses committed
`HEAD` for its temporary tree.

```bash
mvn -pl core test '-Dtest=ExecutionPhaseHintFutureTest#cancellationDeliveryCannotReachTheNextTask'
python3 scripts/check-race-claims.py --id runner-exit-waits-for-interrupt-delivery
```

Look for one passing test in the first run. In the second, open
`target/race-claims/runner-exit-waits-for-interrupt-delivery.log` and find the
assertion that the worker must not start another task while delivery is pending.
If you only see a build failure, you have learned nothing about the handoff.
The checker retains previous results for other claims. Check the entry's source
revision and registry fingerprint in `target/race-claims/results.json` before
comparing runs.

## Checks that protect the tests and the artifact

An AI-generated patch can make a failing build green by weakening an assertion,
removing a test or changing which tests run. The [pull request integrity check][integrity]
compares the proposed tree with its base. It checks for deleted tests, new
suppressions, fewer assertions and some trivial assertions. It also checks owner
coverage for protected infrastructure. Enforcing required checks and owner review
depends on repository settings outside the source tree.

Replacing “the original failure object reached the caller” with “some failure
exists” keeps the assertion count unchanged. A reviewer still needs to ask which
wrong output the new assertion allows. This matters when your retry policy treats a
user failure differently from cancellation.

Other checks follow the code out of the repository.

- **Compilation.** Error Prone and NullAway catch mistakes such as assuming a
  nullable value is always present. They cannot tell whether your fallback value
  preserves the distinction between failure and a successful null. See
  [nullability](../user-guide.md#nullability).
- **Compatibility.** A patch can update every in-tree call and still break an
  external caller. CI checks Java declarations and examples, compares the public
  API with the merge base on pull requests, and verifies Java 8 bytecode from the
  JDK 25 build. A compatible signature can still have different behavior.
- **Runtime.** [CI][ci] runs a public API consumer and the demo on Java 8, 11, 17,
  21 and 25. That exercises real calls on those runtimes. Your dependency versions,
  proxies, agents and class loaders can differ. Run a representative path using
  your packaged application.
- **Performance.** A shorter implementation can allocate more or behave differently
  under contention. The [JMH benchmarks][bench] separate workloads such as context
  capture and batch execution. CI runs them briefly to catch broken setups and
  ignores the scores. For a latency decision, compare equivalent workloads with
  warmup and separate JVMs, then measure your own request mix under saturation.

## What independent review contributes <a id="review-case"></a>

A reviewer can ask what a test forgot to observe. A reviewer can also be wrong.
In a [historical AI review](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/zh/case-studies/ai-concurrency-review-false-positive.md),
a plausible warning depended on treating a cancelled Guava future like an ordinary
failed future. Following the actual state transitions changed the diagnosis. When
several models repeat the same explanation, one controlled counterexample is more
useful than another vote.

The historical test used three settable futures. It failed one, then checked the fail-fast state and verified cancellation of both the sibling and the submission signal. Those assertions resolved the dispute about propagation. Proving that a worker released its connection would require a separate observation inside its `finally` block.

The project requires independent review and adds adversarial review for higher-risk
changes. In a [historical sample][ledger] of 127 selected deliveries, 63 recorded
adversarial review and 62 had usable finding counts. Reviewers confirmed at least
one group of related findings in 36. **Nine of those 36 had no recorded local
check failure.** That is a reason to keep asking what a clean run missed. Findings
included documentation drift, and the sample cannot establish a defect rate,
review cost or the number of production incidents prevented.

The suggestion to spend 70% of AI coding effort on verification is useful as a
budget question. This repository lacks consistent time records to measure that
share. For the handoff change, the costly work is finding a way to pause delivery,
designing the opposite failure case and proving that both tests notice the
corresponding mistakes. Once those experiments exist, another developer can repeat
them without reconstructing the argument from scratch.

## What to verify before adopting the library

Start with one real request, your production executor configuration and a controllable
downstream client. Give each test a time limit and a way to release blocked work
even if an assertion fails. These are the observations that would change an
adoption decision.

| Experiment | Observe before relying on the result |
| --- | --- |
| Hold a client call past its deadline, then let it finish. | Check the timeout result, the exit information at return, and any later side effects separately. Decide when a retry is safe. |
| Fail one member while a sibling is blocked. | Check the original cause, whether the sibling should be cancelled under your join policy, and whether a combine callback ran. |
| Reuse one worker for requests with different trace or tenant values. | Check the second request's interrupt state and context, including after the first request fails. Verify restoration on the worker as well as propagation into the task. |
| Saturate the actual pool and trigger rejection. | Verify that accepted work runs exactly once and rejected work becomes observable. A wrapper can hide a discard policy. An inline handler can move work onto the submitting thread. |
| Run nested calls with the smallest pool you deploy. | Check that children can run while parents wait. A dependency cycle warrants investigation. The report cannot decide how much capacity is available. |

The [testing guide](testing-your-code.md) shows how to control timeouts and check
results. Review [executor registration](../reference/diagnostics.md#executor-registration),
[diagnostics](../reference/diagnostics.md) and
[client aborts](../reference/cooperative-cancellation.md#on-cancellation) before
putting retries or blocking I/O behind a deadline.

Return to the empty cart. A handoff test gives you a reason to trust that A's
interrupt stays with A. A client test tells you whether A actually stopped. A
business-level test tells you whether repeating A is safe. You need all three
answers if your application relies on all three promises.

[handoff]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/test/java/io/github/monadrome/parallelinscope/ExecutionPhaseHintFutureTest.java
[protocol]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/design/interruption-contract.md#cancel-interrupt-delivery
[instructions]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/AGENTS.md
[assurance]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/contributing/delivery.md#contract-derived-verification
[registry]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/verification/race-claims/claims.json
[join]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/test/java/io/github/monadrome/parallelinscope/AwaitAllJoinPolicyTest.java
[lincheck]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/verification/lincheck.md
[race]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/verification/race-claims/README.md
[probe]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/verification/pit-audit/2026-12-12-task-context.md
[pit]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/verification/pit.md
[integrity]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/verification/verification-integrity.md
[ci]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/.github/workflows/ci.yml
[bench]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/verification/benchmarks/README.md
[ledger]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/verification/delivery-ledger.md
[replay]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/core/src/test/java/io/github/monadrome/parallelinscope/TaskSubmissionsTest.java
[changes]: https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/CHANGELOG.md
