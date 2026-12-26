package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A width-one direct executor completes a long refill chain with independent context copies.
 */
@Tag("C-0030")
class C0030InlineRefillProgressContractTest extends ExecutionContextFixture {

    @Test
    void inlineRefillsAreStackSafeAndIsolated() {
        List<Integer> indices = IntStream.range(0, 4096).boxed().collect(Collectors.toList());
        context.set(new StringBuilder("direct"));
        try (ParRuntime rt = runtime(direct, worker)) {
            var result =
                    rt.defaultPar().batch(options(1)).map(indices, this::stamp).runAll();
            assertThat(result.valuesOrThrow())
                    .containsExactlyElementsOf(
                            indices.stream().map(i -> "direct" + i).collect(Collectors.toList()));
            assertThat(context.get().toString()).isEqualTo("direct");
        }
    }
}
