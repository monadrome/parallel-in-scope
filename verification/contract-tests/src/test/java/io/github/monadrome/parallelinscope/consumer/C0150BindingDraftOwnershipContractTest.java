package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.monadrome.parallelinscope.BatchStart;
import io.github.monadrome.parallelinscope.GroupStart;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.MappedBatch;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0150")
class C0150BindingDraftOwnershipContractTest extends BindingContractFixture {
    @Test
    void draftChangesRequireOwnerAndUnconsumedStart() throws Exception {
        GroupStart group = runtime.group("draft", LIMIT).binding(a, x);
        BatchStart batch = child.batch("draft", LIMIT).binding(a, y);
        children.submit(() -> {
                    assertInstanceOf(
                            IllegalStateException.class,
                            assertThrows(RuntimeException.class, () -> group.binding(a, z)));
                    assertInstanceOf(
                            IllegalStateException.class, assertThrows(RuntimeException.class, batch::inheritNone));
                })
                .get(10, TimeUnit.SECONDS);
        TaskKey<Object> key = TaskKey.named("read");
        GroupStep planned = group.par(key, parent, a::get);
        MappedBatch<Object> mapped = batch.map(List.of(1), i -> a.get());
        assertInstanceOf(IllegalStateException.class, assertThrows(RuntimeException.class, group::inheritNone));
        assertInstanceOf(IllegalStateException.class, assertThrows(RuntimeException.class, () -> batch.binding(a, z)));
        assertSame(x, planned.runAll().valuesOrThrow().valueOf(key));
        assertSame(y, mapped.runAll().valuesOrThrow().get(0));
        assertInstanceOf(IllegalStateException.class, assertThrows(RuntimeException.class, planned::runAll));
        assertInstanceOf(IllegalStateException.class, assertThrows(RuntimeException.class, () -> mapped.raceK(1)));
    }
}
