package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0114")
class C0114CombineSnapshotGrowthContractTest extends BatchSnapshotFixture {
    @Test
    void snap06CombineUsesLargerCopyAfterTransientZero() {
        var input = changing(List.of(1), List.of(), List.of(4, 2, 4));
        var result = par.batch(options)
                .map(input, this::map)
                .combine(par, this::combine)
                .runAll();
        assertThat(result.terminalValueOrThrow()).containsExactly(4, 2, 4);
        assertThat(mappings.get()).isEqualTo(3);
        assertThat(combinations.get()).isOne();
    }
}
