# Verification integrity gate

`scripts/check-verification-integrity.py` fails common ways of weakening the
repository's own verification while leaving routine test maintenance possible.
It complements test execution: a green run is not useful evidence when the
change also removed the tests or their assertions.

## Scope and rules

The gate scans Java tests under every `src/test` directory, Python
`test_*.py` files under `scripts`, and TypeScript `*.test.ts` files under
`tools/llm-review-bench/test`.

| Rule | Violation |
|---|---|
| V1 test-file deletion | A base file containing recognized test cases no longer exists in the head. A unique, byte-identical whole-file move is aligned by content hash and passes. |
| V2 test-case deletion | An existing Java test method, Python test function, or TypeScript test title is removed or renamed. Deleting a whole file reports V1 instead of one V2 per case. |
| V3 new test suppression | The head adds Java `@Disabled` variants/`@Ignore` or a constant-failing assumption; Python skip/expected-failure/xfail decorators, marks, or runtime skip calls; or TypeScript `skip`, `todo`, `only`, x-prefixed, test-options, or runtime test-context selection. Existing occurrences are grandfathered by baseline subtraction. |
| V4 assertion reduction | An existing test case has fewer assertions than in the base. Changing an assertion while keeping the count is allowed. |
| V5 constant assertion | The head adds a constant-true/false or self-comparing assertion, including self-comparisons with trailing message or delta arguments. Existing occurrences are grandfathered by baseline subtraction. |
| V6 owner-protection loss | A required `.github/CODEOWNERS` entry is absent or no longer contains `@monadrome`, a later matching rule removes that owner's effective coverage of a protected file (including an ownerless rule), or the file reaches GitHub's 3 MB loading limit. This rule has no exception mechanism. |

V3 resolves pytest aliases only while the imported name is not shadowed by a
function-local binding, and retains every wildcard import source.

V5 ignores self-comparison text containing calls (including type arguments),
assignments, construction, updates, or other potentially side-effecting
expressions. Calls inside template substitutions count as side effects; Java
class literals do not. JavaScript string delimiters do not make otherwise
identical literal contents distinct. JavaScript identity matchers do not treat
whole newly allocated objects, arrays, or regular expressions as the same
reference, including literals with a TypeScript type/non-null suffix; member
expressions remain comparable, and deep-equality matchers still reject
structural self-comparisons. Literal contents, including internal whitespace,
remain significant when comparing operands. A trailing TypeScript argument
comma does not add an operand.

Java assertions are `assertXxx`, `fail`, and Mockito `verify` calls. Python uses
the AST to count `assert` statements, `assertXxx` calls, and `pytest.raises` or
`pytest.warns`. TypeScript counts `assert` and `expect` calls. Counts are
compared within the same test case; assertions in separately defined helper
methods are not attributed to their callers.

V3 and V5 use the same baseline-subtraction model as the Java convention gate:
both trees are scanned, and a `(path, rule, normalized source)` key fails when
the head holds more occurrences than the base. Hunk line numbers are irrelevant,
so an unchanged suppression remains accepted when surrounding lines move.

## Protected infrastructure

Additions, modifications, and deletions under these paths print a `PROTECTED`
line in CI and require code-owner review through `.github/CODEOWNERS`:

- the CODEOWNERS file itself and every `.github/workflows/` file;
- every top-level `scripts/check-*.py` gate, all of `scripts/tests/`, and every
  `scripts/**/test_*.py` test;
- this contract.

Infrastructure changes do not fail merely because they changed; that would make
legitimate gate maintenance impossible. GitHub must enforce code-owner review,
and the `verification-integrity` pull-request job must be a required check in
branch protection. Those server-side settings are outside this repository file.
In particular, a workflow can otherwise remove or edit its own job, and a
checker can edit its own implementation; CODEOWNERS and required-check settings
are the trust boundary for those attacks.

