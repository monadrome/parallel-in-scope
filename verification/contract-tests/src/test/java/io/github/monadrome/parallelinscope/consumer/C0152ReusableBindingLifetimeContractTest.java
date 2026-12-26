package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.monadrome.parallelinscope.BatchOptions;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0152")
class C0152ReusableBindingLifetimeContractTest extends BindingContractFixture {
    @Test
    void optionReuseGetsFreshOwnershipAndPreservesDefaultCleanupAccess() throws Exception {
        BatchOptions defaults = BatchOptions.timeout("reusable", LIMIT)
                .binding(a, x)
                .parallelism(2)
                .closeGrace(GRACE);
        BatchOptions revoking = defaults.revokeBindingsOnClose();
        Object first = child.batch(revoking)
                .map(List.of(1), i -> a.get())
                .runAll()
                .valuesOrThrow()
                .get(0);
        assertSame(x, first);
        try (Survivor next = new Survivor()) {
            next.start(revoking);
            assertSame(x, next.before.get(a));
            next.first.check(() -> revoked(a));
        }
        try (Survivor retained = new Survivor()) {
            retained.start(defaults);
            retained.first.check(() -> live(a, x));
        }
    }
}
