package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.List;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0151")
class C0151NestedBindingRevocationContractTest extends BindingContractFixture {
    @Test
    void nestedOwnersExpireSeparatelyAndEarlierSnapshotCanSeedAnotherRun() throws Exception {
        ScopeContext base = ScopeContext.empty().with(a, x).with(b, y).with(c, z);
        try (Survivor loser = new Survivor()) {
            runtime.group("owner", LIMIT)
                    .baseContext(base)
                    .binding(d, x)
                    .closeGrace(GRACE)
                    .revokeBindingsOnClose()
                    .par(
                            TaskKey.<Boolean>named("host"),
                            parent,
                            TaskOptions.inheritTimeout().binding(c, y),
                            () -> {
                                loser.start(BatchOptions.inheritTimeout("race")
                                        .binding(b, y)
                                        .parallelism(2)
                                        .closeGrace(GRACE)
                                        .revokeBindingsOnClose());
                                loser.first.check(() -> {
                                    live(a, x);
                                    revoked(b);
                                    live(c, y);
                                    live(d, x);
                                    ScopeContext mid = ScopeContext.capture();
                                    assertSame(x, mid.get(a));
                                    assertFalse(mid.contains(b));
                                    assertThrows(NoSuchElementException.class, () -> mid.get(b));
                                    assertSame(y, mid.get(c));
                                    assertSame(x, mid.get(d));
                                });
                                live(b, y);
                                return true;
                            })
                    .runAll()
                    .orThrow();
            loser.second.check(() -> {
                revoked(a);
                revoked(b);
                revoked(c);
                revoked(d);
                ScopeContext after = ScopeContext.capture();
                assertFalse(after.contains(a));
                assertFalse(after.contains(b));
                assertFalse(after.contains(c));
                assertFalse(after.contains(d));
            });
            assertSame(x, loser.before.get(a));
            assertSame(y, loser.before.get(b));
            assertSame(y, loser.before.get(c));
            assertSame(x, loser.before.get(d));
            assertSame(z, base.get(c));
            Object replayed = child.batch("replay", LIMIT)
                    .baseContext(loser.before)
                    .map(List.of(1), i -> b.get())
                    .runAll()
                    .valuesOrThrow()
                    .get(0);
            assertSame(y, replayed);
            missing(b);
        }
    }
}
