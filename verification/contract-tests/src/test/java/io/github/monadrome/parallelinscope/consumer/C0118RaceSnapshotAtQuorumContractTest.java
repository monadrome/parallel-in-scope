package io.github.monadrome.parallelinscope.consumer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0118")
class C0118RaceSnapshotAtQuorumContractTest extends BatchSnapshotFixture {
    @Test
    void snap10RaceAcceptsCopyExactlyAtK() {
        var input = changing(List.of(1, 2, 3), List.of(5, 4));
        var result = par.batch(options).map(input, this::map).raceK(2);
        assertThat(result.winnerValuesOrThrow()).containsExactlyInAnyOrder(5, 4);
    }
}
