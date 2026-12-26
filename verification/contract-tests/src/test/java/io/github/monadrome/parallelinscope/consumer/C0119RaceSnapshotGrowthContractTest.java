package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0119")
class C0119RaceSnapshotGrowthContractTest extends BatchSnapshotFixture {
    @Test
    void snap11RaceChoosesFromLargerCopy() {
        var input = changing(List.of(1, 2), List.of(5, 4, 6));
        var result = par.batch(options).map(input, this::map).raceK(2);
        assertThat(result.winnerValuesOrThrow())
                .hasSize(2)
                .doesNotHaveDuplicates()
                .isSubsetOf(List.of(5, 4, 6));
    }
}
