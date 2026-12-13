# parallel-in-scope <a id="english-documentation"></a><a id="documentation-roles"></a>

Use the [quickstart](quickstart.md) and [published site](https://monadrome.github.io/parallel-in-scope/)
for `0.6.0`. The [user guide](user-guide.md) and API references describe the guarantees.

Try [quorum races](user-guide.md#race-k), [cancellation hooks](reference/cooperative-cancellation.md#on-cancellation)
or the [interactive failure simulator](failure-simulator.html).

## User Documentation

- [Batches](user-guide.md#batch) · [Task groups](user-guide.md#task-group) · [Integration recipes](user-guide.md#integration-recipes)
- [Runnable demos](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/demo/README.en.md) ·
  [Resilience4j, Sentinel and Spring samples](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/integrations/README.en.md)

## API and Contracts

- [Register a pool](reference/executor-registration.md) and [limit submissions](user-guide.md#submission-window).
- [Handle cancellation](reference/cooperative-cancellation.md) and [diagnose wait cycles and late exits](reference/diagnostics.md).
- [Read nullability annotations](reference/nullability-annotations.md).

## Implementation and Design

[Design philosophy](design/philosophy.md) · [Unsupported features and alternatives](design/idea-graveyard.md)

## Tests and Cases

[Testing timeouts and results](testing/testing-your-code.md) ·
[Investigating a concurrency review false positive](case-studies/ai-concurrency-review-false-positive.md)

## Upgrading <a id="upgrades"></a>

Start with the guide for your version and follow later changes in the
[changelog](https://github.com/monadrome/parallel-in-scope/blob/v0.6.0/CHANGELOG.md).

[0.1 to 0.2](migration-v0.2.md) · [0.2 to 0.3](migration-v0.3.md) · [0.3 to 0.4](migration-v0.4.md)
