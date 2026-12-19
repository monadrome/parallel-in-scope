# parallel-in-scope <a id="english-documentation"></a><a id="documentation-roles"></a>

Start with the [5-minute quickstart](user-guide.md#quickstart) for stable `0.6.0`.
The rest of the [user guide](user-guide.md) and API references follow development.

## User Documentation

- [Batches](user-guide.md#batch) · [Task groups](user-guide.md#task-group) · [Integration recipes](user-guide.md#integration-recipes)
- [Runnable demos](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/demo/README.en.md) ·
  [Resilience4j, Sentinel and Spring samples](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/integrations/README.en.md)

## API and Contracts

- [Register a pool](reference/executor-registration.md) and [limit submissions](user-guide.md#submission-window).
- [Handle cancellation](reference/cooperative-cancellation.md) and [inspect executor dependencies and late exits](reference/diagnostics.md).
- [Read nullability annotations](reference/nullability-annotations.md).

## Implementation and Design

[Design philosophy](design/philosophy.md) · [Unsupported features and alternatives](design/idea-graveyard.md)

## Tests and Cases

[How the library checks its concurrency guarantees](testing/verification-design.md) ·
[Testing timeouts and results](testing/testing-your-code.md) ·
[Investigating a concurrency review false positive](case-studies/ai-concurrency-review-false-positive.md)

## Breaking changes <a id="upgrades"></a><a id="upgrading"></a>

See the [changelog](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/CHANGELOG.md) for breaking changes.
