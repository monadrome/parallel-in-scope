# parallel-in-scope <a id="english-documentation"></a><a id="documentation-roles"></a>

Start with the [five-minute example](user-guide.md#quickstart) for **0.6.0**.
Use the [stable guide](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md) for released APIs. The rest of this book follows **0.7.0-SNAPSHOT**.

## Choose a task <a id="user-documentation"></a>

| I want to… | Read | Try |
|---|---|---|
| Limit fan-out to a service | [Batch window](user-guide.md#submission-window) | [Interactive demo](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) |
| Combine calls or take the fastest replies | [Task groups](user-guide.md#task-group) · [Races](user-guide.md#race-k) | [Runnable examples](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/README.en.md) |
| Handle deadlines and stuck work | [Cancellation](reference/cooperative-cancellation.md) · [Diagnostics](reference/diagnostics.md) | [Failure simulator](https://monadrome.github.io/parallel-in-scope/failure-simulator.html) |
| Wire a service | [Register pools](reference/diagnostics.md#executor-registration) · [Recipes](recipes.md) | [Spring, Sentinel and Resilience4j](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.en.md) |
| Have an agent work in my application | [Install the skill](#agent-skill) | [Test the change](testing/testing-your-code.md) |

## API details <a id="api-and-contracts"></a>

For return values, see [results](user-guide.md#task-future-attribution) and [nullability](user-guide.md#nullability).

## Evaluate the library <a id="implementation-and-design"></a>

[Design choices](design/philosophy.md) · [Rejected ideas](design/idea-graveyard.md)

## Testing and evidence <a id="tests-and-cases"></a>

[How we verify concurrency](testing/verification-design.md) · [Test your application](testing/testing-your-code.md) ·
[AI review case study](testing/verification-design.md#review-case)

## Breaking changes <a id="upgrades"></a><a id="upgrading"></a>

See the [changelog](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/CHANGELOG.md) for breaking changes.

## Install the AI coding skill <a id="agent-skill"></a>

The [use-parallel-in-scope skill](https://github.com/monadrome/parallel-in-scope/tree/dev/v0.7.0/skills/use-parallel-in-scope) helps an agent choose and test a pattern in your Java application. It reads your module's dependency version first. You can use the skill with 0.6.0 without switching your application to a snapshot.

Skip this step only if your checkout contains `skills/use-parallel-in-scope/SKILL.md`.
The `v0.6.0` tag predates the skill. To keep an older checkout intact, clone the skill source into a separate directory outside your application.

```sh
git clone --depth 1 --branch dev/v0.7.0 https://github.com/monadrome/parallel-in-scope.git pis-skill-source
```

From your application root, copy the skill from a local checkout of the library's `dev/v0.7.0` branch. For Codex, replace the first path with the location of that checkout.

```sh
source_dir=/path/to/pis-skill-source/skills/use-parallel-in-scope
mkdir -p .agents/skills
test ! -e .agents/skills/use-parallel-in-scope && cp -R "$source_dir" .agents/skills/
```

Keep `SKILL.md`, `references/` and `agents/` together. If the destination already exists, compare the two directories before updating. Start a new session in the application. The copy adds guidance only. Your build still controls the Java dependency.

Name the module, the existing code and what must stay true. For example:

> $use-parallel-in-scope In the orders module, use our existing HTTP pool for account lookups. Keep at most eight lookups in flight per batch. Preserve input order and individual failures. Add a test that completes requests out of order.