The required CODEOWNERS patterns and owner are duplicated in the checker so its
initial introduction can be validated and later removal of an entry fails V6.
The checker also evaluates the last matching rule for every protected file,
because CODEOWNERS gives that rule precedence; an ownerless match removes
coverage just as surely as a match naming only another owner. GitHub-unsupported
negation and character-range rules are skipped the same way GitHub skips them.
Changing the repository owner requires a reviewed update to both sources.

## Intentional weakening and exceptions

Deleting obsolete verification, renaming a test, reducing assertions through a
stronger shared abstraction, or adding a justified platform-specific skip needs
maintainer review. Add an exact `(path, rule, key)` tuple to
`REVIEWED_EXCEPTIONS` in `scripts/check-verification-integrity.py` as part of
that reviewed change. Keys are the path for V1, the test-case name for V2/V4,
and whitespace-normalized source for V3/V5. The script is CODEOWNERS-protected;
an exception is therefore an explicit review input rather than an inline
self-approval in the test being changed. V6 cannot be excepted. Remove stale
exceptions in a later protected change.

## Usage

```bash
python3 scripts/check-verification-integrity.py                    # base: merge base of origin/dev/v0.5.0 and HEAD
python3 scripts/check-verification-integrity.py --base <rev>       # base repository at <rev>, via git archive
python3 scripts/check-verification-integrity.py --base-root <dir> --head-root <dir>  # two directories, no git
```

The head defaults to the working tree, so uncommitted edits are checked.
Findings use `path:line: V<n>: message`; file-level findings omit the line.
Protected changes are informational lines beginning with `PROTECTED`.

Exit status: 0 no integrity violation, 1 integrity violations, 2 the check could
not run (unknown revision, missing root, unreadable source, invalid Python, or a
recognized Java or TypeScript test whose declaration cannot be parsed).
The unit tests are `scripts/tests/test_check_verification_integrity.py`.

CI runs the gate in the `verification-integrity` job of
`.github/workflows/ci.yml` on pull requests, based on the merge base of `HEAD`
and `origin/$GITHUB_BASE_REF`. Push builds do not invent a second base policy.
The development-line reference is kept current by
`scripts/check-project-baseline.py`.

## Limitations

This is a heuristic anti-weakening gate, not a semantic-equivalence proof. A
change can replace an assertion with a different but weaker assertion of the
same count, move assertions into an uncalled helper, use an unrecognized custom
test annotation, or generate cases dynamically without being detected. Normal
review and mutation testing remain necessary. Test renames and broad assertion
refactors can also require an explicit exception even when they improve the
suite; this is deliberate friction at the verification trust boundary.

## Rejected alternatives

- Failing every checker or workflow edit was rejected because it would prevent
  legitimate maintenance. Protected-change reporting plus CODEOWNERS review
  separates modification from approval.
- Diff-hunk matching was rejected because line shifts and file moves create
  false findings. Two-tree scanning and content-hash move alignment provide a
  stable baseline instead.
- A single repository-wide assertion total was rejected because adding weak
  assertions could offset deleting strong ones. V4 compares each existing test
  case independently.
- Full behavioral comparison of base and head tests was rejected as outside a
  dependency-free source gate; the documented V4/V5 heuristics cover common
  tampering without claiming complete detection.

## Concurrency test conventions

These conventions apply
[ADR 0001](../adr/0001-layered-cartesian-concurrency-testing.md) (layered Cartesian concurrency
testing), which owns the decision and its rejected alternatives. The generators live in the
`*CartesianTest` classes.

### Observation planes

| Plane | Observable values | Does not prove |
|---|---|---|
| Admission | not submitted, initial submission, outside the window, later submission, rejected, inline execution | worker execution |
| Executor | queued identity, queue membership, worker claim, executing thread, terminal removal | Future or token state |
| Future | pending, success, failure, cancelled before run, cancellation requested while running, terminal | task-body side effects |
| Cancellation | trigger, token state, propagation direction, interrupt request, interrupt observation, checkpoint response | worker termination |
| User code | not entered, entered, gated, side effect, exception, return, ignores interruption | queue cleanup |
| Cleanup | completion publication, window advancement or stop | cancellation cause |

An assertion about one plane SHALL NOT be used as indirect proof of another.
When a contract spans planes, the test SHALL collect separate evidence for each
plane.

