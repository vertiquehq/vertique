// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import io.vertx.core.buffer.Buffer;
import java.io.InputStream;
import java.util.Objects;

/**
 * Reads a {@link Buffer} in chunks through its public range copy, so a decode never materializes the whole
 * content as one array. The buffer is neither modified nor retained past the read.
 */
final class BufferInputStream extends InputStream {

    private final Buffer buffer;
    private final int end;
    private int position;

    BufferInputStream(Buffer buffer) {
        this.buffer = Objects.requireNonNull(buffer, "buffer must not be null");
        this.end = buffer.length();
    }

    @Override
    public int read() {
        return position < end ? buffer.getByte(position++) & 0xFF : -1;
    }

    @Override
    public int read(byte[] target, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, target.length);
        if (length == 0) {
            return 0;
        }
        if (position >= end) {
            return -1;
        }
        int count = Math.min(length, end - position);
        buffer.getBytes(position, position + count, target, offset);
        position += count;
        return count;
    }

    @Override
    public int available() {
        return end - position;
    }
}
