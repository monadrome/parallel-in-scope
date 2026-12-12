package io.github.monadrome.parallelinscope.consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.util.concurrent.SettableFuture;
import io.github.monadrome.parallelinscope.CombinedGroupStep;
import io.github.monadrome.parallelinscope.Combiner;
import io.github.monadrome.parallelinscope.GroupStart;
import io.github.monadrome.parallelinscope.GroupStep;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Group members and the terminal capture at runAll. An adopted producer retains its earlier result.
 */
@Tag("C-0032")
class C0032GroupAdmissionContextContractTest extends ExecutionContextFixture {

    @Test
    void groupCapturesAtRunAllAndLeavesAdoptedWorkAlone() throws Exception {
        AtomicInteger submissions = new AtomicInteger();
        ExecutorService producer = intercept(command -> {
            submissions.incrementAndGet();
            command.run();
        });
        worker.submit(() -> context.set(new StringBuilder("worker"))).get(WAIT, SECONDS);
        try (ParRuntime rt = runtime(worker, producer)) {
            for (boolean inherit : List.of(false, true)) {
                rt.par(INLINE)
                        .map(
                                List.of(1),
                                ignored -> {
                                    TaskKey<String> left = TaskKey.named("left");
                                    TaskKey<String> right = TaskKey.named("right");
                                    TaskKey<String> existing = TaskKey.named("source");
                                    TaskKey<String> total = TaskKey.named("total");
                                    SettableFuture<String> source = SettableFuture.create();
                                    context.set(new StringBuilder("producer"));
                                    producer.execute(() -> source.set(stamp(0)));
                                    int before = submissions.get();
                                    context.set(new StringBuilder("declared"));
                                    GroupStart start =
                                            inherit ? rt.groupInheriting("group") : rt.group("group", BUDGET);
                                    GroupStep members = start.par(left, rt.defaultPar(), () -> stamp(1))
                                            .par(right, rt.defaultPar(), () -> stamp(2))
                                            .adopt(existing, rt.par(OTHER), source);
                                    AtomicInteger calls = new AtomicInteger();
                                    Combiner<GroupValues, String> finish = values -> {
                                        calls.incrementAndGet();
                                        return values.valueOf(left)
                                                + values.valueOf(right)
                                                + values.valueOf(existing)
                                                + stamp(3);
                                    };
                                    CombinedGroupStep<String> draft = inherit
                                            ? members.combineValues(total, rt.par(INLINE), finish)
                                            : members.combine(total, rt.par(INLINE), finish);
                                    context.set(new StringBuilder("run"));
                                    TaskGroupResult<String> result = draft.runAll();
                                    assertThat(result.terminalValueOrThrow()).isEqualTo("run1run2producer0run3");
                                    assertThat(result.resultOf(total)
                                                    .termination()
                                                    .value())
                                            .isEqualTo(result.terminalValueOrThrow());
                                    assertThat(calls.get()).isEqualTo(1);
                                    assertThat(submissions.get()).isEqualTo(before);
                                    assertThat(context.get().toString()).isEqualTo("run");
                                    assertThat(result.executionExitConfirmed()).isTrue();
                                    assertThat(result.members()).containsOnlyKeys("left", "right", "source");
                                    result.members().forEach((name, exit) -> {
                                        assertThat(exit.taskName()).isEqualTo(name);
                                        assertThat(exit.successful()).isTrue();
                                    });
                                    assertThat(result.terminal().taskName()).isEqualTo("total");
                                    assertThat(result.terminal().successful()).isTrue();
                                    return true;
                                },
                                options(1))
                        .orThrow();
            }
        }
    }
}
