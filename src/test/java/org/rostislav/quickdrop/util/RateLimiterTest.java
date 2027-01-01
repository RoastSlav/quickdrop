package org.rostislav.quickdrop.util;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimiterTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final RateLimiter limiter = new RateLimiter(3, now::get);

    @Test
    void limitAppliesUntilTheWindowPasses() {
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("a"));
        }
        assertFalse(limiter.tryAcquire("a"));
        assertTrue(limiter.tryAcquire("b"));

        now.addAndGet(60_000);
        assertFalse(limiter.tryAcquire("a"));

        now.addAndGet(1);
        assertTrue(limiter.tryAcquire("a"));
    }

    @Test
    void expiredKeysAreDropped() {
        for (int i = 0; i < 100; i++) {
            limiter.tryAcquire("key-" + i);
        }
        assertEquals(100, limiter.trackedKeys());

        now.addAndGet(60_001);
        limiter.tryAcquire("late");

        assertEquals(1, limiter.trackedKeys());
    }
}
