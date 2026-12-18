package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ExecutorWaitReportTest {
    @Test
    void keepingASnapshotCannotKeepAnExecutorIdentityAlive() {
        // Check nested payloads too. A private component key once kept the supplied
        // ExecutorService reachable even after shutdown. GC timing would make a flaky oracle.
        Stream.concat(Stream.of(ExecutorWaitReport.class), Arrays.stream(ExecutorWaitReport.class.getDeclaredClasses()))
                .flatMap(type -> Arrays.stream(type.getDeclaredFields()))
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .forEach(field -> assertThat(field.getGenericType().getTypeName())
                        .as("snapshot field %s", field)
                        .doesNotContain(
                                "ExecutorIdentity", "ExecutorService", "ExecutorWaitGraph", "MultiTaskContext"));
    }
}
