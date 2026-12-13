package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskKey;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0027")
class C0027GroupValueNameLookupContractTest {
    @Test
    void equalMemberNameReadsItsValue() {
        ParId worker = ParId.of("worker");
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime =
                ParRuntime.builder().register(worker, executor).build()) {
            Par par = runtime.par(worker);
            TaskKey<String> member = TaskKey.named("member");
            GroupValues values = runtime.group("group", Duration.ofSeconds(10))
                    .par(member, par, () -> "value")
                    .runAll()
                    .valuesOrThrow();

            assertThat(values.valueOf(new String(member.name()))).isEqualTo("value");
        } finally {
            executor.shutdownNow();
        }
    }
}
