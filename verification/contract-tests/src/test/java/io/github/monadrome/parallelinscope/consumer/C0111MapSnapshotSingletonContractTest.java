package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0111")
class C0111MapSnapshotSingletonContractTest extends BatchSnapshotFixture {
    @Test
    void snap02MapShrinksToOneTask() {
        var input = changing(List.of(1, 2, 3), List.of(7));
        assertThat(par.batch(options).map(input, this::map).runAll().valuesOrThrow())
                .containsExactly(7);
        assertThat(mappings.get()).isOne();
    }
}
