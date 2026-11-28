// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.json.JsonProfileId;
import io.vertx.core.buffer.Buffer;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Decoding a {@link Buffer} must not copy its content out through {@code getBytes()}. */
class BufferDecodeNoCopyTest {

    public record Rec(String itemName, int itemCount) {}

    @Test
    @DisplayName("decode(Buffer, Type) reads the buffer without calling the copying getBytes()")
    void decodeNeverCallsGetBytes() {
        // Given: a buffer whose no-argument getBytes() fails and records the call, all else delegating.
        Buffer real = Buffer.buffer("{\"itemName\":\"a\",\"itemCount\":1}");
        AtomicBoolean getBytesCalled = new AtomicBoolean();
        Buffer guarded = (Buffer) Proxy.newProxyInstance(
                Buffer.class.getClassLoader(), new Class<?>[] {Buffer.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getBytes") && method.getParameterCount() == 0) {
                        getBytesCalled.set(true);
                        throw new AssertionError("Buffer.getBytes() must not be called");
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        Jackson2JsonProfileCodec codec = Jackson2JsonProfiles.of(JsonProfileId.of("no-copy"), new ObjectMapper());

        // When: the buffer is decoded.
        Rec decoded = codec.decode(guarded, Rec.class);

        // Then: the value is right and the copying accessor was never reached.
        assertEquals(new Rec("a", 1), decoded);
        assertFalse(getBytesCalled.get(), "decode copied the buffer through getBytes()");
    }
}
