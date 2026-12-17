// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies the default overloads of {@link InboxService} against a provider that implements only the
 * original method: each new overload fails closed before any claim, work or extraction, and the original
 * method stays usable.
 */
@DisplayName("InboxService default overloads")
class InboxServiceDefaultsTest {

    private final AtomicInteger claims = new AtomicInteger();
    private final AtomicInteger work = new AtomicInteger();
    private final AtomicInteger extractions = new AtomicInteger();
    private final SqlClient tx = mock(SqlClient.class);

    private final InboxService provider = new InboxService() {
        @Override
        public <T> Future<InboxResult<T>> processOnce(
                String messageId, String source, SqlClient client, Supplier<Future<T>> supplier) {
            claims.incrementAndGet();
            return supplier.get().map(value -> new InboxResult.Processed<>(value));
        }
    };

    private final Function<String, String> extractor = value -> {
        extractions.incrementAndGet();
        return value;
    };

    @Test
    @DisplayName("caller-owned reference overload is unsupported before any claim, work or extraction")
    void callerOwnedReferenceUnsupported() {
        Future<InboxResult<String>> result = provider.processOnce("m", "s", tx, this::runWork, extractor);

        assertUnsupported(result);
        verifyNoInteractions(tx);
    }

    @Test
    @DisplayName("managed plain overload is unsupported before any claim or work")
    void managedPlainUnsupported() {
        Future<InboxResult<String>> result = provider.<String>processOnce("m", "s", client -> runWork());

        assertUnsupported(result);
    }

    @Test
    @DisplayName("managed reference overload is unsupported before any claim, work or extraction")
    void managedReferenceUnsupported() {
        Future<InboxResult<String>> result = provider.<String>processOnce("m", "s", client -> runWork(), extractor);

        assertUnsupported(result);
    }

    @Test
    @DisplayName("the original method remains usable")
    void originalMethodUsable() {
        Future<InboxResult<String>> result = provider.processOnce("m", "s", tx, this::runWork);

        assertTrue(result.succeeded());
        assertEquals("value", result.result().value());
        assertEquals(1, claims.get());
        assertSame(null, result.result().resultId());
    }

    private Future<String> runWork() {
        work.incrementAndGet();
        return Future.succeededFuture("value");
    }

    private void assertUnsupported(Future<?> result) {
        assertTrue(result.failed(), "the overload must return a failed future");
        assertInstanceOf(UnsupportedOperationException.class, result.cause());
        assertEquals(0, claims.get(), "no claim");
        assertEquals(0, work.get(), "no work");
        assertEquals(0, extractions.get(), "no extraction");
    }
}
