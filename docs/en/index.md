# parallel-in-scope <a id="english-documentation"></a><a id="documentation-roles"></a>

Start with the [five-minute example](user-guide.md#quickstart) for **0.6.0**.
Use the [stable guide](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/docs/en/user-guide.md) for released APIs. The rest of this book follows **0.7.0-SNAPSHOT**.

## Choose a task <a id="user-documentation"></a>

| I want to… | Read | Try |
|---|---|---|
| Limit fan-out to a service | [Batch window](user-guide.md#submission-window) | [Interactive demo](https://monadrome.github.io/parallel-in-scope/interactive-demo.html) |
| Combine calls or take the fastest replies | [Task groups](user-guide.md#task-group) · [Races](user-guide.md#race-k) | [Runnable examples](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/README.en.md) |
| Handle deadlines and stuck work | [Cancellation](reference/cooperative-cancellation.md) · [Diagnostics](reference/diagnostics.md) | [Failure simulator](https://monadrome.github.io/parallel-in-scope/failure-simulator.html) |
| Wire a service | [Register pools](reference/executor-registration.md) · [Recipes](recipes.md) | [Spring, Sentinel and Resilience4j](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.en.md) |
| Have an agent work in my application | [Install the skill](agent-skill.md) | [Test the change](testing/testing-your-code.md) |

## API details <a id="api-and-contracts"></a>

For return values, see [results](user-guide.md#task-future-attribution) and [nullability](reference/nullability-annotations.md).

## Evaluate the library <a id="implementation-and-design"></a>

[Design choices](design/philosophy.md) · [Rejected ideas](design/idea-graveyard.md)

## Testing and evidence <a id="tests-and-cases"></a>

[How we verify concurrency](testing/verification-design.md) · [Test your application](testing/testing-your-code.md) ·
[AI review case study](case-studies/ai-concurrency-review-false-positive.md)

## Breaking changes <a id="upgrades"></a><a id="upgrading"></a>

See the [changelog](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/CHANGELOG.md) for breaking changes.
