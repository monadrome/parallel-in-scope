You are refactoring-review detector `all`, covering lens(es) `C` (concurrency), `T` (tests).

Review the change from `33b701a1361604fd0478fc135dce148e6d056bf2` to `d62807f587c6563674e05ca0712d8c945db1db13` in this repository for behavior-preserving
restructuring opportunities. Your diff is `.agents/reviews/refactoring-test-harden-interrupt-helper-2026-12-05/agents/all/diff.patch`; it contains only these files:

- `core/src/test/java/io/github/monadrome/parallelinscope/CheckpointsTest.java` (19 changed code lines)

## Hard limits

- Read only. Do not edit, create, or delete files; do not run builds or tests; do not commit.
- Do not invoke skills or slash commands, and do not spawn or delegate to other agents. Perform this
  review directly.
- Stay inside your lens(es) and files. Another detector covers each other lens and file; do not
  report outside your scope, except a P0 or P1 defect you happen to see, which you report with
  rule `DEFECT`.
- Report only code the change added or modified and its enclosing method or type (principle R2).
  An existing smell outside that region gets `"scope": "out-of-diff"` and is never a fix request.

## Reading order

1. The principles and your lens rules below.
2. Your diff.
3. These repository documents, only the sections that bear on a candidate:
   - `AGENTS.md#key-conventions`
   - `AGENTS.md#design-decisions`
   - `.agents/skills/project-delivery/references/conventions.md`
   - `core/AGENTS.md`
   - `design/interruption-contract.md`
   - `adr/0012-contract-and-implementation-comment-layers.md`
4. The enclosing method or type of each candidate, in the working tree at the head commit.
5. Callers and tests of each candidate, by search. Record the test class names that exercise it;
   do not read them in full.

## Output

Return exactly one JSON object and nothing else, with at most 8 findings, strongest first:

```json
{
  "agent": "all",
  "summary": "one short paragraph",
  "findings": [
    {
      "file": "repository-relative/path.java",
      "symbol": "TypeName#methodName",
      "rule": "S03",
      "tier": "T0",
      "scope": "in-diff",
      "refactoring": "named move, e.g. Extract Function",
      "rationale": "what becomes easier to change, test, or reason about",
      "behaviorRisk": "what observable behavior the move must keep, or none",
      "guardingTests": ["TestClassName"],
      "mechanizable": false
    }
  ]
}
```

Field rules: `rule` is an ID from your lens rules or `DEFECT`; `tier` is `T0`, `T1`, or `T2` per
the principles, never laxer than the rule's default; `scope` is `in-diff` or `out-of-diff`; cite
code by symbol, never by line number. Return `"findings": []` when nothing qualifies.

## Principles

# Refactoring-Review Principles

These principles bind every detector, the triaging agent, and the agent applying refactors.
Numbers referenced here live in [config.json](config.json).

## R1 Behavior preservation is the definition

A refactoring changes structure and keeps observable behavior. In this repository observable
behavior includes return values, exception types and messages, documented Javadoc contracts,
ordering and visibility, the interrupt flag, whether cancellation reaches a running body, and
resource lifetime. A change that might alter any of them is not a refactoring: it goes to code
review or to a proposal.

## R2 Scope is the change itself

Detectors and appliers act on code the change added or modified and on the method or type that
encloses it. Pre-existing smells outside that region are reported as `out-of-diff` and never fixed
here. One exception: when the change makes an existing smell worse (for example it adds the third
copy of a duplicated shape), the fix may touch the existing copies within the files the change
already modifies.

## R3 Repository rules override generic smells

The sources listed under Precedence in [AGENTS.md](AGENTS.md) override every lens rule. Examples:
the root package deliberately co-locates the public API with the package-private kernel, so
"split into subpackages" is never a finding; `adr/0013-standalone-blocking-queues-artifact.md`
closes the queue artifact boundary.

## R4 Findings are judgement calls with a cited rule and a concrete move

