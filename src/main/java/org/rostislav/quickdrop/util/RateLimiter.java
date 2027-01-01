package org.rostislav.quickdrop.util;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Counts attempts per key in {@value #WINDOW_SECONDS}-second windows. Keys whose window has
 * passed are dropped, so memory is bounded by the keys seen in the last two windows.
 */
public class RateLimiter {

    public static final int WINDOW_SECONDS = 60;
    private static final long WINDOW_MILLIS = WINDOW_SECONDS * 1000L;

    private final int maxAttempts;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong nextEviction = new AtomicLong();

    public RateLimiter(int maxAttempts) {
        this(maxAttempts, System::currentTimeMillis);
    }

    RateLimiter(int maxAttempts, LongSupplier clock) {
        this.maxAttempts = maxAttempts;
        this.clock = clock;
    }

    /** Records an attempt and returns whether it is within the limit. */
    public boolean tryAcquire(String key) {
        long now = clock.getAsLong();
        evictExpired(now);
        Window window = windows.compute(key, (k, current) -> current == null || current.isExpired(now)
                ? new Window(now, 1)
                : new Window(current.start, Math.min(current.attempts, maxAttempts) + 1));
        return window.attempts <= maxAttempts;
    }

    public void reset() {
        windows.clear();
    }

    int trackedKeys() {
        return windows.size();
    }

    private void evictExpired(long now) {
        long due = nextEviction.get();
        if (now >= due && nextEviction.compareAndSet(due, now + WINDOW_MILLIS)) {
            windows.values().removeIf(window -> window.isExpired(now));
        }
    }

    private record Window(long start, int attempts) {
        boolean isExpired(long now) {
            return now - start > WINDOW_MILLIS;
        }
    }
}
