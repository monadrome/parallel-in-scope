# Nullability Annotations <a id="design"></a>

Each library package in `core/src/main/java` declares JSpecify `@NullMarked` in
`package-info.java`. Parameters, returns, fields and generic type arguments default
to non-null. The demo, integrations and verification consumers are separate modules
with their own defaults.

## When to use `@Nullable` <a id="annotation-style"></a>

Mark only types that allow null. For example, `ImmediateResult.succeeded(T)` accepts
a null value and `TaskGroupResult.failedTaskName()` can return null. JSpecify's
`TYPE_USE` annotation goes immediately before the type, after any package prefix.

```java
public @Nullable String failedTaskName() { ... }
java.time.@Nullable Duration closeGrace
```

## Compile-time enforcement <a id="dependencies"></a>

The compile-scope `org.jspecify:jspecify` dependency makes these annotations visible
to downstream tools such as NullAway, Kotlin and IntelliJ. It adds no runtime checks.

Building the library requires JDK 25 or newer. Maven Enforcer rejects older JDKs.
NullAway runs under Error Prone with `-Xep:NullAway:ERROR` and `OnlyNullMarked=true`,
so a violation in marked code fails `mvn compile`. The artifact targets Java 8.