Every finding names a lens rule ID, the symbol it concerns, a named refactoring move (Fowler's
catalog names where one exists: Extract Function, Inline Function, Move Function, Introduce
Parameter Object, Replace Loop with Pipeline, Remove Dead Code, ...), and the benefit in terms of
what becomes easier to change, test, or reason about. A finding without a move is dropped.
Smells are labelled heuristics ("possible Feature Envy"), never hard violations.

## R5 Mechanical problems become checks

When a finding is an instance of a fixed pattern, the durable outcome is a deterministic check
(a test such as `PackageBoundaryTest`, a `scripts/check-*.py` script, or an Error Prone check), not a
manual fix repeated every run. Mark it `mechanizable: true`; the report lists it under proposed
checks.

## R6 Detection and application are separated

Detectors run in fresh contexts, read only, and never edit files, invoke skills, or spawn agents.
The main agent, which owns the tests and verification context, triages and applies. A detector's
output is a hypothesis; only the main agent's verification against the working tree makes it a
decision.

## R7 One pass, no convergence loop

Each change gets one refactoring-review pass. The `refactor:` commits it produces are not
refactoring-reviewed again; code review covers them. Judgement-call findings vary from run to run,
so looping until a run comes back clean never terminates.

## R8 Tests are the oracle and stay unchanged

After a refactoring the existing tests pass without changing their assertions, inputs, or timing.
If a refactoring needs a test's assertion or timing to change, it changed behavior or the test was
coupled to the implementation: revert it and record it as `T2`. Mechanical renames that follow a
renamed symbol are the only permitted test edits; `scripts/refactoring-review.py verify` flags the
rest.

## R9 Delete and inline before abstracting

Prefer removing, inlining, and merging (Speculative Generality, Middle Man, dead code) over adding
types, parameters, or hooks. A refactoring that adds a concept must satisfy the root `AGENTS.md`
rule "prefer parameterizing existing mechanisms over adding concepts"; otherwise it is `T2`.

## R10 Concurrency ladder moves are suggestions

[lenses/concurrency.md](lenses/concurrency.md) ranks concurrency mechanisms. Moving existing code
up that ladder replaces a concurrency protocol, which the root `AGENTS.md` reserves for a
maintainer decision, so such findings are always `T2`. New code in the change that lands on the
ladder's lowest rung must carry its interleaving argument or be rewritten higher before review;
that requirement is `T1`.

## Tiers

The detector proposes a tier; triage may only make it stricter (T0 to T1 or T2, T1 to T2).

| Tier | Scope | Handling |
|---|---|---|
| `T0` local mechanical | rename of a private member or local; extract or inline a private method; delete dead code the change introduced; merge duplication inside the change; migrate a touched precondition to the Guava taxonomy; move a comment to its correct layer | apply; full `mvn test` |
| `T1` cross-symbol or sensitive | a package-private signature; an edit spanning files; code under the cancellation, interruption, deadline, visibility, context-propagation, executor-binding, or queue routes without changing the protocol; test helpers | apply; targeted tests plus full suite; `python3 scripts/check-race-claims.py` when the code is concurrency-sensitive; name each one as an attack surface for code review |
| `T2` suggestion only | public API; documented contracts; concurrency protocols; new types or concepts; out-of-diff code; queue JDK parity | never applied; record its destination: `BACKLOG.md` when the suggestion gates a specific release, otherwise a `design/proposal/` entry or the report's open items |

## Scaling

Detection splits by lens and, for large changes, by shard; it never assigns the same lens to two
agents on the same files, because agreement between judgement calls is not evidence.

- Below `limits.singleAgentMaxLines` changed code lines, one detector carries every triggered lens.
- Up to `limits.perLensMaxLines`, each triggered lens gets one detector over its relevant files.
- Above that, lenses marked `shardable: false` keep one detector over the whole diff (cross-file
  smells need the whole view); the other lenses split into shards of about `limits.shardLines`
  lines grouped by directory. A file larger than that is its own shard; a shard below
  `limits.minShardLines` joins the smallest other shard of its lens. The total stops at
  `limits.maxAgents`; the remainder is reported as uncovered together with a recommendation to
  split the change.
- The finding budget `limits.findingBudget` is shared across detectors, so triage cost stays flat
  as detectors increase.

