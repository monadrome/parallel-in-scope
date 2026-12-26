package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0115")
class C0115CombineEmptySnapshotContractTest extends BatchSnapshotFixture {
    @Test
    void snap07CombineRejectsEmptyCopy() {
        var input = changing(List.of(1, 2), List.<Integer>of());
        assertThatThrownBy(() -> par.batch(options)
                        .map(input, this::map)
                        .combine(par, this::combine)
                        .runAll())
                .isInstanceOf(IllegalArgumentException.class);
        assertSkipped();
    }
}
