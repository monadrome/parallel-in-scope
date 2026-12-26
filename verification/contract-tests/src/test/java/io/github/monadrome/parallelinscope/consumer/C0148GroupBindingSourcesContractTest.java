package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.BatchRaceResult;
import io.github.monadrome.parallelinscope.GroupStart;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0148")
class C0148GroupBindingSourcesContractTest extends BindingContractFixture {
    @Test
    void groupMembersAndCombineResolveIndependentDeclarations() {
        ScopeLocal<?>[] excluded = {a, d, d, ScopeLocal.named("absent")};
        ScopeLocal<?>[] allowed = {a, b, b, d};
        TaskOptions first = TaskOptions.inheritTimeout().binding(a, y).inheritOnly(allowed);
        TaskOptions second =
                first.baseContext(ScopeContext.empty().with(d, z).with(a, x)).binding(a, z);
        allowed[1] = allowed[2] = c;
        TaskKey<ScopeContext> one = TaskKey.named("one");
        TaskKey<ScopeContext> two = TaskKey.named("two");
        TaskKey<ScopeContext> three = TaskKey.named("three");
        TaskKey<ScopeContext> end = TaskKey.named("end");
        runtime.group("root", LIMIT)
                .binding(a, x)
                .binding(b, y)
                .binding(c, z)
                .binding(d, x)
                .par(TaskKey.<Boolean>named("host"), parent, () -> {
                    GroupStart start = runtime.groupInheriting("nested")
                            .binding(a, x)
                            .binding(a, z)
                            .inheritNone()
                            .inheritExcept(excluded);
                    excluded[1] = excluded[2] = b;
                    TaskGroupResult<ScopeContext> run = start.par(one, child, first, ScopeContext::capture)
                            .par(two, child, second, ScopeContext::capture)
                            .par(three, child, ScopeContext::capture)
                            .combine(
                                    end,
                                    child,
                                    TaskOptions.inheritTimeout()
                                            .inheritNone()
                                            .binding(b, x)
                                            .inheritOnly(a, c),
                                    values -> ScopeContext.capture())
                            .runAll();
                    GroupValues members = run.valuesOrThrow();
                    ScopeContext left = java.util.Objects.requireNonNull(members.valueOf(one));
                    assertSame(y, left.get(a));
                    assertSame(y, left.get(b));
                    assertFalse(left.contains(c));
                    assertFalse(left.contains(d));
                    ScopeContext right = java.util.Objects.requireNonNull(members.valueOf(two));
                    assertSame(z, right.get(a));
                    assertSame(z, right.get(d));
                    assertFalse(right.contains(b));
                    assertFalse(right.contains(c));
                    ScopeContext plain = java.util.Objects.requireNonNull(members.valueOf(three));
                    assertSame(z, plain.get(a));
                    assertSame(y, plain.get(b));
                    assertSame(z, plain.get(c));
                    assertFalse(plain.contains(d));
                    ScopeContext combined = java.util.Objects.requireNonNull(run.terminalValueOrThrow());
                    assertSame(z, combined.get(a));
                    assertSame(x, combined.get(b));
                    assertSame(z, combined.get(c));
                    assertFalse(combined.contains(d));
                    live(a, x);
                    return true;
                })
                .runAll()
                .orThrow();
    }
}

// Each tagged class uses the same two worker pools and a fresh runtime per test.
abstract class BindingContractFixture {
    static final Duration LIMIT = Duration.ofSeconds(30);
    static final Duration GRACE = Duration.ofMillis(50);
    private final ExecutorService parents = Executors.newFixedThreadPool(2);
    final ExecutorService children = Executors.newFixedThreadPool(4);
    ParRuntime runtime;
    Par parent;
    Par child;

    final ScopeLocal<Object> a = ScopeLocal.named("same");
    final ScopeLocal<Object> b = ScopeLocal.named("same");
    final ScopeLocal<Object> c = ScopeLocal.named("third");
    final ScopeLocal<Object> d = ScopeLocal.named("fourth");
    final Object x = new Object();
    final Object y = new Object();
    final Object z = new Object();

    @BeforeEach
    void open() {
        ParId outer = ParId.of("outer");
        ParId inner = ParId.of("inner");
        runtime = ParRuntime.builder()
                .register(outer, parents)
                .register(inner, children)
                .defaultPar(outer)
                .build();
        parent = runtime.defaultPar();
        child = runtime.par(inner);
    }

    @AfterEach
    void close() throws InterruptedException {
        try {
            if (runtime != null) runtime.close();
        } finally {
            parents.shutdownNow();
            children.shutdownNow();
            assertTrue(parents.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(children.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    static void missing(ScopeLocal<Object> key) {
        assertThrows(NoSuchElementException.class, key::get);
        assertEquals(Optional.empty(), key.find());
    }

    static void live(ScopeLocal<Object> key, Object value) {
        assertSame(value, key.get());
        assertSame(value, key.find().orElseThrow());
    }

    static void revoked(ScopeLocal<Object> key) {
        assertThrows(IllegalStateException.class, key::get);
        assertThrows(IllegalStateException.class, key::find);
    }

    // A losing mapper deliberately stays in user code until each external observation.
    final class Survivor implements AutoCloseable {
        private final CountDownLatch ready = new CountDownLatch(1);
        final Checkpoint first = new Checkpoint();
        final Checkpoint second = new Checkpoint();
        volatile ScopeContext before = ScopeContext.empty();

        void start(BatchOptions options) {
            BatchRaceResult<Integer> race = child.batch(options)
                    .map(List.of(0, 1), i -> {
                        if (i == 0) {
                            await(ready);
                        } else {
                            before = ScopeContext.capture();
                            ready.countDown();
                            first.observe();
                            second.observe();
                        }
                        return i;
                    })
                    .raceK(1);
            assertEquals(List.of(0), race.winnerValuesOrThrow());
            assertFalse(race.executionExitConfirmed());
        }

        @Override
        public void close() {
            first.release.countDown();
            second.release.countDown();
        }
    }

    static final class Checkpoint {
        final CountDownLatch release = new CountDownLatch(1);
        private final CompletableFuture<Void> observed = new CompletableFuture<>();
        private Runnable assertion = () -> {};

        void check(Runnable check) throws Exception {
            assertion = check;
            release.countDown();
            observed.get(10, TimeUnit.SECONDS);
        }

        void observe() {
            try {
                await(release);
                assertion.run();
                observed.complete(null);
            } catch (Throwable failure) {
                observed.completeExceptionally(failure);
            }
        }
    }

    private static void await(CountDownLatch latch) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0) {
            try {
                if (latch.await(remaining, TimeUnit.NANOSECONDS)) return;
            } catch (InterruptedException cancellation) {
                // Deliberately finish the observation despite cancellation of the loser.
            }
        }
        throw new AssertionError("Checkpoint timed out");
    }
}
