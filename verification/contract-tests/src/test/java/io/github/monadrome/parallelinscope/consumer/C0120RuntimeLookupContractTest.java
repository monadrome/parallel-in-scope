package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0120")
class C0120RuntimeLookupContractTest extends RuntimeLookupFixture {
    @Test
    public void lookupsPreserveDeclarationOrderAndDistinctStableEntries() {
        try (ParRuntime runtime = buildRuntime()) {
            Map<ParId, Par> entries = runtime.pars();
            List<ParId> ids = List.of(first, other, alias);
            assertEquals(ids, List.copyOf(entries.keySet()));
            for (ParId id : ids) {
                Par entry = entries.get(id);
                assertEquals(id, entry.id());
                assertSame(entry, runtime.par(id));
                assertSame(entry, runtime.find(id).orElseThrow());
                assertSame(entry, runtime.pars().get(id));
            }
            assertNotSame(entries.get(first), entries.get(alias));
            assertNotSame(entries.get(first), entries.get(other));
            assertNotSame(entries.get(alias), entries.get(other));
        }
    }
}

abstract class RuntimeLookupFixture {
    final ParId first = ParId.of("zeta");
    final ParId other = ParId.of("alpha");
    final ParId alias = ParId.of("beta");
    final ExecutorService shared = Executors.newSingleThreadExecutor();
    final ExecutorService separate = Executors.newSingleThreadExecutor();

    final ParRuntime buildRuntime() {
        return ParRuntime.builder()
                .register(first, shared)
                .register(other, separate)
                .register(alias, shared)
                .defaultPar(other)
                .build();
    }

    @AfterEach
    void shutdownExecutors() {
        shared.shutdownNow();
        separate.shutdownNow();
    }
}
