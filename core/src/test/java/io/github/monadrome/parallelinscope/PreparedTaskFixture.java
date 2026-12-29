package io.github.monadrome.parallelinscope;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.Callable;

final class PreparedTaskFixture {
    final MultiTaskContext scope = PreparedStates.singleTaskScope("task");
    final ExecutionRecord record = ExecutionExitTracker.create(1).register(scope);
    final TaskExecutionContext context = new TaskExecutionContext(scope, 0, 0, record);
    final ExecutionPhaseHintFuture<Object> command;
    final Task<Object> task;

    PreparedTaskFixture(Callable<Object> body) {
        command = TaskSubmissions.prepare(context, body);
        task = Task.of(scope.name(), scope.cancellationToken(), command);
    }
}
