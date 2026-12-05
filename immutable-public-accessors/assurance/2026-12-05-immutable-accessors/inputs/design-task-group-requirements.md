Requirements:

- Maps output stably in declaration order and are declared as `ImmutableMap`;
- non-success member results always carry a throwable, and success results may be null; the
  attribution, cancellation normalization, and group valuesResult recorded-failure-priority
  rules are in [synchronous exit contract](synchronous-scope-exit.md#public-results) (not repeated here);
- results store `TaskTermination` and the scope primary cause; the cause MUST NOT be
