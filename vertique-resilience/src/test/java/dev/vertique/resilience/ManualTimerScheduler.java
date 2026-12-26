// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import io.vertx.core.Handler;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** Timer scheduler whose timers fire only when the test fires them, on the thread that fires them. */
final class ManualTimerScheduler implements Resilience.TimerScheduler {

    private final AtomicLong ids = new AtomicLong();
    private final Map<Long, Handler<Long>> pending = new ConcurrentHashMap<>();
    private final List<Long> cancelled = new CopyOnWriteArrayList<>();

    @Override
    public long setTimer(long delayMs, Handler<Long> handler) {
        long id = ids.incrementAndGet();
        pending.put(id, handler);
        return id;
    }

    @Override
    public boolean cancelTimer(long timerId) {
        cancelled.add(timerId);
        return pending.remove(timerId) != null;
    }

    int pendingCount() {
        return pending.size();
    }

    List<Long> cancelled() {
        return cancelled;
    }

    /** Fires every pending timer now, as timers that fell due before anything could cancel them. */
    void fireAll() {
        for (Long id : List.copyOf(pending.keySet())) {
            Handler<Long> handler = pending.remove(id);
            if (handler != null) {
                handler.handle(id);
            }
        }
    }
}
