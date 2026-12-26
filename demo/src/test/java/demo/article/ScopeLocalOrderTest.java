package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.ScopeStart;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** 计价覆盖币种，审计只接收链路号，统计排除租户，汇合仍能看见订单的全部输入。 */
class ScopeLocalOrderTest {
    private static final ScopeLocal<String> TENANT = ScopeLocal.named("tenant");
    private static final ScopeLocal<String> TRACE = ScopeLocal.named("trace");
    private static final ScopeLocal<String> CURRENCY = ScopeLocal.named("currency");

    // 保存键即可。每次执行都从当前订单取链路号。
    private static final TaskOptions AUDIT_INPUTS = TaskOptions.inheritTimeout().inheritOnly(TRACE);
    private static final TaskOptions STATS_INPUTS = TaskOptions.inheritTimeout().inheritExcept(TENANT);

    private static final TaskKey<List<String>> PRICES = TaskKey.named("prices");
    private static final TaskKey<String> AUDIT = TaskKey.named("audit");
    private static final TaskKey<String> STATS = TaskKey.named("stats");
    private static final TaskKey<String> ARCHIVE = TaskKey.named("archive");
    private static final TaskKey<String> RECEIPT = TaskKey.named("receipt");

    @Test
    void checkout() {
        ExecutorService orders = Executors.newFixedThreadPool(2);
        ExecutorService quotes = Executors.newFixedThreadPool(2);
        ParId orderPool = ParId.of("orders");
        ParId quotePool = ParId.of("quotes");
        try (ParRuntime runtime = ParRuntime.builder()
                .register(orderPool, orders)
                .register(quotePool, quotes)
                .build()) {
            Par order = runtime.par(orderPool);
            Par quote = runtime.par(quotePool);

            ScopeContext request = ScopeContext.empty()
                    .with(TENANT, "shop-A")
                    .with(TRACE, "incoming")
                    .with(CURRENCY, "USD");

            TaskGroupResult<String> checkout = forRequest(runtime.group("checkout", Duration.ofSeconds(5)), request)
                    .binding(TRACE, "r42")
                    .par(
                            PRICES,
                            order,
                            TaskOptions.inheritTimeout().binding(CURRENCY, "CNY"),
                            () -> quote.batchInheriting("lines")
                                    .map(Arrays.asList(12, 30), ScopeLocalOrderTest::price)
                                    .runAll()
                                    .valuesOrThrow())
                    .par(AUDIT, order, AUDIT_INPUTS, ScopeLocalOrderTest::visibleInputs)
                    .par(STATS, order, STATS_INPUTS, ScopeLocalOrderTest::visibleInputs)
                    .par(
                            ARCHIVE,
                            order,
                            TaskOptions.inheritTimeout().baseContext(request.without(TENANT)),
                            ScopeLocalOrderTest::visibleInputs)
                    .combine(
                            RECEIPT,
                            order,
                            values -> TENANT.get() + " " + CURRENCY.get() + " " + TRACE.get() + " lines="
                                    + values.valueOf(PRICES).size())
                    .runAll();

            List<String> prices = checkout.valuesOrThrow().valueOf(PRICES);
            String audit = checkout.valuesOrThrow().valueOf(AUDIT);
            String stats = checkout.valuesOrThrow().valueOf(STATS);
            String archive = checkout.valuesOrThrow().valueOf(ARCHIVE);
            String receipt = checkout.terminalValueOrThrow();
            System.out.println("prices   " + prices);
            System.out.println("audit    " + audit);
            System.out.println("stats    " + stats);
            System.out.println("archive  " + archive);
            System.out.println("receipt  " + receipt);
            System.out.println("caller   " + TENANT.find().orElse("-"));

            assertThat(prices).containsExactly("shop-A CNY 12", "shop-A CNY 30");
            assertThat(audit).isEqualTo("r42 currency=- tenant=-");
            assertThat(stats).isEqualTo("r42 currency=USD tenant=-");
            assertThat(archive).isEqualTo("incoming currency=USD tenant=-");
            assertThat(receipt).isEqualTo("shop-A USD r42 lines=2");
            assertThat(TENANT.find()).isEmpty();
        } finally {
            orders.shutdownNow();
            quotes.shutdownNow();
        }
    }

    private static <S extends ScopeStart<S>> S forRequest(S start, ScopeContext request) {
        return start.baseContext(request).closeGrace(Duration.ofMillis(50));
    }

    private static String visibleInputs() {
        return TRACE.get() + " currency=" + CURRENCY.find().orElse("-") + " tenant="
                + TENANT.find().orElse("-");
    }

    private static String price(int amount) {
        return TENANT.get() + " " + CURRENCY.get() + " " + amount;
    }
}
