# Java convention gate

`scripts/check-java-conventions.py` fails a change that introduces a violation
of a Java convention already written in the "Key Conventions" section of
[code/prose conventions](../contributing/conventions.md),
which owns the authoritative wording; the root `AGENTS.md` routes readers there. Before this gate,
review alone enforced these rules. The gate only reports violations a change
adds: existing code is migrated when it is touched, as `AGENTS.md` requires,
not by a sweep.

## Compiler checks

The [static policy](static-policy.md) compiler pass also checks the single-package
boundary, JSpecify package defaults and local type uses, real accessor overrides,
Javadoc tags and public symbol links, the core logging surface, option roles,
typed identities, group stages, result futures and selected nullable results.
It also checks constant string fields and string concatenations in direct throws
and resolved Guava preconditions. Existing private or package accessors retain their exemption while their
declaration and body remain unchanged at the same path. JSpecify annotations on
nested type arguments stay valid. Tests and consumers have separate syntax checks
for file names, demo entry points, package boundaries and Lincheck settings.

## Scope of the text gate

- Library sources only: `*.java` under `core/src/main/java`.
- Tests and the demo are out of scope for this first gate.

## Rules

| Rule | Violation | Exemption |
|---|---|---|
| R1 accessor naming | A public or protected zero-argument method named `get[A-Z]...` or `is[A-Z]...` declared in a class, enum, or interface body (interface methods count as public unless `private`) | The method carries `@Override` or a qualified form such as `@java.lang.Override`, which marks a JDK or third-party contract such as `ExecutorService.isShutdown()` |
| R2 exception message style | A string-literal message passed to `checkArgument`, `checkState`, `checkNotNull`, `checkElementIndex`, `checkPositionIndex`, `verify`, or `verifyNotNull` (bare, or qualified by `Preconditions.`/`Verify.`) that ends with `.`, starts with an uppercase letter, or contains a `%` that does not begin `%s` | A leading code identifier may keep its casing (below) |
| R3 doubled-l spelling | `canceled`, `canceling`, `canceler(s)`, `cancelable`, `signaling`, `labeled` in lowercase, capitalized, or uppercase form, as a word or a camelCase part (`onCanceled`), in code, comments, or strings | None; the gate sees only added occurrences |
| R4 null checks | Qualified `Objects.requireNonNull` calls, method references and static imports | None; use Guava `checkNotNull` |

R1 rationale: accessors use the bare `x()` form; JDK or third-party contracts
keep their mandated names, and such implementations carry `@Override`.
Anonymous class bodies and method bodies are not scanned for declarations.
Annotation arguments are ignored when deciding whether a declaration is a
field initializer, so `@SuppressWarnings(value = "unchecked") public T getX()`
is still reported. Braces inside annotation arguments, including an array
value such as `@SuppressWarnings({"unchecked"})`, neither open a type body nor
cut the declaration prefix, so a preceding `@Override` still exempts the
method.

R2 also checks the casing and punctuation of the first literal argument in a direct
throw of an exception type whose name ends in `Exception`. The Guava template
rule applies only to Guava checks.

R2 rationale: messages are lowercase fragments without a trailing period, and
Guava's `Strings.lenientFormat` recognizes only the two-character `%s`. Every
other `%` sequence, `%%` included, is printed verbatim, so `"50%% of %s"`
renders as `50%% of ...` and `%d` or `%1$s` are never substituted. The check
in the text pass applies to arguments made only of `+`-joined string literals; a message held
in a variable or built from non-literal parts is skipped. For
`checkElementIndex`/`checkPositionIndex` the checked argument is the
description (third argument). The percent rule applies only to calls with formatting arguments. Whether a message interpolates the offending
value or names an actionable alternative is not mechanically checkable and is
left to review. A comma inside type arguments is treated as nesting, including
`Map<String, Integer>`, an explicit method type argument such as
`this.<String, Integer>call()`, and an explicit constructor invocation such as
`new <String, Integer>Holder()`, so it does not shift the message position. The
nesting applies only when a `>` follows later in the call, which keeps
`checkArgument(a<b, "message")` split correctly; an expression that combines
both brackets, such as `a<b, c>d`, is still indistinguishable from a type
argument list and merges the two arguments, which skips the message. The
style checks read the literal with Java escapes decoded, so `"bad value.\n"`
is still seen as ending with a period.

