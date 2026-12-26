package io.github.monadrome.parallelinscope.consumer;

import com.google.common.util.concurrent.ListenableFutureTask;
import io.github.monadrome.parallelinscope.CombinedGroupStep;
import io.github.monadrome.parallelinscope.GroupValues;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("C-0145")
class C0145GroupInputIsolationContractTest extends ScopedBatchFixture {
    @Test
    void membersAdoptionAndCombineObserveTheirOwnInputs() throws Exception {
        runInRuntime((p, child, pool) -> members(p, pool));
    }

    private static void members(Par p, ExecutorService pool) {
        ScopeLocal<String> a = ScopeLocal.named("a"), b = ScopeLocal.named("b");
        ScopeLocal<?>[] keys = {a};
        TaskOptions filter = TaskOptions.inheritTimeout().inheritOnly(keys);
        keys[0] = b;
        TaskKey<String> changed = TaskKey.named("changed"), filtered = TaskKey.named("filtered");
        TaskKey<String> plain = TaskKey.named("plain"), adopted = TaskKey.named("adopted");
        TaskKey<String> terminal = TaskKey.named("terminal");
        ListenableFutureTask<String> external = ListenableFutureTask.create(
                () -> a.find().orElse("outside") + b.find().orElse("-"));
        CombinedGroupStep<String> group = p.runtime()
                .group("members", LIMIT)
                .binding(a, "A")
                .binding(b, "B")
                .par(
                        changed,
                        p,
                        TaskOptions.inheritTimeout().binding(a, "X").inheritExcept(b),
                        () -> a.get() + b.find().orElse("-"))
                .par(filtered, p, filter, () -> a.find().orElse("-") + b.find().orElse("-"))
                .par(plain, p, () -> a.get() + b.get())
                .adopt(adopted, external)
                .combine(
                        terminal,
                        p,
                        TaskOptions.inheritTimeout().inheritNone().binding(b, "Y"),
                        values -> a.find().orElse("-") + b.get());
        pool.execute(external);
        TaskGroupResult<String> result = group.runAll();
        GroupValues members = result.valuesOrThrow();
        eq("X-", members.valueOf(changed));
        eq("A-", members.valueOf(filtered));
        eq("AB", members.valueOf(plain));
        eq("outside-", members.valueOf(adopted));
        eq("-Y", result.terminalValueOrThrow());
    }
}
