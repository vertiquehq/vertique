// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import io.vertx.core.buffer.Buffer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The caller's stream exception passes through {@code encodeTo}; the profile's own streams stay wrapped. */
class Jackson2JsonProfileCodecEncodeToTest {

    private static final JsonProfileId ID = JsonProfileId.of("encode-to-test");

    /** Larger than Jackson's write buffer, so the stream is written to during serialization. */
    private static final String LARGE = "x".repeat(20_000);

    private static JsonProfileCodec profile() {
        return Jackson2JsonProfiles.of(ID, new ObjectMapper());
    }

    /** A stream that throws a given unchecked exception on every write and records close and flush calls. */
    private static final class ThrowingStream extends OutputStream {
        private final RuntimeException failure;
        private boolean closed;
        private boolean flushed;

        ThrowingStream(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public void write(int b) {
            throw failure;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            throw failure;
        }

        @Override
        public void flush() {
            flushed = true;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** A stream that throws an {@link IOException} on every write. */
    private static final class IoFailingStream extends OutputStream {
        @Override
        public void write(int b) throws IOException {
            throw new IOException("disk full");
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("disk full");
        }
    }

    /** A value whose getter throws, so serialization itself fails. */
    public static final class Exploding {
        public String getValue() {
            throw new IllegalStateException("getter failed");
        }
    }

    @Test
    @DisplayName("a small value: the stream's unchecked exception propagates as the same instance")
    void smallValuePassesStreamExceptionThrough() {
        IllegalStateException failure = new IllegalStateException("cap reached");
        ThrowingStream out = new ThrowingStream(failure);

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> profile().encodeTo("small", out));

        assertSame(failure, thrown);
    }

    @Test
    @DisplayName("a value larger than the write buffer: the stream's unchecked exception is not wrapped")
    void largeValuePassesStreamExceptionThrough() {
        IllegalStateException failure = new IllegalStateException("cap reached");
        ThrowingStream out = new ThrowingStream(failure);

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> profile().encodeTo(LARGE, out));

        assertSame(failure, thrown);
    }

    @Test
    @DisplayName("an unchecked IllegalArgumentException from the stream also passes through unchanged")
    void illegalArgumentFromStreamPassesThrough() {
        IllegalArgumentException failure = new IllegalArgumentException("stream refused");
        ThrowingStream out = new ThrowingStream(failure);

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> profile().encodeTo(LARGE, out));

        assertSame(failure, thrown);
    }

    @Test
    @DisplayName("an IOException from the stream is a JsonCodecException with the fixed message")
    void ioExceptionFromStreamIsWrapped() {
        JsonCodecException thrown =
                assertThrows(JsonCodecException.class, () -> profile().encodeTo(LARGE, new IoFailingStream()));

        assertEquals("JSON encoding failed", thrown.getMessage());
        assertInstanceOf(IOException.class, thrown.getCause());
    }

    @Test
    @DisplayName("a serializer failure is a JsonCodecException with the fixed message")
    void serializerFailureIsWrapped() {
        OutputStream sink = OutputStream.nullOutputStream();

        JsonCodecException thrown =
                assertThrows(JsonCodecException.class, () -> profile().encodeTo(new Exploding(), sink));

        assertEquals("JSON encoding failed", thrown.getMessage());
    }

    @Test
    @DisplayName("encodeTo leaves the stream open and unflushed, also when the stream throws")
    void streamStaysOpenAndUnflushed() {
        ThrowingStream out = new ThrowingStream(new IllegalStateException("cap reached"));

        assertThrows(RuntimeException.class, () -> profile().encodeTo(LARGE, out));

        assertFalse(out.closed, "closed");
        assertFalse(out.flushed, "flushed");
    }

    /** A profile whose internal buffer stream throws, through the package-private seam. */
    private static final class FailingBufferProfile extends Jackson2JsonProfileCodec {
        private final RuntimeException failure;

        FailingBufferProfile(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public JsonProfileId id() {
            return ID;
        }

        @Override
        protected ObjectMapper mapper() {
            return new ObjectMapper();
        }

        @Override
        OutputStream bufferStream(Buffer out) {
            return new ThrowingStream(failure);
        }
    }

    @Test
    @DisplayName("encode reports its own buffer stream's unchecked failure as a JsonCodecException")
    void encodeWrapsItsOwnStreamFailure() {
        UncheckedIOException failure = new UncheckedIOException(new IOException("buffer"));
        FailingBufferProfile codec = new FailingBufferProfile(failure);

        JsonCodecException thrown = assertThrows(JsonCodecException.class, () -> codec.encode(LARGE));

        assertEquals("JSON encoding failed", thrown.getMessage());
        assertTrue(causeChainContains(thrown, failure), "the stream's failure is kept in the cause chain");
    }

    private static boolean causeChainContains(Throwable thrown, Throwable expected) {
        for (Throwable t = thrown.getCause(); t != null; t = t.getCause()) {
            if (t == expected) {
                return true;
            }
        }
        return false;
    }

    @Test
    @DisplayName("encode and encodeToBytes report a serializer failure as a JsonCodecException")
    void encodeAndEncodeToBytesWrapSerializerFailure() {
        JsonProfileCodec codec = profile();

        assertEquals(
                "JSON encoding failed",
                assertThrows(JsonCodecException.class, () -> codec.encode(new Exploding()))
                        .getMessage());
        assertEquals(
                "JSON encoding failed",
                assertThrows(JsonCodecException.class, () -> codec.encodeToBytes(new Exploding()))
                        .getMessage());
    }
}