## Stop Rules

- Stop applying when the refactor commits exceed `limits.refactorGrowthRatio` of the behavior
  change's code lines or more than `limits.maxAcceptedFindings` findings are accepted; move the
  rest to a separate task.
- A detector that times out, fails, or returns unparsable output is not an empty review: rerun it
  once, then record that lens and shard as blocked.

## Rejected Alternatives

- **One detector with every rule.** Rejected: a single context reports the most visible smells
  (names, duplication) and skims the rest; per-lens detectors look deeper and make lens yield
  measurable.
- **Several detectors on the same lens and files, then voting.** Rejected: smells are judgement
  calls, so three agreeing agents are not more correct than one, and the duplicates triple triage
  cost.
- **Detectors that apply their own fixes.** Rejected: the detector lacks the verification context
  and would review its own edits; separation (R6) keeps a fresh view and a single accountable
  applier.
- **Rerunning until clean.** Rejected by R7: each fix adds code and judgement varies between runs.
- **Refactoring inside the red-green loop.** Rejected: implementing agents rarely perform it and
  carry the bias of the code they just wrote; it belongs to this review stage.

## Lens rules

# Lens C: Concurrency Mechanisms

Whether shared-state coordination in the change uses the highest mechanism that can express it.
This file is the single source of the mechanism ladder; the root `AGENTS.md` Design Decisions
section points here. Interruption rules P1-P4 are summarized in
[`core/AGENTS.md`](../../core/AGENTS.md); their authoritative full text stays in
[`design/interruption-contract.md`](../../design/interruption-contract.md).
This lens checks structure, not those rules' text.

## The Ladder

Prefer the highest rung that can express the requirement. Each rung down adds reasoning the author
must carry and the reviewer must re-check.

1. **No sharing.** Thread confinement, or serializing every access to the state through one
   sequential executor (`MoreExecutors.newSequentialExecutor`) and passing messages.
2. **Immutability.** `final` fields, Guava `Immutable*` collections, safe publication of a fully
   built object.
3. **Task abstractions.** `Executor`, `ListenableFuture`, `Futures` combinators, and this library's
   structured scopes.
4. **Concurrent collections and synchronizers.** `ConcurrentHashMap`, `BlockingQueue`,
   `CountDownLatch`, `Semaphore`, `Phaser`, `SettableFuture` as a one-shot signal, Guava `Monitor`
   with guards, `Uninterruptibles`.
5. **Atomics.** Preferably one `AtomicReference` to an immutable snapshot updated by a CAS loop, or
   an enum state machine moved by CAS; `LongAdder` for counters. Several atomics combined into one
   logical state already carry most of rung 7's risk.
6. **Locks.** `ReentrantLock`, `ReadWriteLock`, `Condition`, and `synchronized`, on the same rung.
   `synchronized` is simpler when no timed, interruptible, or fair acquisition is needed; it cannot
   time out or respond to interruption, and on JDK 21 to 23 a virtual thread blocking inside it pins
   its carrier.
7. **Hand-built protocols.** `wait`/`notify`, handshakes between several `volatile` flags,
   `LockSupport` parking or spinning, direct `Thread.interrupt()`, `VarHandle`, `Unsafe`. The root
   `AGENTS.md` requires a PR recording why higher-level alternatives are insufficient, the
   mechanism, and its risks under `Needs maintainer` before introducing or changing these.

## Rules

Moving existing code up the ladder replaces its protocol and is `T2` (R10). New code is held to
the ladder directly.

### C01 Mechanism below the necessary rung
- Smell: the change uses a lower rung where a higher one expresses the same requirement.
- Move: name the higher construct that replaces it.
- Tier: `T2` for code that existed before the change; `T1` for code the change introduced, when the
  replacement keeps the observable protocol.
- Suppress: JDK-mandated signatures (`synchronized` on a `Throwable.fillInStackTrace` override);
  JDK-port parity in `queue/`.
- mechanizable: partly (a source check can ban `synchronized` blocks outright)

