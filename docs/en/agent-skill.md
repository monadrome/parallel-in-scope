# Use Parallel in Scope with a coding agent

The [use-parallel-in-scope skill](https://github.com/monadrome/parallel-in-scope/tree/dev/v0.7.0/skills/use-parallel-in-scope) helps an agent choose and test a pattern in your Java application. It reads your module's dependency version first. You can use the skill with 0.6.0 without switching your application to a snapshot.

## Get the skill

Skip this step only if your checkout contains `skills/use-parallel-in-scope/SKILL.md`.
The `v0.6.0` tag predates the skill. To keep an older checkout intact, clone the skill source into a separate directory outside your application.

```sh
git clone --depth 1 --branch dev/v0.7.0 https://github.com/monadrome/parallel-in-scope.git pis-skill-source
```

## Install in one project

From your application root, copy the skill from a local checkout of the library's `dev/v0.7.0` branch. For Codex, replace the first path with the location of that checkout.

```sh
source_dir=/path/to/pis-skill-source/skills/use-parallel-in-scope
mkdir -p .agents/skills
test ! -e .agents/skills/use-parallel-in-scope && cp -R "$source_dir" .agents/skills/
```

Keep `SKILL.md`, `references/` and `agents/` together. If the destination already exists, compare the two directories before updating. Start a new session in the application. The copy adds guidance only. Your build still controls the Java dependency.

## Give the agent a concrete goal

Name the module, the existing code and what must stay true. For example:

> $use-parallel-in-scope In the orders module, use our existing HTTP pool for account lookups. Keep at most eight lookups in flight per batch. Preserve input order and individual failures. Add a test that completes requests out of order.

| Problem | Where the skill should take you |
|---|---|
| Partial success is acceptable | [Batch failure policy](user-guide.md#join-policy) |
| Any two replicas can answer | [Race for k successes](user-guide.md#race-k) |
| Both profile and stock are required | [Typed task groups](user-guide.md#task-group) |
| A request times out while a cache lookup is shared | [Cancellation ownership](recipes.md#shared-futures) |
| A worker still holds a connection after timeout | [Cooperative cancellation](reference/cooperative-cancellation.md) · [Test execution exit](testing/testing-your-code.md) |

For a review, try “$use-parallel-in-scope Review this timeout path without editing. Who can cancel the producer, and when can the connection be released?”

Check that the response identifies the resolved version, explains any change to failure handling and names the tests actually run. The [verification design](testing/verification-design.md) describes the library's own evidence. Your application still needs to exercise its real executor and client boundaries.
