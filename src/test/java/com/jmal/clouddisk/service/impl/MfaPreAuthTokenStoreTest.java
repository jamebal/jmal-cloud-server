package com.jmal.clouddisk.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static com.jmal.clouddisk.service.impl.MfaPreAuthTokenStore.Purpose.INIT_ENROLL;
import static com.jmal.clouddisk.service.impl.MfaPreAuthTokenStore.Purpose.VERIFY;
import static org.junit.jupiter.api.Assertions.*;

class MfaPreAuthTokenStoreTest {

    private static final String USERNAME = "alice";
    private static final String PASSWORD_HASH = "current-password-hash";
    private static final long TTL_NANOS = Duration.ofMinutes(5).toNanos();

    private final AtomicLong ticker = new AtomicLong();
    private final MfaPreAuthTokenStore tokens = new MfaPreAuthTokenStore(ticker::get);

    @Test
    void issuesUniqueOpaqueTokensWith32RandomBytes() {
        String token = issueVerifyToken();
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
        assertEquals(32, Base64.getUrlDecoder().decode(token).length);
        assertNotEquals(token, issueVerifyToken());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t"})
    void rejectsBlankOrNullIssueParameters(String blank) {
        assertThrows(IllegalArgumentException.class, () -> tokens.issue(blank, PASSWORD_HASH, VERIFY));
        assertThrows(IllegalArgumentException.class, () -> tokens.issue(USERNAME, blank, VERIFY));
        assertThrows(IllegalArgumentException.class, () -> tokens.issue(USERNAME, PASSWORD_HASH, null));
    }

    @Test
    void hasActiveTokenPerformsReadOnlyPrecheckWithoutModifyingState() {
        String token = issueVerifyToken();
        assertTrue(tokens.hasActiveToken(token, USERNAME, VERIFY));
        assertFalse(tokens.hasActiveToken(token, "bob", VERIFY));
        assertFalse(tokens.hasActiveToken(token, USERNAME, INIT_ENROLL));
        assertFalse(tokens.hasActiveToken("unknown", USERNAME, VERIFY));
        assertFalse(tokens.hasActiveToken(" ", USERNAME, VERIFY));
        assertFalse(tokens.hasActiveToken(token, " ", VERIFY));
        assertFalse(tokens.hasActiveToken(token, USERNAME, null));

        assertTrue(consumeVerifyToken(token, () -> true));
        assertFalse(tokens.hasActiveToken(token, USERNAME, VERIFY));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t"})
    void rejectsBlankInputsWithoutVerifyingOrConsuming(String blank) {
        String token = issueVerifyToken();
        assertFalse(tokens.tryConsume(blank, USERNAME, VERIFY, PASSWORD_HASH, this::unexpectedVerification));
        assertFalse(tokens.tryConsume(token, blank, VERIFY, PASSWORD_HASH, this::unexpectedVerification));
        assertFalse(tokens.tryConsume(token, USERNAME, null, PASSWORD_HASH, this::unexpectedVerification));
        assertFalse(tokens.tryConsume(token, USERNAME, VERIFY, blank, this::unexpectedVerification));
        assertTrue(consumeVerifyToken(token, () -> true));
    }

    @Test
    void rejectsUnknownTokensWithoutVerifying() {
        assertFalse(consumeVerifyToken("unknown", this::unexpectedVerification));
    }

    @Test
    void preservesTokenAndAttemptsOnUsernameOrPurposeMismatch() {
        String token = issueVerifyToken();
        for (int attempt = 0; attempt < 5; attempt++) {
            assertFalse(tokens.tryConsume(token, "bob", VERIFY, "other-hash", this::unexpectedVerification));
            assertFalse(tokens.tryConsume(token, USERNAME, INIT_ENROLL, PASSWORD_HASH, this::unexpectedVerification));
        }
        assertTrue(consumeVerifyToken(token, () -> true));
    }

    @Test
    void invalidationOnlyRemovesMatchingUsernameAndPurpose() {
        String token = tokens.issue(USERNAME, PASSWORD_HASH, INIT_ENROLL);
        tokens.invalidateIfMatches(token, "bob", INIT_ENROLL);
        tokens.invalidateIfMatches(token, USERNAME, VERIFY);
        assertTrue(tokens.tryConsume(token, USERNAME, INIT_ENROLL, PASSWORD_HASH, () -> true));

        String revoked = tokens.issue(USERNAME, PASSWORD_HASH, INIT_ENROLL);
        tokens.invalidateIfMatches(revoked, USERNAME, INIT_ENROLL);
        assertFalse(tokens.tryConsume(revoked, USERNAME, INIT_ENROLL, PASSWORD_HASH, this::unexpectedVerification));
    }

    @Test
    void expiresAtFiveMinutesEvenWhenFailuresUpdateTheEntry() {
        String alreadyTried = issueVerifyToken();
        String stillValid = issueVerifyToken();
        ticker.set(TTL_NANOS - 1);
        AtomicInteger attempts = new AtomicInteger();
        assertFalse(consumeVerifyToken(alreadyTried, () -> {
            attempts.incrementAndGet();
            return false;
        }));
        assertEquals(1, attempts.get());
        assertTrue(consumeVerifyToken(stillValid, () -> true));

        ticker.set(TTL_NANOS);
        assertFalse(tokens.hasActiveToken(alreadyTried, USERNAME, VERIFY));
        assertFalse(consumeVerifyToken(alreadyTried, this::unexpectedVerification));
    }

    @Test
    void evictsEntryFromCaffeineAtFiveMinutesEvenAfterFailureUpdates() {
        String token = issueVerifyToken();
        tokens.cleanUp();
        assertEquals(1, tokens.estimatedSize());

        ticker.set(Duration.ofMinutes(4).toNanos());
        assertFalse(consumeVerifyToken(token, () -> false));
        assertFalse(tokens.tryConsume(token, "bob", VERIFY, PASSWORD_HASH, this::unexpectedVerification));
        tokens.cleanUp();
        assertEquals(1, tokens.estimatedSize());

        ticker.set(TTL_NANOS);
        tokens.cleanUp();
        assertEquals(0, tokens.estimatedSize());
        assertFalse(tokens.hasActiveToken(token, USERNAME, VERIFY));
        assertFalse(consumeVerifyToken(token, this::unexpectedVerification));
    }

    @Test
    void handlesTickerWrapAroundNearLongMaxValue() {
        long start = Long.MAX_VALUE - Duration.ofMinutes(2).toNanos();
        ticker.set(start);
        String stillValid = issueVerifyToken();
        String expiring = issueVerifyToken();

        long justBeforeExpiry = start + TTL_NANOS - 1;
        assertTrue(justBeforeExpiry < 0, "Expected ticker to wrap past Long.MAX_VALUE");
        ticker.set(justBeforeExpiry);
        assertTrue(tokens.hasActiveToken(stillValid, USERNAME, VERIFY));
        assertTrue(consumeVerifyToken(stillValid, () -> true));
        assertFalse(consumeVerifyToken(expiring, () -> false));

        long atExpiry = start + TTL_NANOS;
        ticker.set(atExpiry);
        assertFalse(tokens.hasActiveToken(expiring, USERNAME, VERIFY));
        assertFalse(consumeVerifyToken(expiring, this::unexpectedVerification));
    }

    @Test
    void invalidatesTokenWhenThePasswordHashChanges() {
        String token = issueVerifyToken();
        assertFalse(tokens.tryConsume(token, USERNAME, VERIFY, "new-hash", this::unexpectedVerification));
        assertFalse(consumeVerifyToken(token, this::unexpectedVerification));
    }

    @Test
    void allowsSuccessAfterFourFailuresAndDestroysConsumedToken() {
        String token = issueVerifyToken();
        for (int attempt = 0; attempt < 4; attempt++) {
            assertFalse(consumeVerifyToken(token, () -> false));
        }
        assertTrue(consumeVerifyToken(token, () -> true));
        assertFalse(consumeVerifyToken(token, this::unexpectedVerification));
    }

    @Test
    void verifiesAtMostFiveConcurrentFailuresBeforeInvalidatingTheToken() throws Exception {
        String token = issueVerifyToken();
        AtomicInteger attempts = new AtomicInteger();
        List<Boolean> results = runConcurrently(() -> consumeVerifyToken(token, () -> {
            attempts.incrementAndGet();
            return false;
        }));

        assertFalse(results.contains(true));
        assertEquals(5, attempts.get());
        assertFalse(consumeVerifyToken(token, this::unexpectedVerification));
    }

    @Test
    void invokesVerificationAndConsumesTokenOnlyOnceUnderConcurrency() throws Exception {
        String token = issueVerifyToken();
        AtomicInteger attempts = new AtomicInteger();
        List<Boolean> results = runConcurrently(() -> consumeVerifyToken(token, () -> {
            attempts.incrementAndGet();
            return true;
        }));

        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, attempts.get());
    }

    private String issueVerifyToken() {
        return tokens.issue(USERNAME, PASSWORD_HASH, VERIFY);
    }

    private boolean consumeVerifyToken(String token, BooleanSupplier verification) {
        return tokens.tryConsume(token, USERNAME, VERIFY, PASSWORD_HASH, verification);
    }

    private boolean unexpectedVerification() {
        return fail("The TOTP verifier must not run for this request");
    }

    private static List<Boolean> runConcurrently(BooleanSupplier request) throws Exception {
        int requestCount = 12;
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> responses = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < requestCount; i++) {
                    responses.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return request.getAsBoolean();
                    }));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            List<Boolean> results = new ArrayList<>();
            for (Future<Boolean> response : responses) {
                results.add(response.get(5, TimeUnit.SECONDS));
            }
            return results;
        }
    }
}
