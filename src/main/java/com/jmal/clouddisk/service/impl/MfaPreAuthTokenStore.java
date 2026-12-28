package com.jmal.clouddisk.service.impl;

import cn.hutool.core.text.CharSequenceUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
class MfaPreAuthTokenStore {

    enum Purpose { VERIFY, INIT_ENROLL }

    private static final int MAX_FAILURES = 5;
    private static final Duration TOKEN_TTL = Duration.ofMinutes(5);

    private final SecureRandom random = new SecureRandom();
    private final Ticker ticker;
    private final Cache<String, Entry> tokens;

    MfaPreAuthTokenStore() {
        this(Ticker.systemTicker());
    }

    MfaPreAuthTokenStore(Ticker ticker) {
        this.ticker = ticker;
        this.tokens = Caffeine.newBuilder()
                .ticker(ticker)
                .expireAfter(Expiry.creating((key, entry) -> TOKEN_TTL))
                .maximumSize(10_000)
                .build();
    }

    String issue(String username, String passwordHash, Purpose purpose) {
        if (purpose == null || CharSequenceUtil.hasBlank(username, passwordHash)) {
            throw new IllegalArgumentException("username, passwordHash, and purpose must not be blank");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tokens.put(token, new Entry(username, passwordHash, purpose, ticker.read(), 0));
        return token;
    }

    boolean hasActiveToken(String token, String username, Purpose expectedPurpose) {
        if (expectedPurpose == null || CharSequenceUtil.hasBlank(token, username)) {
            return false;
        }
        Entry entry = tokens.getIfPresent(token);
        return entry != null && !isExpired(entry) && entry.matches(username, expectedPurpose);
    }

    boolean tryConsume(String token, String username, Purpose expectedPurpose, String currentPasswordHash,
                       BooleanSupplier verification) {
        if (expectedPurpose == null || CharSequenceUtil.hasBlank(token, username, currentPasswordHash)) {
            return false;
        }

        AtomicBoolean consumed = new AtomicBoolean();
        tokens.asMap().compute(token, (key, entry) -> {
            if (entry == null || isExpired(entry)) {
                return null;
            }
            if (!entry.matches(username, expectedPurpose)) {
                return entry;
            }
            if (!MessageDigest.isEqual(entry.passwordHash().getBytes(UTF_8), currentPasswordHash.getBytes(UTF_8))
                    || entry.failedAttempts() >= MAX_FAILURES) {
                return null;
            }
            if (verification.getAsBoolean()) {
                consumed.set(true);
                return null;
            }

            int failures = entry.failedAttempts() + 1;
            return failures >= MAX_FAILURES ? null
                    : new Entry(entry.username(), entry.passwordHash(), entry.purpose(), entry.createdAtNanos(), failures);
        });
        return consumed.get();
    }

    void invalidateIfMatches(String token, String username, Purpose expectedPurpose) {
        if (expectedPurpose == null || CharSequenceUtil.hasBlank(token, username)) {
            return;
        }
        tokens.asMap().computeIfPresent(token, (key, entry) -> entry.matches(username, expectedPurpose) ? null : entry);
    }

    void cleanUp() {
        tokens.cleanUp();
    }

    long estimatedSize() {
        return tokens.estimatedSize();
    }

    private boolean isExpired(Entry entry) {
        return ticker.read() - entry.createdAtNanos() >= TOKEN_TTL.toNanos();
    }

    private record Entry(String username, String passwordHash, Purpose purpose, long createdAtNanos,
                         int failedAttempts) {

        boolean matches(String username, Purpose purpose) {
            return this.username.equals(username) && this.purpose == purpose;
        }
    }
}
