package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0121")
class C0121RuntimeRegistrationContractTest extends RuntimeLookupFixture {
    @Test
    @SuppressWarnings("DoNotCall") // Deliberately verify mutation fails at runtime.
    public void unknownIdsAreAbsentAndRegistrationsAreReadOnly() {
        try (ParRuntime runtime = buildRuntime()) {
            ParId unknown = ParId.of("missing");
            assertFalse(runtime.find(unknown).isPresent());
            assertThrows(IllegalArgumentException.class, () -> runtime.par(unknown));

            Map<ParId, Par> entries = runtime.pars();
            assertThrows(UnsupportedOperationException.class, () -> entries.remove(alias));
            Map.Entry<ParId, Par> head = entries.entrySet().iterator().next();
            assertThrows(UnsupportedOperationException.class, () -> head.setValue(entries.get(other)));
        }
    }
}
