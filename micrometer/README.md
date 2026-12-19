# Micrometer recorder

This Java 8 adapter reads public frozen results. It is built locally, outside the core reactor.
Install both artifacts from the repository root with JDK 25.

```sh
mvn -B -Dmaven.test.skip=true -Dmaven.javadoc.skip=true install
mvn -B -f micrometer/pom.xml clean install
```

Add the local artifact to your service alongside the library.

```xml
<dependency>
    <groupId>io.github.monadrome</groupId>
    <artifactId>parallel-in-scope-micrometer</artifactId>
    <version>0.7.0-SNAPSHOT</version>
</dependency>
```

Import [ResultMetrics](src/main/java/io/github/monadrome/parallelinscope/micrometer/ResultMetrics.java)
and supply your own registry. Register once per operation, then call `record(result)` once
before extracting values. The adapter keeps no result references and never closes the registry.
See the [counter definitions and sample](../integrations/README.en.md#count-returned-results-with-micrometer).
Run `mvn -f integrations/pom.xml clean test` for the public consumer tests.
