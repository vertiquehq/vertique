// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import io.vertx.core.buffer.Buffer;
import java.io.OutputStream;
import java.util.Objects;

/** Appends what is written to a {@link Buffer}, so an encode writes straight into the buffer it returns. */
final class BufferOutputStream extends OutputStream {

    private final Buffer buffer;

    BufferOutputStream(Buffer buffer) {
        this.buffer = Objects.requireNonNull(buffer, "buffer must not be null");
    }

    @Override
    public void write(int value) {
        buffer.appendByte((byte) value);
    }

    @Override
    public void write(byte[] source, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, source.length);
        buffer.appendBytes(source, offset, length);
    }
}
