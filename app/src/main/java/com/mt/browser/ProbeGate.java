package com.mt.browser;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Per-host concurrency gate for media probes.
 *
 * <p>The probe pool has several threads so one slow server cannot block every
 * probe, but without a cap that same slow host could still occupy all of them.
 * At most {@link #MAX_PER_HOST} probes per host run at once; extra work for a
 * busy host waits in a bounded pending queue and is promoted as slots free up,
 * while probes for other hosts start immediately.
 *
 * <p>Pure logic (executor injected) so the fairness rules are unit-testable.
 */
final class ProbeGate {

    static final int MAX_PER_HOST = 2;
    static final int MAX_PENDING = 64;

    private final Executor executor;
    private final Map<String, Integer> activeByHost = new HashMap<>();
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();

    private static final class Pending {
        final String host;
        final Runnable work;

        Pending(@NonNull String host, @NonNull Runnable work) {
            this.host = host;
            this.work = work;
        }
    }

    ProbeGate(@NonNull Executor executor) {
        this.executor = executor;
    }

    /**
     * Runs {@code work} now if its host has a free slot, else queues it.
     *
     * @return false only when the pending queue is full and the work was dropped;
     *         callers that owe a callback must handle that case.
     */
    synchronized boolean submit(@Nullable String host, @NonNull Runnable work) {
        String key = host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
        if (activeCountLocked(key) < MAX_PER_HOST) {
            startLocked(key, work);
            return true;
        }
        if (pending.size() >= MAX_PENDING) {
            return false;
        }
        pending.addLast(new Pending(key, work));
        return true;
    }

    private int activeCountLocked(@NonNull String host) {
        Integer count = activeByHost.get(host);
        return count == null ? 0 : count;
    }

    private void startLocked(@NonNull String host, @NonNull Runnable work) {
        activeByHost.put(host, activeCountLocked(host) + 1);
        try {
            executor.execute(() -> {
                try {
                    work.run();
                } finally {
                    finish(host);
                }
            });
        } catch (RuntimeException rejected) {
            // Pool shut down / saturated: free the slot and drop the work.
            finish(host);
        }
    }

    private synchronized void finish(@NonNull String host) {
        int count = activeCountLocked(host) - 1;
        if (count <= 0) {
            activeByHost.remove(host);
        } else {
            activeByHost.put(host, count);
        }
        // Promote queued work whose host now has a free slot. Scan the whole
        // queue (bounded at 64) so a busy host at the head cannot starve others.
        List<Pending> promote = new ArrayList<>();
        java.util.Iterator<Pending> it = pending.iterator();
        while (it.hasNext()) {
            Pending next = it.next();
            if (activeCountLocked(next.host) < MAX_PER_HOST) {
                it.remove();
                activeByHost.put(next.host, activeCountLocked(next.host) + 1);
                promote.add(next);
            }
        }
        for (Pending next : promote) {
            try {
                executor.execute(() -> {
                    try {
                        next.work.run();
                    } finally {
                        finish(next.host);
                    }
                });
            } catch (RuntimeException rejected) {
                finish(next.host);
            }
        }
    }

    /** Test/diagnostic hooks. */
    synchronized int pendingCount() {
        return pending.size();
    }

    synchronized int activeCount(@Nullable String host) {
        return activeCountLocked(host == null ? "" : host.toLowerCase(java.util.Locale.ROOT));
    }
}