Leading code identifier: the message may start uppercase when its first token
(`[A-Za-z_$][\w.$]*`) looks like code, meaning it contains an uppercase letter
after its first character or a `.`, `$`, `_`, or digit (`ParRuntime is
closed`, `TaskGroup.start was called twice`), or when the token is followed by
optional whitespace and a quote (`Par '%s' does not belong to ...`). A
capitalized English word such as `Invalid value` is still a violation.

R3 rationale: the project uses the doubled-l family listed in code/prose conventions
(`cancelled`, `cancelling`, `canceller`, `cancellable`, `signalling`,
`labelled`). Third-party names and dated records keep their original
spellings; they already exist in the base, so baseline subtraction passes
them, and no exemption list is kept. A newly written mandated name is exempt
when it is the declared method name (the token before `(`) and the declaration
carries `@Override`, including a qualified annotation or an annotation list
that spans several lines. The annotation search reads masked code, so
`@Override` written in a comment or string does not exempt anything, and a
single-l word elsewhere on the same line is still reported. An acronym prefix
such as `URLCanceledTask` is still reported because it is a new local name,
not a mandated one.

R4 rationale: code/prose conventions prefer `Preconditions.checkNotNull` over
`Objects.requireNonNull`.

R5 reports new repository Markdown paths in Java comments. State the reason
locally so the reader can understand the code in isolation. External URLs and
literal string contents are outside this rule.

## Baseline subtraction

The gate scans two trees, the base and the head, with the same rules. Each
violation has a key of relative path, rule, and normalized source text:

- R1: the declaration from the end of the preceding member to the closing
  parenthesis, comments removed;
- R2: the call name, the message argument text, and the problem found;
- R3: the misspelled word and its source line;
- R4: the source line.

A key fails when the head holds it more times than the base, and then every
head occurrence of that key is reported, because text cannot tell which copy
is new. Hunk line numbers are not used, so an unchanged violation passes when
surrounding lines move. Editing a line or declaration that carries an existing
violation changes its key and reports it: touching it is when the convention
asks for migration. Moving a violation to another file also reports it.

## Usage

```bash
python3 scripts/check-java-conventions.py                    # base: merge base of origin/dev/v0.7.0 and HEAD
python3 scripts/check-java-conventions.py --base <rev>       # base: src/main/java at <rev>, via git archive
python3 scripts/check-java-conventions.py --base-root <dir> --head-root <dir>  # two directories, no git
```

The head defaults to the working tree's `src/main/java`, so uncommitted edits
are checked. Output lines are `src/main/java/<path>:<line>: <rule>: <message>`.

Exit status: 0 no new violations, 1 new violations, 2 the check could not run
(unknown revision, missing source root, unreadable or non-UTF-8 source).

CI runs the gate in the `docs` job of `.github/workflows/ci.yml` on pull
requests only, with the merge base of `HEAD` and `origin/$GITHUB_BASE_REF` as
the base, the same base the API-surface check uses. Push builds do not run it:
a push has no pull-request base, and a second base policy is not worth adding.
The unit tests are `scripts/tests/test_check_java_conventions.py`.

## Limitations

The rules are text-level heuristics over source with comments and literal
contents blanked, not a parse of Java. They can miss a declaration split by
unusual constructs (for example braces inside annotation arguments before a
member) and can misread a method named like a precondition that is not one.
A pass means no new pattern match, not a proof that the conventions hold.
Report a false positive or negative by fixing the script and adding a test
case.

## Rejected alternatives

- Text-based local annotation detection confuses declarations with nested type uses.
  The compiler pass owns this check.
- Inline-comment rules and comment-count or comment-length gates. The section
  "Comment gates rejected (2026-10-09)" of
  [`design/decision-log.md`](../design/decision-log.md) rejects them.
- A repository-wide scan. Existing violations (for example the
  `Objects.requireNonNull` calls already in the library) are migrated when
  touched, not by a gate that would force a sweep.
