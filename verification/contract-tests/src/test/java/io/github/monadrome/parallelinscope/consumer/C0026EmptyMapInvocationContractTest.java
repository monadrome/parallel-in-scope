package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0026")
class C0026EmptyMapInvocationContractTest {
    @Test
    void nullAndEmptyInputsLeaveTheMapperUncalled() {
        ParId worker = ParId.of("worker");
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime =
                ParRuntime.builder().register(worker, executor).build()) {
            Par par = runtime.par(worker);
            AtomicInteger calls = new AtomicInteger();
            Function<Integer, Integer> mapper = ignored -> calls.incrementAndGet();
            BatchOptions options = BatchOptions.timeout("empty", Duration.ofSeconds(10));

            par.batch(options).map(null, mapper).runAll();
            par.batch(options).map(List.<Integer>of(), mapper).runAll();

            assertThat(calls.get()).isZero();
        } finally {
            executor.shutdownNow();
        }
    }
}
