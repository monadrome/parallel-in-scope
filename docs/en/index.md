# parallel-in-scope <a id="english-documentation"></a><a id="documentation-roles"></a>

Start with the [five-minute example](user-guide.md#quickstart) for **0.7.0-SNAPSHOT**.
For the released **0.6.0** API, use the [stable quickstart](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/quickstart.md)
or [stable guide](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md).

## Choose a task <a id="user-documentation"></a><a id="api-details"></a><a id="api-and-contracts"></a>

| I want to… | Read | Try |
|---|---|---|
| Limit fan-out to a service | [Declare a batch](user-guide.md#batch) · [Limit submissions](user-guide.md#submission-window) | [Interactive demo](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) |
| Combine calls or take the fastest replies | [Batch combine](user-guide.md#batch-combine) · [Task groups](user-guide.md#task-group) · [Races](user-guide.md#race-k) | [Runnable examples](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/README.en.md) |
| Read results and handle failures | [Outcomes](user-guide.md#task-future-attribution) · [Nullability](user-guide.md#nullability) | [Test batch reports](testing/testing-your-code.md#batch-reports) |
| Handle deadlines and stuck work | [Cancellation](reference/cooperative-cancellation.md) · [Diagnostics](reference/diagnostics.md) | [Failure simulator](https://monadrome.github.io/parallel-in-scope/failure-simulator.html) |
| Wire a service | [Register pools](reference/diagnostics.md#executor-registration) · [Recipes](recipes.md) | [Spring, Sentinel and Resilience4j](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.en.md) |
| Have an agent work in my application | [Install the skill](#agent-skill) | [Test the change](testing/testing-your-code.md) |

## Evaluate the library <a id="implementation-and-design"></a><a id="testing-and-evidence"></a><a id="tests-and-cases"></a>

| Question | Start here |
|---|---|
| How do batches, races and groups use my pools? | [Runtime architecture diagrams](visuals/parallel-in-scope-architecture.html) |
| Which guarantees does the library provide? | [Design choices](design/philosophy.md) · [Verification design](testing/verification-design.md) · [Review case study](testing/verification-design.md#review-case) |
| Where should retries and timeout policies live? | [Failure and deadlines](design/idea-graveyard.md#failure-and-timeouts) · [Test your application](testing/testing-your-code.md) |
| When do I need an adapter or a separate framework? | [Composition](design/idea-graveyard.md#composition) · [Framework integration](design/idea-graveyard.md#integrations) |
| What should my executor control? | [Concurrency and queues](design/idea-graveyard.md#concurrency) · [Monitoring](design/idea-graveyard.md#observability) |

## Breaking changes <a id="upgrades"></a><a id="upgrading"></a>

See the [changelog](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/CHANGELOG.md) for breaking changes.
Older migration guides cover upgrades to [v0.2](migration-v0.2.md), [v0.3](migration-v0.3.md) and [v0.4](migration-v0.4.md).

## Install the AI coding skill <a id="agent-skill"></a>

The [use-parallel-in-scope skill](https://github.com/monadrome/parallel-in-scope/tree/dev/v0.7.0/skills/use-parallel-in-scope) helps an agent choose and test a pattern in your Java application. It reads your module's dependency version first. You can use the skill with 0.6.0 without switching your application to a snapshot.

Skip this step only if your checkout contains `skills/use-parallel-in-scope/SKILL.md`.
The `v0.6.0` tag predates the skill. To keep an older checkout intact, clone the skill source into a separate directory outside your application.

```sh
git clone --depth 1 --branch dev/v0.7.0 https://github.com/monadrome/parallel-in-scope.git "$HOME/pis-skill-source"
```

From your application root, copy the skill from a local checkout of the library's `dev/v0.7.0` branch. For Codex, adjust `source_dir` if you cloned elsewhere.

```sh
source_dir="$HOME/pis-skill-source/skills/use-parallel-in-scope"
mkdir -p .agents/skills
test ! -e .agents/skills/use-parallel-in-scope && cp -R "$source_dir" .agents/skills/
```

Keep `SKILL.md`, `references/` and `agents/` together. If the destination already exists, compare the two directories before updating. Start a new session in the application. The copy adds guidance only. Your build still controls the Java dependency.

Name the module, the existing code and what must stay true. For example:

> $use-parallel-in-scope In the orders module, use our existing HTTP pool for account lookups. Keep at most eight lookups in flight per batch. Preserve input order and individual failures. Add a test that completes requests out of order.
