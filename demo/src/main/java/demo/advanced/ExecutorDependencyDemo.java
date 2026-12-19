package demo.advanced;

import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.ExecutorDependencyReport;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskBatchResult;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 相同的 A → A 依赖，子任务能否完成取决于执行方式和可用线程。 */
public final class ExecutorDependencyDemo {
    private static final ParId A = ParId.of("A");
    static final Duration CHILD_TIMEOUT = Duration.ofSeconds(10);
    static final Duration QUEUED_TIMEOUT = Duration.ofSeconds(1);

    private ExecutorDependencyDemo() {}

    public static void main(String[] args) {
        show("直接执行", MoreExecutors.newDirectExecutorService(), CHILD_TIMEOUT);
        show("固定池，1 个线程", Executors.newFixedThreadPool(1), QUEUED_TIMEOUT);
        show("固定池，2 个线程", Executors.newFixedThreadPool(2), CHILD_TIMEOUT);
    }

    private static void show(String name, ExecutorService executor, Duration childTimeout) {
        Observation observation = observe(executor, childTimeout);
        System.out.println(name + "，子批次结果 " + observation.child.termination());
        for (ExecutorDependencyReport.Dependency edge : observation.report.dependencies()) {
            System.out.println("  依赖 " + edge.from() + " → " + edge.to());
        }
    }

    /** 每次使用独立的运行时，结束时关闭传入的示例执行器。 */
    static Observation observe(ExecutorService executor, Duration childTimeout) {
        try (ParRuntime runtime = ParRuntime.builder().register(A, executor).build()) {
            Par par = runtime.par(A);
            // 单线程池里，父任务占着唯一的线程。子批次先超时，父任务仍能返回它的结果。
            TaskBatchResult<Integer> child = par.map(
                            Collections.singletonList(1),
                            value -> par.map(
                                    Collections.singletonList(value),
                                    item -> item + 1,
                                    BatchOptions.timeout("child", childTimeout)),
                            BatchOptions.timeout("parent", Duration.ofSeconds(30)))
                    .valuesOrThrow()
                    .get(0);
            return new Observation(child, runtime.executorDependencyReport());
        } finally {
            executor.shutdownNow();
        }
    }

    /** 运行时关闭后仍可对照的子批次结果和依赖快照。 */
    static final class Observation {
        final TaskBatchResult<Integer> child;
        final ExecutorDependencyReport report;

        Observation(TaskBatchResult<Integer> child, ExecutorDependencyReport report) {
            this.child = child;
            this.report = report;
        }
    }
}
