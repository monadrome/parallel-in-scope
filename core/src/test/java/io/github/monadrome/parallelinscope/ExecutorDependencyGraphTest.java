package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.util.concurrent.MoreExecutors;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Atomic recording, alias projection and cycle analysis over immutable versions. */
class ExecutorDependencyGraphTest {
    private final List<ExecutorService> executors = new ArrayList<>();
    private final ConcurrentLinkedQueue<Runnable> announcements = new ConcurrentLinkedQueue<>();

    @AfterEach
    void shutDown() {
        for (ExecutorService executor : executors) {
            executor.shutdownNow();
        }
    }

    private ExecutorIdentity executor() {
        ExecutorService executor = MoreExecutors.newDirectExecutorService();
        executors.add(executor);
        return new ExecutorIdentity(executor);
    }

    private ExecutorDependencyGraph graph(Object... identitiesAndIds) {
        ImmutableSetMultimap.Builder<ExecutorIdentity, ParId> aliases = ImmutableSetMultimap.builder();
        for (int index = 0; index < identitiesAndIds.length; index += 2) {
            aliases.put((ExecutorIdentity) identitiesAndIds[index], ParId.of((String) identitiesAndIds[index + 1]));
        }
        return new ExecutorDependencyGraph(aliases.build(), new Announcements(announcements::add));
    }

    private static List<ImmutableSet<ParId>> ids(String... names) {
        List<ImmutableSet<ParId>> ids = new ArrayList<>();
        for (String name : names) {
            ids.add(ImmutableSet.of(ParId.of(name)));
        }
        return ids;
    }

    @Test
    void aTopLevelAdmissionRecordsNothing() {
        ExecutorIdentity a = executor();
        ExecutorDependencyGraph graph = graph(a, "a");
        ExecutorDependencyReport before = graph.report();

        graph.record(null, a);

        assertThat(graph.report()).isSameAs(before);
        assertThat(graph.report().cyclicComponents()).isEmpty();
        assertThat(announcements).isEmpty();
    }

    @Test
    void aRepeatedSelfDependencyReusesTheSnapshotWithoutLogging() {
        ExecutorIdentity a = executor();
        ExecutorDependencyGraph graph = graph(a, "a");

        graph.record(a, a);
        ExecutorDependencyReport first = graph.report();
        graph.record(a, a);

        assertThat(graph.report()).isSameAs(first);
        assertThat(first.cyclicComponents()).hasSize(1);
        ExecutorDependencyReport.Component component = first.cyclicComponents().get(0);
        assertThat(component.members()).containsExactly(ImmutableSet.of(ParId.of("a")));
        assertThat(component.cycle()).containsExactly(ImmutableSet.of(ParId.of("a")));
        assertThat(component.toString()).isEqualTo("Component[members=1, cycle=1]");
        assertThat(first.dependencies()).singleElement().satisfies(edge -> {
            assertThat(edge.from()).containsExactly(ParId.of("a"));
            assertThat(edge.to()).isEqualTo(edge.from());
        });
        assertThat(announcements).isEmpty();
    }

