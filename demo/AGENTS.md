# AGENTS.md - parallel-in-scope-demo

## Project

Standalone Java 8 example project consuming the published `parallel-in-scope`
artifact. Must build independently from the repository's root Maven project.
The current development line is `dev/v0.7.0`; the demo and its default library
dependency track `0.7.0-SNAPSHOT`. Install the root project before local tests.

## Commands

Run from `demo/`.

```bash
mvn test                       # all tests
mvn test -Dtest=<TestClass>    # targeted test
mvn dependency:tree            # dependency audit
mvn exec:java -Dexec.mainClass=demo.basic.BasicParDemo   # run one demo
mvn verify -Prun-all-demos                               # run all demos
```

## Critical Rules

- Depend on the published library artifact; never reference the root project's
  source tree.
- Use only the public APIs allowed by `architecture-constraints.md`.
- Tests in `src/test/java/demo/article/` back the articles in
  `docs/zh-CN/articles/`; add or update a test when an article changes
  observable behavior.
- Keep article snippets focused; do not repeat imports when the linked complete
  test contains them.
- Update `scripts/run-demos.sh` when adding a runnable main class.

## Done Criteria

Follow [local verification](../contributing/delivery.md#local-verification).
For documentation alone, check the affected pages and examples. For executable
demo or build changes, run `mvn test` before delivery. A focused test suffices
while iterating.

## Exploratory Design

Reserve this module's README selling points, articles, runnable examples, and usage patterns for
[candidate evaluation](../contributing/delivery.md#exploratory-design-loading).
Before recommending or implementing an option, inventory its observable behavior,
article and test changes, and migration impact.

## Reference Documents

- `architecture-constraints.md` - Read before changing dependencies, package
  names, imports, or module boundaries.
- `README.en.md` - Read when adding a runnable demo or changing user-facing demo
  navigation.
