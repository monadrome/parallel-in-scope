# 空值注解 <a id="nullability-annotations"></a>

`core/src/main/java` 下各库包在 `package-info.java` 中声明 JSpecify 的 `@NullMarked`。
参数、返回值、字段和泛型实参默认非空。独立的 demo、integrations 和 verification 消费者模块
各自决定默认值。

## 什么时候标注 `@Nullable` <a id="_3"></a><a id="_4"></a>

只标注允许 null 的类型。例如 `ImmediateResult.succeeded(T)` 接受 null，
`TaskGroupResult.failedTaskName()` 可能返回 null。JSpecify 的 `TYPE_USE` 注解紧贴类型，
有包名前缀时放在前缀之后。

```java
public @Nullable String failedTaskName() { ... }
java.time.@Nullable Duration closeGrace
```

## 编译期检查 <a id="_5"></a>

`org.jspecify:jspecify` 使用 compile 作用域，下游的 NullAway、Kotlin 和 IntelliJ
能从编译产物的签名读取注解。注解本身不增加运行时检查。

构建库需要 JDK 25 或更高版本，Maven Enforcer 会拒绝旧版 JDK。Error Prone 运行 NullAway，
设置 `-Xep:NullAway:ERROR` 和 `OnlyNullMarked=true`，标注范围内的空值误用会让
`mvn compile` 失败。产物仍以 Java 8 为目标。
