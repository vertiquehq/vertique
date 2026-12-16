// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs contained instrumentation failures at most once a minute, by a fixed category only: no exception message,
 * class name or job data.
 */
final class FailureLog {

    private static final long INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    private final Logger log;
    private final LongSupplier nanoTime;
    private final AtomicLong nextAt;

    FailureLog(Class<?> owner, LongSupplier nanoTime) {
        this.log = LoggerFactory.getLogger(owner);
        this.nanoTime = nanoTime;
        this.nextAt = new AtomicLong(nanoTime.getAsLong());
    }

    void record(String category) {
        long now = nanoTime.getAsLong();
        long due = nextAt.get();
        if (now - due >= 0 && nextAt.compareAndSet(due, now + INTERVAL_NANOS)) {
            log.warn("A job metrics observation failed: {}. Further failures are not logged for a minute.", category);
        }
    }

    /** Rethrows a throwable that instrumentation must not contain. */
    @SuppressWarnings("removal")
    static void rethrowIfFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError) {
            throw (Error) failure;
        }
    }
}
