- Prefer immutable data: `final` classes with `final` fields, and Guava immutable
  collections (`ImmutableList`, `ImmutableSet`, `ImmutableMap`) built with `of`,
  `copyOf`, a builder, or `toImmutableList()`, over `Collections.unmodifiable*`
  wrappers. A wrapper does not copy: it is a read-only view that changes with its
  backing collection, and its declared type does not tell callers it is immutable.
  Guava immutable collections reject null elements, keys, and values, so a
  collection whose contract allows them (for example `TaskBatchResult.completions()`)
  keeps a defensive copy wrapped with `Collections.unmodifiable*`.
- Declare return types and fields as the most specific type whose contract adds or
  changes a behavior callers rely on: `ImmutableList` rather than `List`,
  `ListenableFuture` rather than `Future`. Implementation-only subtypes that add no
  such guarantee (`ArrayList`, a concrete future class) stay behind the interface.
  Parameters accept the most general type the method needs (`Iterable`,
  `Collection`, `Future`); a package-private parameter stored without copying takes
  the immutable type instead. Apply this to new declarations and to existing ones
  whose signature or implementation changes, not Javadoc-only edits; changing an
  existing public signature follows the public API rules below.
