package com.jmal.clouddisk.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ShareCodeAttemptLimiterTest {
    private final AtomicLong clock = new AtomicLong();
    private final ShareCodeAttemptLimiter limiter = new ShareCodeAttemptLimiter(clock::get);

    @Test
    void lockStartsOnFifthFailureAndBlockedRequestsDoNotCompareOrExtendIt() {
        failComparisons("share", 4);
        advance(Duration.ofMinutes(3));
        failComparisons("share", 1);

        assertLocked("share");
        advance(Duration.ofMinutes(10).minusNanos(1));
        assertLocked("share");
        advance(Duration.ofNanos(1));
        assertTrue(limiter.verify("share", () -> true));
    }

    @Test
    void rollingWindowDropsOnlyFailuresAtLeastTenMinutesOld() {
        failComparisons("share", 1);
        advance(Duration.ofMinutes(9));
        failComparisons("share", 3);
        advance(Duration.ofMinutes(1));

        failComparisons("share", 2);
        assertLocked("share");
    }

    @Test
    void successClearsFailuresAndOtherSharesHaveIndependentBudgets() {
        failComparisons("share", 4);
        assertTrue(limiter.verify("share", () -> true));
        failComparisons("share", 5);
        assertLocked("share");

        failComparisons("other", 4);
        assertTrue(limiter.verify("other", () -> true));
        assertLocked("share");
    }

    @Test
    void concurrentRequestsCanMakeOnlyFiveComparisonsForTheSameShare() throws Exception {
        int workers = 12;
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger comparisons = new AtomicInteger();
        List<Future<Boolean>> results = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(workers)) {
            for (int i = 0; i < workers; i++) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return limiter.verify("share", () -> {
                        comparisons.incrementAndGet();
                        return false;
                    });
                }));
            }
            boolean allReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertTrue(allReady);
            for (Future<Boolean> result : results) {
                assertFalse(result.get(5, TimeUnit.SECONDS));
            }
        }
        assertEquals(5, comparisons.get());
        assertLocked("share");
    }

    @Test
    void cacheMaintenanceRemovesExpiredFailuresAndLocks() {
        failComparisons("failed-once", 1);
        failComparisons("locked", 5);
        advance(Duration.ofMinutes(20));
        failComparisons("recent", 1);

        Cache<?, ?> attempts = (Cache<?, ?>) ReflectionTestUtils.getField(limiter, "attempts");
        attempts.cleanUp();
        assertEquals(1, attempts.estimatedSize());
        assertTrue(attempts.asMap().containsKey("recent"));
    }

    private void failComparisons(String shareId, int count) {
        AtomicInteger comparisons = new AtomicInteger();
        for (int i = 0; i < count; i++) {
            assertFalse(limiter.verify(shareId, () -> {
                comparisons.incrementAndGet();
                return false;
            }));
        }
        assertEquals(count, comparisons.get());
    }

    private void assertLocked(String shareId) {
        assertFalse(limiter.verify(shareId, () -> fail("A locked share must skip comparison")));
    }

    private void advance(Duration duration) {
        clock.addAndGet(duration.toNanos());
    }
}