### Feature layers

| Layer | Models | Rule the layer fixes |
|---|---|---|
| L1 Workload behavior | immediate, failing, IO gate, bounded CPU, mixed, long cooperative, ignores interruption | workload behavior is varied directly; there is no workload declaration to vary ([ADR 0016](../adr/0016-remove-tasktype-and-workload-fit-screening.md)) |
| L2 Executor topology | worker model, queue model, saturation, rejection, submitter | — |
| L3 Admission phase | initial, queued, outside the window, later, rejected, inline, abandoned before admission | each value has a deterministic setup, never a timing guess |
| L4 Task outcome | success, failure, cancelled before run, cancel requested while running, timeout, still running after cancel | — |
| L5 Cancellation trigger | direct cancel, manual token cancel, timeout, fail-fast, parent cancel before or after child binding, shutdown and rejection | every case names its trigger and direction; child cancellation is never evidence of parent cancellation |
| L6 Timeout boundary | before entry, during interruptible work, during non-cooperative work, racing completion, parent before or after child binding | invalid timeout configuration is an option-validation case, not a runtime timeout case |
| L7 Propagation topology | none, parent to child, outer to nested call, failure to sibling, batch to admission, direct Future only | — |
| L8 Queue condition race | operation × precondition × release × ordering | owned by the standalone blocking-queues repository since [ADR 0015](../adr/0015-blocking-queues-standalone-repository.md); when written it was tested directly on `VariableLinkedBlockingQueue`, never multiplied through `Par` scenarios, so a failure names its condition; invariants are no lost signal, no capacity overshoot, FIFO, correct count, interruption contract, no mutation after a timed-out operation, eventual waiter completion |
| L9 Thread scheduling state | an uninvoked captured runnable, entry latch, entry plus release latch, interrupt flag plus exit latch, cancelled Future plus unreleased exit latch | deterministic substitutes stand in for scheduler state; `Thread.State` MAY show a waiter reached a blocking precondition but SHALL NOT be the sole oracle, because JVM thread states are transient |

### Compatibility predicates

Cross-layer generators SHALL exclude impossible combinations by named
predicates rather than executing meaningless cases. Examples of the rule:

- a queued case requires occupied workers and a queue that accepts the runnable;
- rejection cases require an executor that actually rejects, not merely an IO
  workload;
- cancellation-before-run requires cancellation to win the wrapper's `run()`
  race, with physical queue membership observed independently;
- interrupt assertions require an interrupting trigger and a body at an
  observable interruptible or cooperative point;
- non-cooperative tasks require an independent test-only release path;
- OS scheduling outcomes that cannot be forced portably use controlled
  executor-boundary substitutes.

### Case generation and identity

Each local surface owns a small JUnit `@MethodSource` or `@TestFactory`
generator. The suite SHALL NOT introduce a general-purpose concurrency test
DSL unless concrete duplication makes it necessary. Generated names SHALL
expose their axes (`surface=rejection;admission=LATER;rejectEnqueue=true`).
Case objects contain axis values and expected invariants only.

### Deterministic fixture rules

1. Every blocking task has explicit entry and release controls.
2. Every executor and thread is shut down in `finally` or `@AfterEach`.
3. Await operations have safety timeouts, while correctness depends on state
   transitions rather than elapsed time.
4. `sleep` SHALL NOT create a race. A bounded wait MAY observe a real production
   timer after the fixture proves its precondition.
5. Non-cooperative tasks always have a release channel independent of
   interruption.
6. Race tests use a controlled simultaneous start and assert the allowed outcome
   set plus invariants, not one preferred scheduler winner.
7. Failure messages and generated names identify the complete case.

### Product defect handling

When a new test exposes a production defect during diagnostic work:

1. production code remains unchanged;
2. the smallest expected-contract reproduction is retained;
3. if the known defect would keep the suite red, the reproduction is disabled
   with a precise reason;
4. the observed behavior, expected behavior, impact, and source evidence are
   recorded in a test report outside the ADR.
