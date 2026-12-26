// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs.runtime;

import io.vertx.core.Context;
import io.vertx.core.Vertx;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INTERNAL: an {@link InputStream} over an uploaded file, opened by the first read on the reading thread.
 *
 * <p>Every read blocks only the thread that calls it, on ordinary file I/O. The Vert.x event loop takes no part, so
 * a reader that is slow or holds the stream never delays other work on that loop. The file is opened lazily, so a
 * stream that is never read never opens it, and {@link #close()} releases it; a read after the close fails with an
 * {@link IOException}. The stream does not own the file: the request that received the upload deletes it when the
 * request ends.
 *
 * <p><strong>Threading:</strong> read on a thread that may block, such as a worker or a virtual thread. A read on an
 * event loop blocks that loop for the duration of the disk read and logs one warning.
 */
public final class UploadedFileInputStream extends InputStream {

    private static final Logger LOG = LoggerFactory.getLogger(UploadedFileInputStream.class);

    private final String path;

    private InputStream file;
    private boolean closed;

    /**
     * Creates a stream over a file; nothing is opened until the first read.
     *
     * @param path the path of the file to read
     */
    public UploadedFileInputStream(String path) {
        this.path = Objects.requireNonNull(path, "path");
    }

    private synchronized InputStream file() throws IOException {
        if (closed) {
            throw new IOException("Stream closed");
        }
        if (file == null) {
            // Vertx.currentContext(), not vertx.getOrCreateContext(): the latter creates an event-loop context for a
            // caller on no Vert.x thread at all, so the warning would fire precisely for correct usage. A worker
            // context is allowed: blocking is what worker threads are for.
            Context context = Vertx.currentContext();
            if (context != null && context.isEventLoopContext()) {
                LOG.warn(
                        "UploadedFileInputStream read on an event loop thread; the read blocks the event loop. "
                                + "Use a worker thread or executeBlocking(). File: {}",
                        path);
            }
            file = Files.newInputStream(Path.of(path));
        }
        return file;
    }

    @Override
    public int read() throws IOException {
        return file().read();
    }

    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, buf.length);
        return file().read(buf, off, len);
    }

    @Override
    public long skip(long n) throws IOException {
        return file().skip(n);
    }

    @Override
    public int available() throws IOException {
        return file().available();
    }

    @Override
    public void close() throws IOException {
        InputStream toClose;
        synchronized (this) {
            closed = true;
            toClose = file;
            file = null;
        }
        if (toClose != null) {
            toClose.close();
        }
    }
}
