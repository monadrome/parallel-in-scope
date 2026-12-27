package io.github.monadrome.parallelinscope;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class TaskGroupViewsTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final TaskKey<Integer> KEY = TaskKey.named("value");

    @Test
    void freezingWithoutObserversSkipsBothViewsAndValuesAloneSkipsTheSummary() throws Exception {
        try (ParRuntime runtime = ParRuntime.builder().build();
                MockedStatic<TaskObservation> observations = mockStatic(TaskObservation.class, CALLS_REAL_METHODS);
                TaskGroup<Void> group = runtime.groupDraft("empty", TIMEOUT).submitAll()) {
            TaskGroupResult<Void> frozen = group.finish();
            observations.verifyNoInteractions();

            ListenableFuture<GroupValues> values = group.valuesFuture();
            assertThat(values.get(2, TimeUnit.SECONDS)).isSameAs(frozen.valuesOrThrow());
            observations.verify(() -> TaskObservation.of(any(), any()), never());

            TaskFuture<TaskGroupReport> view = group.convergenceFuture();
            TaskExitObservation<TaskGroupReport> summary =
                    view.completionFuture().get(2, TimeUnit.SECONDS);
            assertThat(summary.result()).isSameAs(view.get(2, TimeUnit.SECONDS));
            assertThat(summary.groupId()).isEqualTo(frozen.groupId());
        }
    }

    @Test
    void firstReadAfterFailureUsesTheOriginalReportAndCause() throws Exception {
        IllegalStateException failure = new IllegalStateException("adopted");
        SettableFuture<Integer> source = SettableFuture.create();
        try (ParRuntime runtime = ParRuntime.builder().build();
                TaskGroup<Void> group =
                        runtime.groupDraft("late", TIMEOUT).adopt(KEY, source).submitAll()) {
            source.setException(failure);
            TaskGroupResult<Void> frozen = group.finish();

            TaskFuture<TaskGroupReport> view = group.convergenceFuture();
            TaskGroupReport report = view.get(2, TimeUnit.SECONDS);
            TaskExitObservation<TaskGroupReport> summary =
                    view.completionFuture().get(2, TimeUnit.SECONDS);
            assertThat(report.termination()).isSameAs(frozen.termination());
            assertThat(summary.result()).isSameAs(report);
            assertThat(summary.failure()).isSameAs(failure);
            assertThat(summary.startTimeNanos()).isEqualTo(report.startTimeNanos());
            assertThat(summary.endTimeNanos()).isEqualTo(report.endTimeNanos());
            assertThatThrownBy(() -> group.valuesFuture().get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCause(failure);
        }
    }

    @Test
    void readersShareThePendingViewsAcrossThreadsAndSettlement() throws Exception {
        SettableFuture<Integer> source = SettableFuture.create();
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try (ParRuntime runtime = ParRuntime.builder().build();
                TaskGroup<Void> group =
                        runtime.groupDraft("shared", TIMEOUT).adopt(KEY, source).submitAll()) {
            Future<TaskFuture<TaskGroupReport>> otherReport = reader.submit(group::convergenceFuture);
            TaskFuture<TaskGroupReport> report = group.convergenceFuture();
            assertThat(otherReport.get(2, TimeUnit.SECONDS)).isSameAs(report);
            assertThat(report.isDone()).isFalse();

            Future<ListenableFuture<GroupValues>> otherValues = reader.submit(group::valuesFuture);
            ListenableFuture<GroupValues> values = group.valuesFuture();
            assertThat(otherValues.get(2, TimeUnit.SECONDS)).isSameAs(values);
            assertThat(values.cancel(true)).isFalse();
            assertThat(values.isDone()).isFalse();

            source.set(42);
            assertThat(group.finish().valuesOrThrow()).isSameAs(values.get(2, TimeUnit.SECONDS));
            assertThat(group.valuesFuture()).isSameAs(values);
            assertThat(group.convergenceFuture()).isSameAs(report);
        } finally {
            reader.shutdownNow();
        }
    }
}