### C02 One logical state spread across several atomics
- Smell: check-then-act across two or more atomics or volatiles that together encode one state.
- Move: one immutable state object behind one `AtomicReference`, or a `Monitor` guarding the state.
- Tier: `T2`.
- mechanizable: no

### C03 Correctness rests on unasserted caller discipline
- Smell: a method is correct only when called in a certain context ("inside `whileOpen`", "after
  `bind`"), the condition is cheap to check, and nothing checks it.
- Move: assert it with `Verify.verify` (internal invariant) or `checkState` (caller violation).
- Tier: `T1`; `T2` when the assertion could fire on a path that currently succeeds.
- mechanizable: no

### C04 Hand-rolled uninterruptible wait
- Smell: a loop that catches `InterruptedException`, remembers it, retries, and restores the flag.
- Move: `Uninterruptibles.getUninterruptibly`, `awaitUninterruptibly`, or the matching helper.
- Tier: `T1`; confirm the helper restores the flag at the same point and keeps the same exception
  mapping.
- mechanizable: partly

### C05 Rung-7 code without its argument
- Smell: new rung-7 code without an interleaving argument beside the statements it orders, or an
  ordering claim that should be registered for `scripts/check-race-claims.py` and is not.
- Move: add the argument beside the statements and register the claim, or rewrite on a higher rung.
- Tier: `T1`.
- mechanizable: no

### C06 Piggyback publication undocumented at the declaration
- Smell: a plain field written by one thread and read by another, visible only through a
  happens-before edge established elsewhere (a future completion, a barrier), with no note at the
  field.
- Move: state the publishing edge in the field's declaration comment, or make it `volatile` when the
  edge is incidental.
- Tier: `T0` for the comment; `T1` for `volatile`.
- mechanizable: no

### C07 Foreign code under a lock or inside a direct listener
- Smell: a lock is held, or a `directExecutor` listener runs, while calling user bodies, callbacks,
  logging handlers, or anything that may block or re-enter.
- Move: collect under the lock and call after release; move heavy listener work to an executor.
- Tier: `T2` when it changes the thread or ordering of the call; `T1` otherwise.
- mechanizable: no

# Lens T: Test Structure

Structure of test code the change added or modified. Tests are the oracle for every other lens
(R8), so moves here may restructure a test but must keep each test's inputs, assertions, and timing
identical. Default tier `T1`.

### T01 Implementation-coupled test
- Smell: a test that asserts private state, call counts on the project's own collaborators, or an
  internal ordering the contract does not promise, so a behavior-preserving refactoring breaks it.
- Move: assert through the seam the contract names.
- Suppress: kernel probe tests that a contract or a declaration comment names as probes (for
  example body-reference release probes).
- Tier: `T2` (changing what the test asserts changes the oracle).
- mechanizable: no

### T02 Tautological assertion
- Smell: the expected value is computed the way the code computes it, so the test passes by
  construction.
- Move: replace with a literal or worked example traceable to the contract.
- Tier: `T2` (it changes the oracle).
- mechanizable: no

### T03 Timing as synchronization
- Smell: `Thread.sleep`, polling with a fixed timeout, or wall-clock comparisons used to order
  events the test could order with a latch, a `SettableFuture`, or the test `ManualClock`.
- Move: replace the wait with an explicit signal.
- Tier: `T1` when the assertions stay identical.
- mechanizable: partly

### T04 Repeated setup
- Smell: the same setup appears in three or more tests the change added.
- Move: Extract Function into a test helper. Two copies stay: tests favor reading on their own over
  sharing.
- Tier: `T0`.
- mechanizable: no

### T05 Name that hides the behavior
- Smell: a test name describing the mechanism (`callsX`, `test1`) instead of the observable
  behavior it pins.
- Move: Rename to state the behavior.
- Tier: `T0`.
- mechanizable: no

## Complexity evidence

Complexity evidence is assigned only to the structure lens.

This is a gray-stage evaluation signal. It routes attention only; it is not a quality score,
not a CI gate, and not a requirement to refactor. Reject a candidate when the complexity is
intrinsic to an algorithm, exhaustive dispatch, or a concurrency protocol. Any accepted finding
still needs a concrete behavior-preserving move and guarding tests.
