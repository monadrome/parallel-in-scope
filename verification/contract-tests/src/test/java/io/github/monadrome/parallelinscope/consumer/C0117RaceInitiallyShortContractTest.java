package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0117")
class C0117RaceInitiallyShortContractTest extends BatchSnapshotFixture {
    @Test
    void snap09RaceRejectsInitiallyInsufficientInputDespiteGrowth() {
        var input = changing(List.of(1), List.of(2, 3));
        assertThatThrownBy(() -> par.batch(options).map(input, this::map).raceK(3))
                .isInstanceOf(IllegalArgumentException.class);
        assertSkipped();
    }

    @Test
    void snap12RaceAcceptsGrowthToQuorum() {
        var input = changing(List.of(1), List.of(2, 3));
        var result = par.batch(options).map(input, this::map).raceK(2);
        assertThat(result.winnerValuesOrThrow()).containsExactlyInAnyOrder(2, 3);
        assertThat(result.winnerIndices()).containsExactlyInAnyOrder(0, 1);
        assertThat(mappings.get()).isEqualTo(2);
    }
}
