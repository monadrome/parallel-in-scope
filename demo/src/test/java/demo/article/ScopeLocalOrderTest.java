package demo.article;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.ScopeContext;
import io.github.monadrome.parallelinscope.ScopeLocal;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import io.github.monadrome.parallelinscope.TaskOptions;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** 计价继承订单的租户，审计只拿链路号，汇合仍能读取组的租户。 */
class ScopeLocalOrderTest {
    private static final ScopeLocal<String> TENANT = ScopeLocal.create();
    private static final ScopeLocal<String> TRACE = ScopeLocal.create();
    private static final ScopeLocal<String> CURRENCY = ScopeLocal.create();

    private static final TaskKey<List<String>> PRICES = TaskKey.named("prices");
    private static final TaskKey<String> AUDIT = TaskKey.named("audit");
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

            ScopeContext request = ScopeContext.empty().with(TENANT, "shop-A").with(TRACE, "r42");
            TaskOptions auditOnly = TaskOptions.inheritTimeout().context(request.select(TRACE));

            TaskGroupResult<String> checkout = runtime.group("checkout", Duration.ofSeconds(5))
                    .context(request)
                    .where(CURRENCY, "USD")
                    .par(
                            PRICES,
                            order,
                            TaskOptions.inheritTimeout().where(CURRENCY, "CNY"),
                            () -> quote.map(
                                            Arrays.asList(12, 30),
                                            ScopeLocalOrderTest::price,
                                            BatchOptions.inheritTimeout("lines"))
                                    .valuesOrThrow())
                    .par(AUDIT, order, auditOnly, () -> TRACE.get() + " tenant=" + TENANT.orElse("-"))
                    .combine(
                            RECEIPT, order, values -> TENANT.get() + " " + CURRENCY.get() + " " + values.valueOf(AUDIT))
                    .runAll();

            List<String> prices = checkout.valuesOrThrow().valueOf(PRICES);
            String receipt = checkout.terminalValueOrThrow();
            System.out.println("prices   " + prices);
            System.out.println("audit    " + checkout.valuesOrThrow().valueOf(AUDIT));
            System.out.println("receipt  " + receipt);
            System.out.println("caller   " + TENANT.orElse("-"));

            assertThat(prices).containsExactly("shop-A CNY 12", "shop-A CNY 30");
            assertThat(receipt).isEqualTo("shop-A USD r42 tenant=-");
            assertThat(TENANT.bound()).isFalse();
        } finally {
            orders.shutdownNow();
            quotes.shutdownNow();
        }
    }

    private static String price(int amount) {
        return TENANT.get() + " " + CURRENCY.get() + " " + amount;
    }
}
