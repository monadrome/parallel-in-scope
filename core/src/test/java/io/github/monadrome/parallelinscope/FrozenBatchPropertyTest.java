package io.github.monadrome.parallelinscope;

import static com.google.common.base.Verify.verifyNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class FrozenBatchPropertyTest {
    private enum Outcome {
        VALUE(TaskTermination.Kind.SUCCESS),
        CHECKED(TaskTermination.Kind.FAILED),
        UNCHECKED(TaskTermination.Kind.FAILED),
        ERROR(TaskTermination.Kind.FAILED),
        SELF_CANCEL(TaskTermination.Kind.FAILED),
        DIRECT(TaskTermination.Kind.CANCELLED),
        CASCADE(TaskTermination.Kind.CANCELLED);

        final TaskTermination.Kind kind;

        Outcome(TaskTermination.Kind kind) {
            this.kind = kind;
        }
    }

    @Test
    void scopeAndAggregateReadsRankTheSamePositionsDifferently() {
        for (int length = 0; length <= 4; length++) {
            for (List<Outcome> word :
                    Lists.cartesianProduct(Collections.nCopies(length, ImmutableList.copyOf(Outcome.values())))) {
                checkWord(word);
            }
        }
    }

    private static void checkWord(List<Outcome> word) {
        String input = word.toString();
        List<ImmediateResult<Object>> items = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        List<CancellationReason> reasons = new ArrayList<>();
        List<TaskTermination.Kind> kinds = new ArrayList<>();
        Map<TaskTermination.Kind, Integer> counts = new EnumMap<>(TaskTermination.Kind.class);
        // An exception's type, and even its identity, cannot distinguish these two branches.
        CancellationException shared = new CancellationException();
        for (int i = 0; i < word.size(); i++) {
            Outcome label = word.get(i);
            kinds.add(label.kind);
            counts.merge(label.kind, 1, Integer::sum);
            Object value = i % 2 == 0 ? null : new Object();
            values.add(value);
            Throwable error = null;
            CancellationReason reason = null;
            switch (label) {
                case CHECKED:
                    error = new Exception();
                    break;
                case UNCHECKED:
                    error = new IllegalStateException();
                    break;
                case ERROR:
                    error = new AssertionError();
                    break;
                case SELF_CANCEL:
                    error = shared;
                    break;
                case DIRECT:
                    reason = CancellationReason.cancelledByCaller("batch");
                    error = word.contains(Outcome.SELF_CANCEL) ? shared : new CancellationException();
                    break;
                case CASCADE:
                    reason = CancellationReason.abortedByFailFast("batch");
                    error = new CancellationException();
                    break;
                case VALUE:
                    break;
            }
            errors.add(error);
            reasons.add(reason);
            if (error == null) {
                items.add(ImmediateResult.succeeded(value));
            } else if (reason == null) {
                items.add(ImmediateResult.failed(FailureCause.userCodeFailure(error)));
            } else {
                items.add(ImmediateResult.cancelled(reason, error));
            }
        }
        TaskBatchResult<Object> result =
                new TaskBatchResult<>("batch", items, Collections.nCopies(items.size(), null), Collections.emptyMap());
        int failed = kinds.indexOf(TaskTermination.Kind.FAILED);
        int cancelled = kinds.indexOf(TaskTermination.Kind.CANCELLED);
        int direct = word.indexOf(Outcome.DIRECT);
        int scopeCancellation = direct >= 0 ? direct : cancelled;
        ScopeTermination scope = result.termination();
        assertEquals(counts, result.terminationKindCounts(), input);
        assertSame(
                failed < 0 ? null : items.get(failed), result.failedTaskResult().orElse(null), input);
        assertNull(scope.failedTask(), input);
        assertSame(failed < 0 ? null : errors.get(failed), scope.failure(), input);
        assertSame(
                failed >= 0 || scopeCancellation < 0 ? null : reasons.get(scopeCancellation),
                scope.cancellationReason(),
                input);
        if (failed >= 0) {
            assertEquals(ScopeTermination.Kind.FAILED, scope.kind(), input);
            assertSame(items.get(failed).failureCause(), scope.failureCause(), input);
            checkFailure(errors.get(failed), failed, result::orThrow, input);
            checkFailure(errors.get(failed), failed, result::valuesOrThrow, input);
        } else if (cancelled >= 0) {
            assertEquals(ScopeTermination.Kind.CANCELLED, scope.kind(), input);
            assertSame(errors.get(cancelled), assertThrows(CancellationException.class, result::orThrow, input), input);
            assertSame(
                    errors.get(cancelled),
                    assertThrows(CancellationException.class, result::valuesOrThrow, input),
                    input);
        } else {
            assertTrue(scope.successful(), input);
            assertSame(result, result.orThrow(), input);
            List<Object> actual = result.valuesOrThrow();
            assertEquals(values.size(), actual.size(), input);
            for (int i = 0; i < values.size(); i++) {
                assertSame(values.get(i), actual.get(i), input);
            }
        }
    }

    private static void checkFailure(Throwable error, int index, Executable read, String input) {
        if (error instanceof RuntimeException || error instanceof Error) {
            assertSame(error, assertThrows(error.getClass(), read, input), input);
        } else {
            CompletionException thrown = assertThrows(CompletionException.class, read, input);
            assertSame(error, thrown.getCause(), input);
            assertTrue(verifyNotNull(thrown.getMessage()).contains("batch"), input);
            assertTrue(verifyNotNull(thrown.getMessage()).contains("element " + index), input);
        }
    }

    @Test
    void changingTheObservationMaskNeverChangesCountsOrThePayloads() {
        List<Integer> payload = new ArrayList<>();
        List<ImmediateResult<List<Integer>>> original = ImmutableList.of(
                ImmediateResult.succeeded(payload),
                ImmediateResult.cancelled(CancellationReason.deadlineExceeded(), new CancellationException()),
                ImmediateResult.failed(FailureCause.submissionRejected(new IllegalStateException())));
        for (int mask = 0; mask < 1 << original.size(); mask++) {
            String input = "mask=" + mask;
            List<ImmediateResult<List<Integer>>> items = new ArrayList<>(original);
            List<TaskExitObservation<List<Integer>>> observations = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                ImmediateResult<List<Integer>> item = items.get(i);
                observations.add(
                        (mask & (1 << i)) == 0
                                ? null
                                : TaskExitObservation.snapshot(
                                        "batch",
                                        null,
                                        i,
                                        1,
                                        2,
                                        3,
                                        item.termination(),
                                        item.termination().value(),
                                        item.throwable()));
            }
            List<TaskExitObservation<List<Integer>>> snapshot = new ArrayList<>(observations);
            Map<String, Integer> outstanding = new HashMap<>();
            if ((mask & 2) == 0) {
                outstanding.put("batch", 1);
            }
            TaskBatchResult<List<Integer>> frozen = new TaskBatchResult<>("batch", items, observations, outstanding);
            items.clear();
            observations.clear();
            outstanding.clear();
            payload.add(mask);
            assertEquals(original, frozen.results(), input);
            assertEquals(snapshot, frozen.completions(), input);
            assertEquals((mask & 2) != 0, frozen.executionExitConfirmed(), input);
            assertEquals(
                    (mask & 2) == 0 ? Collections.singletonMap("batch", 1) : Collections.emptyMap(),
                    frozen.unexitedExecutions(),
                    input);
            assertSame(payload, frozen.results().get(0).termination().value(), input);
            assertSame(original.get(2), frozen.failedTaskResult().orElse(null), input);
            assertEquals(
                    Map.of(
                            TaskTermination.Kind.SUCCESS,
                            1,
                            TaskTermination.Kind.FAILED,
                            1,
                            TaskTermination.Kind.CANCELLED,
                            1),
                    frozen.terminationKindCounts(),
                    input);
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> frozen.completions().clear(),
                    input);
            assertReadOnly(frozen.results(), input);
        }
    }

    @Test
    void onlyTheFirstFailureCanContributeToTheOneLineReport() {
        for (String separator : Arrays.asList("\r\n", "\n", "\u2028", "\u2029", null)) {
            MessageProbe first = new MessageProbe(separator);
            MessageProbe second = new MessageProbe("unused");
            List<ImmediateResult<Integer>> items = new ArrayList<>();
            items.add(ImmediateResult.cancelled(CancellationReason.deadlineExceeded(), new CancellationException()));
            assertFalse(report(items).contains("firstException"));
            items.add(ImmediateResult.failed(FailureCause.userCodeFailure(first)));
            items.add(ImmediateResult.failed(FailureCause.userCodeFailure(second)));
            String text = report(items);
            assertTrue(text.contains(separator == null ? MessageProbe.class.getName() : "left right"), text);
            assertFalse(text.matches("(?s).*\\R.*"), text);
            assertEquals(1, first.calls, text);
            assertEquals(0, second.calls, text);
        }
    }

    private static void assertReadOnly(List<?> list, String input) {
        assertThrows(UnsupportedOperationException.class, list::clear, input);
    }

    private static String report(List<ImmediateResult<Integer>> items) {
        return new TaskBatchResult<>("batch", items, Collections.nCopies(items.size(), null), Collections.emptyMap())
                .reportString();
    }

    private static final class MessageProbe extends RuntimeException {
        private final String separator;
        private int calls;

        MessageProbe(String separator) {
            this.separator = separator;
        }

        @Override
        public String getMessage() {
            calls++;
            if (separator == null) {
                throw new IllegalStateException();
            }
            return "left" + separator + "right";
        }
    }

    @Test
    void factoriesKeepOnlyTheirOwnPayloadsForEveryReasonAndFailureKind() {
        for (CancellationReason reason : ImmutableList.of(
                CancellationReason.cancelledByCaller(), CancellationReason.cancelledByParentScope(),
                CancellationReason.deadlineExceeded(), CancellationReason.cancelledByMember("member"),
                CancellationReason.abortedByFailFast(), CancellationReason.quorumReached("race"))) {
            ScopeTermination cancelled = ScopeTermination.cancelled(reason);
            TerminationAssertions.assertScopeCancelled(cancelled, reason.kind());
            assertSame(reason, cancelled.cancellationReason());
            assertNull(cancelled.failedTask());
        }
        Throwable original = new IllegalStateException();
        for (FailureCause cause :
                ImmutableList.of(FailureCause.userCodeFailure(original), FailureCause.submissionRejected(original))) {
            for (String name : Arrays.asList(null, "task")) {
                ScopeTermination failed = ScopeTermination.failed(cause, name);
                TerminationAssertions.assertScopeFailed(failed, cause.kind());
                assertSame(cause, failed.failureCause());
                assertSame(original, failed.failure());
                assertEquals(name, failed.failedTask());
            }
        }
    }
}
