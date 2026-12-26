package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0116")
class C0116RaceShortSnapshotContractTest extends BatchSnapshotFixture {
    @Test
    void snap08RaceRejectsCopyBelowK() {
        var input = changing(List.of(1, 2), List.of(3));
        assertThatThrownBy(() -> par.batch(options).map(input, this::map).raceK(2))
                .isInstanceOf(IllegalArgumentException.class);
        assertSkipped();
    }
}
