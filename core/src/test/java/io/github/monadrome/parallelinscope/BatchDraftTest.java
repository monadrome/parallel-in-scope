package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.google.common.util.concurrent.MoreExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class BatchDraftTest {
    private static final ParId POOL = ParId.of("pool");
    private static final Duration LIMIT = Duration.ofSeconds(10);
    private static final ScopeLocal<String> TRACE = ScopeLocal.create();
    private static final ScopeLocal<String> CURRENCY = ScopeLocal.create();

    @Test
    void terminalReadsInputsDeadlineBindingsAndTtlFromTheEnclosingTask() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        TransmittableThreadLocal<String> ttl = new TransmittableThreadLocal<>();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            Par par = runtime.par(POOL);
            List<Integer> ids = new ArrayList<>(Collections.singletonList(1));
            ttl.set("declared");
            MappedBatch<String> batch = par.batchInheriting("prices")
                    .where(CURRENCY, "CNY")
                    .parallelism(1)
                    .map(ids, id -> id + "/" + TRACE.get() + "/" + CURRENCY.get() + "/" + ttl.get());

            ids.add(2);
            ttl.set("admitted");
            TaskKey<List<String>> prices = TaskKey.named("prices");
            TaskGroupResult<Void> result = runtime.group("checkout", LIMIT)
                    .where(TRACE, "order")
                    .where(CURRENCY, "USD")
                    .par(prices, par, () -> {
                        List<String> values = batch.runAll().valuesOrThrow();
                        assertThat(CURRENCY.get()).isEqualTo("USD");
                        return values;
                    })
                    .runAll();
            assertThat(result.valuesOrThrow().valueOf(prices))
                    .containsExactly("1/order/CNY/admitted", "2/order/CNY/admitted");
            assertThat(TRACE.bound()).isFalse();
            assertThatThrownBy(batch::runAll).isInstanceOf(IllegalStateException.class);
        } finally {
            ttl.remove();
            direct.shutdownNow();
        }
    }

    @Test
    void onlyValidOwnerCallsAdvanceAndAdmissionFailureConsumesTheDraft() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build()) {
            Par par = runtime.par(POOL);
            BatchStart start = par.batchInheriting("nested");
            pool.submit(() -> assertThatThrownBy(() -> start.parallelism(0)).isInstanceOf(IllegalStateException.class))
                    .get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> start.parallelism(0)).isInstanceOf(IllegalArgumentException.class);
            MappedBatch<Integer> mapped = start.map(Arrays.asList(1, 2), i -> i);
            assertThatThrownBy(() -> start.where(TRACE, "late")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> start.map(Collections.singleton(3), i -> i))
                    .isInstanceOf(IllegalStateException.class);
            pool.submit(() -> assertThatThrownBy(mapped::runAll).isInstanceOf(IllegalStateException.class))
                    .get(5, TimeUnit.SECONDS);
            assertThatThrownBy(mapped::runAll).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(mapped::runAll).isInstanceOf(IllegalStateException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void combineAdvancesWithoutReadingInputsAndUsesOneAdmission() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, pool).build();
                ParRuntime other = ParRuntime.builder().register(POOL, pool).build()) {
            Par par = runtime.par(POOL);
            List<Integer> ids = new ArrayList<>();
            MappedBatch<String> mapped =
                    par.batch("summary", LIMIT).where(TRACE, "A").map(ids, id -> TRACE.get() + id);
            assertThatThrownBy(() -> mapped.combine(other.par(POOL), values -> values.get(0)))
                    .isInstanceOf(IllegalArgumentException.class);
            CombinedBatch<String, String> combined = mapped.combine(par, values -> TRACE.get() + values);
            assertThatThrownBy(mapped::runAll).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> mapped.raceK(1)).isInstanceOf(IllegalStateException.class);
            pool.submit(() -> assertThatThrownBy(combined::runAll).isInstanceOf(IllegalStateException.class))
                    .get(5, TimeUnit.SECONDS);
            ids.add(1);
            assertThat(combined.runAll().terminalValueOrThrow()).isEqualTo("A[A1]");
            assertThatThrownBy(combined::runAll).isInstanceOf(IllegalStateException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void raceIsATerminalChoiceAndRejectsBadDeclarationsBeforeConsumption() {
        ExecutorService direct = MoreExecutors.newDirectExecutorService();
        try (ParRuntime runtime = ParRuntime.builder().register(POOL, direct).build()) {
            Par par = runtime.par(POOL);
            BatchOptions options = BatchOptions.timeout("read", LIMIT).where(TRACE, "original");
            MappedBatch<String> first =
                    par.batch(options).where(TRACE, "race").map(Collections.singleton(1), id -> TRACE.get());
            assertThatThrownBy(() -> first.raceK(0)).isInstanceOf(IllegalArgumentException.class);
            assertThat(first.raceK(1).winnerValuesOrThrow()).containsExactly("race");
            assertThatThrownBy(first::runAll).isInstanceOf(IllegalStateException.class);

            MappedBatch<String> all = par.batch(options)
                    .joinPolicy(JoinPolicy.AWAIT_ALL)
                    .map(Collections.singleton(1), id -> TRACE.get());
            assertThatThrownBy(() -> all.raceK(1)).isInstanceOf(IllegalArgumentException.class);
            assertThat(all.runAll().valuesOrThrow()).containsExactly("original");

            MappedBatch<Integer> small = par.batch(options).map(Collections.singleton(1), id -> id);
            assertThatThrownBy(() -> small.raceK(2)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(small::runAll).isInstanceOf(IllegalStateException.class);
        } finally {
            direct.shutdownNow();
        }
    }
}
