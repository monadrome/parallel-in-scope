package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.util.concurrent.Futures;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GroupValuesTest {
    @ParameterizedTest
    @ValueSource(ints = {2, 31, 32, 128})
    void lookupsPreserveDeclarationOrderNullsAndKeyIdentity(int size) {
        try (ParRuntime runtime = ParRuntime.builder().build()) {
            List<TaskKey<Integer>> keys = new ArrayList<>();
            TaskKey<Integer> first = TaskKey.named("Aa");
            keys.add(first);
            GroupStep group =
                    runtime.group("lookup", Duration.ofSeconds(10)).adopt(first, Futures.immediateFuture(null));
            for (int i = 1; i < size; i++) {
                // "BB" and "Aa" have the same String hash.
                TaskKey<Integer> key = TaskKey.named(i == 1 ? "BB" : "member-" + i);
                keys.add(key);
                group = group.adopt(key, Futures.immediateFuture(i));
            }

            GroupValues values = group.runAll().valuesOrThrow();
            assertThat(values.size()).isEqualTo(size);
            for (int i = 0; i < size; i++) {
                TaskKey<Integer> key = keys.get(i);
                Integer expected = i == 0 ? null : i;
                assertThat(values.valueAt(i)).isEqualTo(expected);
                assertThat(values.valueOf(new String(key.name()))).isEqualTo(expected);
                assertThat(values.valueOf(key)).isEqualTo(expected);
            }
            assertThatThrownBy(() -> values.valueOf(TaskKey.named("Aa"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> values.valueOf(TaskKey.named("missing")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> values.valueOf("missing")).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
