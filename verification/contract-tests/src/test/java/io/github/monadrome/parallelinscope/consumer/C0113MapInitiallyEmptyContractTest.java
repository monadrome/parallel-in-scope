package io.github.monadrome.parallelinscope.consumer;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0113")
class C0113MapInitiallyEmptyContractTest extends BatchSnapshotFixture {
    @Test
    void snap05MapKeepsInitialEmptyDecision() {
        assertEmptyMap(changing(List.of(), List.of(1), List.of(1, 2)));
    }
}
