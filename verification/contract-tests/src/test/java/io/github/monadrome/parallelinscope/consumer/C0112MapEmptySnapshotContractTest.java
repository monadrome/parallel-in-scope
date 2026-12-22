package io.github.monadrome.parallelinscope.consumer;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0112")
class C0112MapEmptySnapshotContractTest extends BatchSnapshotFixture {
    @Test
    void snap03MapSkipsEmptyCopy() {
        assertEmptyMap(changing(List.of(1), List.of()));
    }
}
