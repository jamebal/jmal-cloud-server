package com.jmal.clouddisk.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Scheduler;
import com.github.benmanes.caffeine.cache.Ticker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

final class ShareCodeAttemptLimiter {
    private static final int MAX_FAILURES = 5;
    private static final long WINDOW_NANOS = Duration.ofMinutes(10).toNanos();

    private final Ticker ticker;
    private final Cache<String, AttemptState> attempts;

    ShareCodeAttemptLimiter() {
        this(Ticker.systemTicker());
    }

    ShareCodeAttemptLimiter(Ticker ticker) {
        this.ticker = ticker;
        attempts = Caffeine.newBuilder()
                .ticker(ticker)
                .scheduler(Scheduler.systemScheduler())
                .expireAfter(new Expiry<String, AttemptState>() {
                    @Override
                    public long expireAfterCreate(String key, AttemptState state, long now) {
                        return state.expiresAt() - now;
                    }

                    @Override
                    public long expireAfterUpdate(String key, AttemptState state, long now, long currentDuration) {
                        return expireAfterCreate(key, state, now);
                    }

                    @Override
                    public long expireAfterRead(String key, AttemptState state, long now, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    boolean verify(String shareId, BooleanSupplier codeMatches) {
        return attempts.asMap().compute(shareId, (key, state) -> {
            if (state != null && state.isLocked(ticker.read())) {
                return state;
            }
            if (codeMatches.getAsBoolean()) {
                return null;
            }

            long now = ticker.read();
            List<Long> failureTimes = new ArrayList<>(MAX_FAILURES);
            if (state != null) {
                for (long failedAt : state.failureTimes()) {
                    if (now - failedAt < WINDOW_NANOS) {
                        failureTimes.add(failedAt);
                    }
                }
            }
            failureTimes.add(now);
            if (failureTimes.size() == MAX_FAILURES) {
                return new AttemptState(List.of(), now + WINDOW_NANOS);
            }
            return new AttemptState(List.copyOf(failureTimes), now + WINDOW_NANOS);
        }) == null;
    }

    private record AttemptState(List<Long> failureTimes, long expiresAt) {
        // A state with no failure timestamps represents a lock.
        boolean isLocked(long now) {
            return failureTimes.isEmpty() && now - expiresAt < 0;
        }
    }
}
