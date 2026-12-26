package demo.article;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 普通循环在遍历 null 时失败。参数和截止时间有效时，map 将 null 集合视为空输入。 */
public class H1_NullEmptyInputTest {

    private ExecutorService pool;
    private Par par;

    @BeforeEach
    void setUp() {
        pool = Executors.newFixedThreadPool(4);
        ParRuntime config = ParRuntime.builder()
                .register(ParId.of("test-pool"), pool)
                .defaultPar(ParId.of("test-pool"))
                .build();
        par = config.defaultPar();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void vanillaExecutor_nullList_throwsNPE() {
        List<String> nullList = null;

        assertThatThrownBy(() -> {
                    List<Future<?>> futures = new ArrayList<>();
                    for (String item : nullList) { // NPE here
                        futures.add(pool.submit(() -> item.toUpperCase()));
                    }
                })
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void vanillaExecutor_emptyList_submitsNothing() {
        List<String> emptyList = Collections.emptyList();
        List<Future<?>> futures = new ArrayList<>();
        for (String item : emptyList) {
            futures.add(pool.submit(() -> item.toUpperCase()));
        }
        assertThat(futures).isEmpty();
    }

    @Test
    void parMap_nullList_returnsEmptyResult() {
        BatchOptions opts = BatchOptions.timeout("null-demo", java.time.Duration.ofMillis(5000));

        List<String> nullList = null;
        TaskBatchResult<String> result =
                par.batch(opts).map(nullList, item -> item.toUpperCase()).runAll();

        assertThat(result.results().stream()
                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                        .collect(java.util.stream.Collectors.toList()))
                .isEmpty();
        assertThat(result.terminationKindCounts()).isEmpty();
    }

    @Test
    void parMap_emptyList_returnsEmptyResult() {
        BatchOptions opts = BatchOptions.timeout("empty-demo", java.time.Duration.ofMillis(5000));

        List<String> emptyList = Collections.emptyList();
        TaskBatchResult<String> result =
                par.batch(opts).map(emptyList, item -> item.toUpperCase()).runAll();

        assertThat(result.results().stream()
                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                        .collect(java.util.stream.Collectors.toList()))
                .isEmpty();
        assertThat(result.terminationKindCounts()).isEmpty();
    }

    @Test
    void parMap_normalList_worksAsExpected() {
        BatchOptions opts = BatchOptions.timeout("normal-demo", java.time.Duration.ofMillis(5000));

        List<String> input = Arrays.asList("hello", "world", "java");
        TaskBatchResult<String> result =
                par.batch(opts).map(input, item -> item.toUpperCase()).runAll();

        assertThat(result.results().stream()
                        .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                        .collect(java.util.stream.Collectors.toList()))
                .hasSize(3);
        List<String> values = new ArrayList<>();
        for (com.google.common.util.concurrent.ListenableFuture<String> future : result.results().stream()
                .map(io.github.monadrome.parallelinscope.ImmediateResult::asFuture)
                .collect(java.util.stream.Collectors.toList())) {
            try {
                values.add(future.get());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        assertThat(values).containsExactlyInAnyOrder("HELLO", "WORLD", "JAVA");
    }
}
