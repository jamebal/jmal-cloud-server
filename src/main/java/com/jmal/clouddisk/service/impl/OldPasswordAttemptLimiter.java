package com.jmal.clouddisk.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.function.BooleanSupplier;

@Component
class OldPasswordAttemptLimiter {

    private static final int MAX_FAILURES = 5;
    private static final Duration FAILURE_WINDOW = Duration.ofMinutes(5);

    private final Cache<String, Integer> failures;

    OldPasswordAttemptLimiter() {
        this(Ticker.systemTicker());
    }

    OldPasswordAttemptLimiter(Ticker ticker) {
        failures = Caffeine.newBuilder()
                .ticker(ticker)
                // 从首次失败开始计时，后续失败或受限请求都不会延长窗口。
                .expireAfter(Expiry.creating((id, count) -> FAILURE_WINDOW))
                .build();
    }

    boolean tryVerify(String userId, BooleanSupplier verification) {
        // 检查额度、校验和记录结果按用户原子执行，避免并发请求超出额度。
        return failures.asMap().compute(userId, (id, count) -> {
            if (count != null && count >= MAX_FAILURES) {
                return count;
            }
            if (verification.getAsBoolean()) {
                return null;
            }
            return count == null ? 1 : count + 1;
        }) == null;
    }
}
