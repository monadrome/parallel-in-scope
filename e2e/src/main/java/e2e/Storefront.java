package e2e;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.github.monadrome.parallelinscope.BatchCombinedResult;
import io.github.monadrome.parallelinscope.BatchOptions;
import io.github.monadrome.parallelinscope.JoinPolicy;
import io.github.monadrome.parallelinscope.Par;
import io.github.monadrome.parallelinscope.ParRuntime;
import io.github.monadrome.parallelinscope.TaskGroupResult;
import io.github.monadrome.parallelinscope.TaskKey;
import java.util.function.ToIntFunction;

/** Read-only quotes. Product names select fixed downstream paths and never become metric labels. */
final class Storefront {
    private static final int MAX_ITEMS = 8;
    private static final ImmutableMap<String, Product> CATALOG = ImmutableMap.of(
            "book", new Product("/price", "/stock"),
            "pen", new Product("/pen-price", "/pen-stock"),
            "offline", new Product("/unavailable", "/stock"));

    private final ParRuntime runtime;
    private final Par io;
    private final ToIntFunction<String> readNumber;

    Storefront(ParRuntime runtime, Par io, ToIntFunction<String> readNumber) {
        this.runtime = runtime;
        this.io = io;
        this.readNumber = readNumber;
    }

    Response handle(String path) {
        if (path.startsWith("/cart/")) {
            return cart(path.substring("/cart/".length()));
        }
        if (path.startsWith("/checkout/")) {
            return checkout(path.substring("/checkout/".length()));
        }
        return new Response(404, "unknown route");
    }

    private Response cart(String items) {
        String[] names = items.split(",", MAX_ITEMS + 1);
        if (names.length > MAX_ITEMS) {
            return new Response(400, "cart limit is " + MAX_ITEMS);
        }
        ImmutableList.Builder<String> paths = ImmutableList.builder();
        for (String name : names) {
            Product product = CATALOG.get(name);
            if (product == null) {
                return new Response(400, "invalid cart item");
            }
            paths.add(product.price);
        }
        BatchCombinedResult<Integer, String> result = io.mapAndCombine(
                paths.build(),
                readNumber::applyAsInt,
                BatchOptions.timeout("cart", MetricsApplication.TIMEOUT)
                        .parallelism(2)
                        .joinPolicy(JoinPolicy.AWAIT_ALL),
                io,
                prices -> "prices=" + prices + " total="
                        + prices.stream().mapToInt(Integer::intValue).sum());
        return result.termination().successful()
                ? new Response(200, result.terminalValueOrThrow())
                : new Response(502, "cart unavailable");
    }

    private Response checkout(String order) {
        String[] parts = order.split("/", 2);
        Product product = CATALOG.get(parts[0]);
        if (product == null || parts.length != 2 || !parts[1].matches("[1-9][0-9]?")) {
            return new Response(400, "expected product and quantity 1-99");
        }
        int quantity = Integer.parseInt(parts[1]);
        TaskKey<Integer> price = TaskKey.named("price");
        TaskKey<Integer> stock = TaskKey.named("stock");
        TaskGroupResult<Response> result = runtime.group("checkout", MetricsApplication.TIMEOUT)
                .joinPolicy(JoinPolicy.AWAIT_ALL)
                .par(price, io, () -> readNumber.applyAsInt(product.price))
                .par(stock, io, () -> readNumber.applyAsInt(product.stock))
                .combineValues(TaskKey.named("quote"), io, values -> {
                    int available = values.valueOf(stock);
                    if (quantity > available) {
                        return new Response(409, "insufficient stock available=" + available);
                    }
                    return new Response(200, "quantity=" + quantity + " total=" + quantity * values.valueOf(price));
                })
                .runAll();
        return result.termination().successful()
                ? result.terminalValueOrThrow()
                : new Response(502, "checkout unavailable");
    }

    private static final class Product {
        final String price;
        final String stock;

        Product(String price, String stock) {
            this.price = price;
            this.stock = stock;
        }
    }
}