    @Test
    void aDirectExecutorCanHaveASelfDependency() {
        ExecutorIdentity a = executor();
        ExecutorDependencyGraph graph = graph(a, "a");

        graph.record(a, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
    }

    @Test
    void waitsWithAnUnregisteredEndpointAreNotEdges() {
        ExecutorIdentity registered = executor();
        ExecutorIdentity foreign = executor();
        ExecutorDependencyGraph graph = graph(registered, "registered");

        graph.record(foreign, registered);
        graph.record(registered, foreign);
        graph.record(registered, null);
        assertThat(graph.report().dependencies()).isEmpty();

        assertThat(graph.report().cyclicComponents()).isEmpty();
    }

    @Test
    void waitsFromSeparateAdmissionsCloseOneCycleAcrossRequests() {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b");

        graph.record(a, b);
        assertThat(graph.report().cyclicComponents()).isEmpty();
        assertThat(announcements).isEmpty();
        graph.record(b, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
        ExecutorDependencyReport.Component component =
                graph.report().cyclicComponents().get(0);
        assertThat(component.members()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(component.cycle()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(component.toString()).isEqualTo("Component[members=2, cycle=2]");
        assertThat(graph.report().dependencies())
                .extracting(ExecutorDependencyReport.Dependency::from)
                .contains(ImmutableSet.of(ParId.of("b")));
        assertThat(graph.report().dependencies())
                .extracting(ExecutorDependencyReport.Dependency::to)
                .contains(ImmutableSet.of(ParId.of("a")), ImmutableSet.of(ParId.of("b")));
        assertThat(announcements).isEmpty();
    }

    @Test
    void componentsAndTheirMembersFollowRegistrationOrderNotObservationOrder() {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorIdentity c = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b", c, "c");

        graph.record(c, c);
        graph.record(b, a);
        graph.record(a, b);

        List<ExecutorDependencyReport.Component> components = graph.report().cyclicComponents();
        assertThat(components).hasSize(2);
        assertThat(components.get(0).members()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(components.get(0).cycle()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(components.get(1).members()).containsExactlyElementsOf(ids("c"));
    }

    @Test
    void theReportSummarizesBothViewsWithoutLabels() {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b");
        assertThat(graph.report()).hasToString("ExecutorDependencyReport[dependencies=0, cyclicComponents=0]");
        graph.record(a, b);
        assertThat(graph.report()).hasToString("ExecutorDependencyReport[dependencies=1, cyclicComponents=0]");

        graph.record(a, a);
        graph.record(b, b);

        assertThat(graph.report().toString()).isEqualTo("ExecutorDependencyReport[dependencies=3, cyclicComponents=2]");
    }

    @Test
    void aComponentRequiresANonEmptyCycle() {
        ImmutableList<ImmutableSet<ParId>> cycle = ImmutableList.of(ImmutableSet.of(ParId.of("a")));
        assertThatThrownBy(() -> new ExecutorDependencyReport.Component(cycle, ImmutableList.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("needs a cycle");
    }

    @Test
    void anExecutorRegisteredUnderSeveralIdsIsOneMemberCarryingEveryId() {
        ExecutorIdentity shared = executor();
        ExecutorDependencyGraph graph = graph(shared, "orders", shared, "billing");

        graph.record(shared, shared);

        ExecutorDependencyReport.Component component =
                graph.report().cyclicComponents().get(0);
        assertThat(component.members()).containsExactly(ImmutableSet.of(ParId.of("orders"), ParId.of("billing")));
        assertThat(graph.report().dependencies()).singleElement().satisfies(edge -> {
            assertThat(edge.from()).containsExactly(ParId.of("orders"), ParId.of("billing"));
            assertThat(edge.to()).isEqualTo(edge.from());
        });
        assertThat(component.toString()).isEqualTo("Component[members=1, cycle=1]");
    }

    @Test
    void oneAdmissionInstallsAllOfItsWaitsTogether() {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorIdentity c = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b", c, "c");

        List<ExecutorIdentity> awaited = Arrays.asList(b, c);
        graph.record(a, awaited.size(), awaited::get);
        graph.record(b, a);
        graph.record(c, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
        assertThat(graph.report().cyclicComponents().get(0).members()).containsExactlyElementsOf(ids("a", "b", "c"));
    }

    @Test
    void aTwoTargetWaitWithNoRecordableTargetAddsNoEdge() {
        ExecutorIdentity a = executor();
        ExecutorIdentity foreign = executor();
        ExecutorDependencyGraph graph = graph(a, "a");
        ExecutorDependencyReport before = graph.report();

        graph.record(a, foreign, null);

        assertThat(graph.report()).isSameAs(before);
        assertThat(announcements).isEmpty();
    }

    @Test
    void aTwoTargetWaitInstallsOnlyTheSecondTargetWhenTheFirstIsAlreadyKnown() {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorIdentity c = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b", c, "c");
        graph.record(a, b);

        graph.record(a, b, c);
        assertThat(graph.report().dependencies()).hasSize(2);
        graph.record(c, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
        ExecutorDependencyReport.Component component =
                graph.report().cyclicComponents().get(0);
        assertThat(component.members()).containsExactlyElementsOf(ids("a", "c"));
        assertThat(component.cycle()).containsExactlyElementsOf(ids("a", "c"));
        assertThat(component.toString()).isEqualTo("Component[members=2, cycle=2]");
        assertThat(graph.report().dependencies())
                .extracting(ExecutorDependencyReport.Dependency::from)
                .contains(ImmutableSet.of(ParId.of("c")));
        assertThat(graph.report().dependencies())
                .extracting(ExecutorDependencyReport.Dependency::to)
                .contains(ImmutableSet.of(ParId.of("a")), ImmutableSet.of(ParId.of("c")));
        assertThat(announcements).isEmpty();
    }

    @Test
    void aTwoTargetWaitInstallsOnlyTheFirstTargetWhenTheSecondIsAlreadyKnown() {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorIdentity c = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b", c, "c");
        graph.record(a, c);

        graph.record(a, b, c);
        assertThat(graph.report().dependencies()).hasSize(2);
        graph.record(b, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
        ExecutorDependencyReport.Component component =
                graph.report().cyclicComponents().get(0);
        assertThat(component.members()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(component.cycle()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(component.toString()).isEqualTo("Component[members=2, cycle=2]");
        assertThat(graph.report().dependencies())
                .extracting(ExecutorDependencyReport.Dependency::from)
                .contains(ImmutableSet.of(ParId.of("b")));
        assertThat(graph.report().dependencies())
                .extracting(ExecutorDependencyReport.Dependency::to)
                .contains(ImmutableSet.of(ParId.of("a")), ImmutableSet.of(ParId.of("b")));
        assertThat(announcements).isEmpty();
    }

    @Test
    void aTwoTargetWaitWithTwoNewTargetsInstallsBothEdges() {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorIdentity c = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b", c, "c");

        graph.record(a, b, c);
        assertThat(graph.report().dependencies()).hasSize(2);
        graph.record(b, a);
        graph.record(c, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
        ExecutorDependencyReport.Component component =
                graph.report().cyclicComponents().get(0);
        assertThat(component.members()).containsExactlyElementsOf(ids("a", "b", "c"));
        assertThat(component.cycle()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(announcements).isEmpty();
    }

    @Test
    void aTwoTargetWaitOnTheSameExecutorTwiceRecordsOneDependency() {
        ExecutorIdentity a = executor();
        ExecutorDependencyGraph graph = graph(a, "a");

        graph.record(a, a, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
        ExecutorDependencyReport.Component component =
                graph.report().cyclicComponents().get(0);
        assertThat(component.members()).containsExactlyElementsOf(ids("a"));
        assertThat(component.cycle()).containsExactlyElementsOf(ids("a"));
        assertThat(component.toString()).isEqualTo("Component[members=1, cycle=1]");
        assertThat(graph.report().dependencies()).singleElement().satisfies(edge -> {
            assertThat(edge.from()).containsExactly(ParId.of("a"));
            assertThat(edge.to()).isEqualTo(edge.from());
        });
        assertThat(announcements).isEmpty();
    }

    @Test
    void mergedComponentsKeepAllSelfEdgesOutsideTheRepresentativeCycle() {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b");

        graph.record(a, a);
        graph.record(b, b);
        assertThat(graph.report().cyclicComponents()).hasSize(2);
        assertThat(announcements).isEmpty();

        graph.record(a, b);
        assertThat(announcements).isEmpty();
        graph.record(b, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
        ExecutorDependencyReport.Component merged =
                graph.report().cyclicComponents().get(0);
        assertThat(merged.members()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(merged.cycle()).containsExactlyElementsOf(ids("a", "b"));
        assertThat(announcements).isEmpty();
        assertThat(graph.report().dependencies())
                .hasSize(4)
                .filteredOn(edge -> edge.from().equals(edge.to()))
                .hasSize(2);
    }

    @Test
    void aCompleteGraphReportsOneComponentInsteadOfEnumeratingItsCycles() {
        List<ExecutorIdentity> pools = new ArrayList<>();
        List<Object> registrations = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            ExecutorIdentity pool = executor();
            pools.add(pool);
            registrations.add(pool);
            registrations.add("p" + index);
        }
        ExecutorDependencyGraph graph = graph(registrations.toArray());

        ExecutorIdentity first = pools.get(0);
        graph.record(first, pools.size() - 1, pools::get);
        for (ExecutorIdentity from : pools.subList(1, pools.size())) {
            graph.record(from, pools.size(), pools::get);
        }
        ExecutorDependencyReport before = graph.report();
        graph.record(first, pools.get(pools.size() - 1));

        assertThat(before.dependencies()).hasSize(143);
        assertThat(graph.report().dependencies()).hasSize(144);
        assertThat(graph.report().dependencies())
                .filteredOn(edge -> edge.from().contains(ParId.of("p0")))
                .extracting(ExecutorDependencyReport.Dependency::to)
                .doesNotHaveDuplicates()
                .hasSize(12);
        assertThat(graph.report().cyclicComponents()).hasSize(1);
        assertThat(graph.report().cyclicComponents().get(0).members()).hasSize(12);
        assertThat(graph.report().cyclicComponents().get(0).cycle()).hasSize(2);
    }

    @Test
    void anAnnouncementRejectedAfterShutdownDoesNotFailTheAdmission() {
        ExecutorIdentity a = executor();
        ExecutorDependencyGraph graph =
                new ExecutorDependencyGraph(ImmutableSetMultimap.of(a, ParId.of("a")), new Announcements(command -> {
                    throw new RejectedExecutionException("shut down");
                }));

        graph.record(a, 1, index -> {
            throw new IllegalStateException("broken target");
        });
        assertThat(graph.report().dependencies()).isEmpty();
        graph.record(a, a);

        assertThat(graph.report().cyclicComponents()).hasSize(1);
    }

    @Test
    void aFailingLogHandlerIsContainedInsideTheAnnouncement() {
        ExecutorIdentity a = executor();
        ExecutorDependencyGraph graph = graph(a, "a");
        Logger logger = Logger.getLogger("io.github.monadrome.parallelinscope.ExecutorWaitGraph");
        List<LogRecord> records = new ArrayList<>();
        Handler failing = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
                throw new IllegalStateException("handler failure");
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        boolean parents = logger.getUseParentHandlers();
        Level previousLevel = logger.getLevel();
        logger.addHandler(failing);
        logger.setUseParentHandlers(false);
        try {
            logger.setLevel(Level.WARNING);
            graph.record(a, 1, index -> {
                throw new IllegalStateException("broken target");
            });
            assertThat(announcements).hasSize(1);
            announcements.remove().run();
            assertThat(records)
                    .singleElement()
                    .satisfies(record -> assertThat(record.getLevel()).isEqualTo(Level.WARNING));
            assertThat(graph.report().dependencies()).isEmpty();
        } finally {
            logger.removeHandler(failing);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(parents);
        }
    }

    @Test
    void concurrentAdmissionsClosingOneRingNeitherLoseAnEdgeNorLogACycle() throws Exception {
        int ring = 6;
        for (int round = 0; round < 200; round++) {
            announcements.clear();
            List<ExecutorIdentity> pools = new ArrayList<>();
            List<Object> registrations = new ArrayList<>();
            for (int index = 0; index < ring; index++) {
                ExecutorIdentity pool = executor();
                pools.add(pool);
                registrations.add(pool);
                registrations.add("r" + index);
            }
            ExecutorDependencyGraph graph = graph(registrations.toArray());
            CyclicBarrier start = new CyclicBarrier(ring);
            List<Thread> threads = new ArrayList<>();
            for (int index = 0; index < ring; index++) {
                ExecutorIdentity from = pools.get(index);
                ExecutorIdentity to = pools.get((index + 1) % ring);
                Thread thread = new Thread(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                    graph.record(from, to);
                });
                threads.add(thread);
                thread.start();
            }
            for (Thread thread : threads) {
                thread.join(TimeUnit.SECONDS.toMillis(5));
                assertThat(thread.isAlive()).isFalse();
            }
            assertThat(graph.report().cyclicComponents()).hasSize(1);
            assertThat(graph.report().cyclicComponents().get(0).cycle()).hasSize(ring);
            assertThat(graph.report().dependencies()).hasSize(ring);
            assertThat(announcements).isEmpty();
            shutDown();
            executors.clear();
        }
    }

    @Test
    void concurrentAdmissionsOfOneWaitInstallItOnce() throws Exception {
        ExecutorIdentity a = executor();
        ExecutorDependencyGraph graph = graph(a, "a");
        int threads = 8;
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Thread> started = new ArrayList<>();
        for (int index = 0; index < threads; index++) {
            Thread thread = new Thread(() -> {
                try {
                    start.await(5, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                graph.record(a, 1, ignored -> a);
            });
            started.add(thread);
            thread.start();
        }
        for (Thread thread : started) {
            thread.join(TimeUnit.SECONDS.toMillis(5));
        }

        assertThat(graph.report().cyclicComponents()).hasSize(1);
        assertThat(announcements).isEmpty();
        assertThat(graph.report().dependencies()).hasSize(1);
        assertThat(ImmutableList.copyOf(graph.report().cyclicComponents().get(0).cycle()))
                .containsExactly(ImmutableSet.of(ParId.of("a")));
    }

    @Test
    void aFailureWhileReadingOneAdmissionDoesNotEscapeRecording() {
        ExecutorIdentity a = executor();
        ExecutorDependencyGraph graph = graph(a, "a");
        ExecutorDependencyReport before = graph.report();

        graph.record(a, 2, index -> {
            if (index == 0) {
                return a;
            }
            throw new IllegalStateException("broken source");
        });

        assertThat(graph.report()).isSameAs(before);
        assertThat(before.dependencies()).isEmpty();
        assertThat(announcements).hasSize(1);
    }

    @Test
    void aStaleGroupWriterRetriesWithoutPublishingAPrefixOrLosingAConcurrentEdge() throws Exception {
        ExecutorIdentity a = executor();
        ExecutorIdentity b = executor();
        ExecutorIdentity c = executor();
        ExecutorIdentity d = executor();
        ExecutorDependencyGraph graph = graph(a, "a", b, "b", c, "c", d, "d");
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        ExecutorService writer = Executors.newSingleThreadExecutor();
        executors.add(writer);
        AtomicInteger reads = new AtomicInteger();
        Future<?> update = writer.submit(() -> graph.record(a, 4, index -> {
            reads.incrementAndGet();
            if (index == 0) {
                return b;
            }
            reading.countDown();
            SettleSignallingExecutor.await(proceed);
            return index == 1 ? c : index == 2 ? d : null;
        }));
        try {
            SettleSignallingExecutor.await(reading);
            ExecutorDependencyReport before = graph.report();
            assertThat(before.dependencies()).isEmpty();
            graph.record(a, b, a);
            ExecutorDependencyReport during = graph.report();
            assertThat(during.dependencies()).hasSize(2);
            proceed.countDown();
            // B has become redundant. C and D are both fresh and must appear together.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!update.isDone() && System.nanoTime() - deadline < 0) {
                assertThat(graph.report().dependencies().size()).isIn(2, 4);
                Thread.yield();
            }
            update.get(5, TimeUnit.SECONDS);
            assertThat(graph.report().dependencies())
                    .extracting(ExecutorDependencyReport.Dependency::to)
                    .containsExactlyInAnyOrderElementsOf(ids("a", "b", "c", "d"));
            assertThat(reads).hasValue(4);
            assertThat(before.dependencies()).isEmpty();
            assertThat(during.dependencies()).hasSize(2);
            assertThat(announcements).isEmpty();
        } finally {
            proceed.countDown();
        }
    }

    @Test
    void aLongChainHasNoCycleUntilItsLastTwoNodesCanReachEachOther() {
        // Build the input once to exercise large-report analysis independently of the cost
        // of copying thousands of successive graph versions during admission.
        int count = 6500;
        List<ExecutorIdentity> chain = new ArrayList<>();
        ImmutableSetMultimap.Builder<ExecutorIdentity, ParId> aliases = ImmutableSetMultimap.builder();
        ImmutableMap.Builder<ExecutorIdentity, ImmutableSet<ExecutorIdentity>> edges = ImmutableMap.builder();
        for (int i = 0; i < count; i++) {
            ExecutorIdentity node = executor();
            chain.add(node);
            aliases.put(node, ParId.of("e" + i));
            if (i > 0) {
                edges.put(chain.get(i - 1), ImmutableSet.of(node));
            }
        }
        ExecutorDependencyGraph graph =
                new ExecutorDependencyGraph(aliases.build(), new Announcements(announcements::add));
        ExecutorDependencyReport acyclic = graph.analyze(edges.build());
        assertThat(acyclic.dependencies()).hasSize(count - 1);
        assertThat(acyclic.cyclicComponents()).isEmpty();

        edges.put(chain.get(count - 1), ImmutableSet.of(chain.get(count - 2)));
        ExecutorDependencyReport cyclic = graph.analyze(edges.build());
        assertThat(cyclic.cyclicComponents())
                .singleElement()
                .satisfies(
                        component -> assertThat(component.members()).containsExactlyElementsOf(ids("e6498", "e6499")));
        assertThat(acyclic.cyclicComponents()).isEmpty();
    }
}
