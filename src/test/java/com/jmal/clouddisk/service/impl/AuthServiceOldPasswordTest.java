package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.dao.ILdapConfigDAO;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.util.MessageUtil;
import com.jmal.clouddisk.util.PasswordHash;
import com.jmal.clouddisk.util.ResponseResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.encrypt.TextEncryptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthServiceOldPasswordTest {

    private static final String ALICE = "alice-id";
    private static final String BOB = "bob-id";
    private static final String PASSWORD = "old-test-password";
    private static final String LOGIN_ERROR = "Invalid username or password";
    private static final int MAX_FAILURES = 5;

    private final AtomicLong ticker = new AtomicLong();
    private final UserLoginHolder login = mock(UserLoginHolder.class);
    private final UserServiceImpl users = mock(UserServiceImpl.class);
    private final MessageUtil messages = mock(MessageUtil.class);
    private final AuthServiceImpl auth = new AuthServiceImpl(mock(ILdapConfigDAO.class), login, users, messages,
            mock(TotpService.class), mock(TextEncryptor.class), mock(SettingService.class),
            new OldPasswordAttemptLimiter(ticker::get), new MfaPreAuthTokenStore(ticker::get));

    @BeforeEach
    void setUp() {
        when(messages.getMessage("login.error")).thenReturn(LOGIN_ERROR);
    }

    @Test
    void refusesMissingAuthenticatedIdBeforeLookup() {
        assertEquals(ExceptionType.LOGIN_EXCEPTION.getCode(), auth.validOldPass(ALICE, PASSWORD).getCode());
        when(login.getUserId()).thenReturn(" ");
        assertEquals(ExceptionType.LOGIN_EXCEPTION.getCode(), auth.validOldPass(ALICE, PASSWORD).getCode());
        verifyNoInteractions(users);
    }

    @Test
    void mismatchedIdsUseOnlyTheAuthenticatedUsersBudget() {
        when(login.getUserId()).thenReturn(ALICE);
        for (int attempt = 0; attempt < MAX_FAILURES; attempt++) {
            assertFailure(auth.validOldPass(attempt == 0 ? BOB : "unrelated-id-" + attempt, PASSWORD));
        }
        assertFailure(auth.validOldPass(ALICE, PASSWORD));
        verifyNoInteractions(users);

        when(login.getUserId()).thenReturn(BOB);
        registerPassword(BOB);
        assertEquals(0, auth.validOldPass(BOB, PASSWORD).getCode());
        verify(users).userInfoById(BOB);
    }

    @Test
    void usesTheSameFailureResponseAndNoLookupWhenLimitIsReachedUntilItExpires() {
        when(login.getUserId()).thenReturn(ALICE);
        registerPassword(ALICE);
        for (int attempt = 0; attempt < MAX_FAILURES; attempt++) {
            assertFailure(auth.validOldPass(null, "wrong-password"));
        }
        verify(users, times(MAX_FAILURES)).userInfoById(ALICE);
        clearInvocations(users);

        ticker.set(Duration.ofMinutes(5).minusSeconds(1).toNanos());
        assertFailure(auth.validOldPass(ALICE, PASSWORD));
        verifyNoInteractions(users);
        ticker.set(Duration.ofMinutes(5).toNanos());
        assertEquals(0, auth.validOldPass(null, PASSWORD).getCode());
        verify(users).userInfoById(ALICE);
    }

    @Test
    void successfulVerificationClearsPriorFailures() {
        when(login.getUserId()).thenReturn(ALICE);
        registerPassword(ALICE);
        for (int sequence = 0; sequence < 2; sequence++) {
            for (int attempt = 0; attempt < MAX_FAILURES - 1; attempt++) {
                assertFailure(auth.validOldPass(ALICE, "wrong-password"));
            }
            assertEquals(0, auth.validOldPass(ALICE, PASSWORD).getCode());
        }
    }

    @Test
    void concurrentRequestsCannotExceedTheVerificationBudget() throws Exception {
        when(login.getUserId()).thenReturn(ALICE);
        registerPassword(ALICE);
        int requests = 16;
        var ready = new CountDownLatch(requests);
        var start = new CountDownLatch(1);
        List<Future<ResponseResult<Object>>> responses = new ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int request = 0; request < requests; request++) {
                    responses.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return auth.validOldPass(ALICE, "wrong-password");
                    }));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            for (var response : responses) {
                assertFailure(response.get(5, TimeUnit.SECONDS));
            }
        }
        verify(users, times(MAX_FAILURES)).userInfoById(ALICE);
    }

    private void registerPassword(String userId) {
        ConsumerDO user = new ConsumerDO();
        user.setPassword(PasswordHash.createHash(PASSWORD));
        when(users.userInfoById(userId)).thenReturn(user);
    }

    private static void assertFailure(ResponseResult<Object> result) {
        assertEquals(ExceptionType.WARNING.getCode(), result.getCode());
        assertEquals(LOGIN_ERROR, result.getMessage());
    }
}
