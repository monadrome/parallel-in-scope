package e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.util.concurrent.ForwardingExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import io.github.monadrome.parallelinscope.ParId;
import io.github.monadrome.parallelinscope.ParRuntime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class CartWindowTest {
    @Test
    @Timeout(30)
    void firstFailureRefillsOnlyItsOwnSlotWhileTheSiblingIsQueued() {
        List<Runnable> handoffs = new ArrayList<>();
        ExecutorService workers = new ForwardingExecutorService() {
            private final ExecutorService delegate = MoreExecutors.newDirectExecutorService();

            @Override
            protected ExecutorService delegate() {
                return delegate;
            }

            @Override
            public void execute(Runnable command) {
                handoffs.add(command);
                if (handoffs.size() == 2) {
                    // Fail the first lookup inline. Keep all other slots occupied until the cart deadline.
                    handoffs.get(0).run();
                }
            }
        };
        ParId io = ParId.of("cart-window");
        List<String> lookups = new ArrayList<>();
        try (ParRuntime runtime = ParRuntime.builder().register(io, workers).build()) {
            Storefront shop = new Storefront(runtime, runtime.par(io), path -> {
                lookups.add(path);
                throw new IllegalStateException("price unavailable");
            });
            Response response = shop.handle("/cart/offline,book,pen,book");
            assertEquals(502, response.status);
            assertEquals(Collections.singletonList("/unavailable"), lookups);
            // Two initial handoffs and one refill. Fail-fast stops at two. An eager batch submits four.
            assertEquals(3, handoffs.size());
        } finally {
            workers.shutdownNow();
        }
    }
}
