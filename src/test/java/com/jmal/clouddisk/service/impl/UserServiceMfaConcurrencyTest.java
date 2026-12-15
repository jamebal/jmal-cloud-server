package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.controller.record.MfaVerifyRequest;
import com.jmal.clouddisk.controller.rest.MfaController;
import com.jmal.clouddisk.dao.IAccessTokenDAO;
import com.jmal.clouddisk.dao.IGroupDAO;
import com.jmal.clouddisk.dao.ILdapConfigDAO;
import com.jmal.clouddisk.dao.IRoleDAO;
import com.jmal.clouddisk.dao.IUserDAO;
import com.jmal.clouddisk.dao.IWebsiteSettingDAO;
import com.jmal.clouddisk.dao.mapping.UserField;
import com.jmal.clouddisk.dao.util.MyQuery;
import com.jmal.clouddisk.dao.util.MyUpdate;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.AuthInterceptor;
import com.jmal.clouddisk.listener.FileMonitor;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.model.rbac.ConsumerDTO;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.impl.MfaPreAuthTokenStore.Purpose;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.MessageUtil;
import com.jmal.clouddisk.util.PasswordHash;
import com.jmal.clouddisk.util.ResponseResult;
import dev.samstevens.totp.code.CodeGenerator;
import dev.samstevens.totp.code.CodeVerifier;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import dev.samstevens.totp.code.DefaultCodeVerifier;
import dev.samstevens.totp.secret.SecretGenerator;
import dev.samstevens.totp.time.TimeProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class UserServiceMfaConcurrencyTest {

    private static final String USER_ID = "mfa-concurrency-user-id";
    private static final String USERNAME = "mfa-concurrency-user";
    private static final String PASSWORD_HASH = PasswordHash.createHash("test-account-password");
    private static final String INIT_ENROLL_SECRET = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP";
    private static final String API_ENABLE_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    private static final String MFA_ERROR = "Invalid MFA verification";
    private static final long TOTP_TIME = 1_700_000_000L;

    private final TextEncryptor textEncryptor = Encryptors.text("test-encryption-key", "0011223344556677");
    private final CodeGenerator codeGenerator = new DefaultCodeGenerator();
    private final TimeProvider timeProvider = () -> TOTP_TIME;
    private final CodeVerifier baseVerifier = new DefaultCodeVerifier(codeGenerator, timeProvider);
    private final AtomicReference<ConsumerDO> dbUser = new AtomicReference<>();
    private final AtomicInteger upsertCount = new AtomicInteger();
    private final AtomicLong ticker = new AtomicLong();

    private IUserDAO userDAO;
    private UserLoginHolder userLoginHolder;
    private SettingService settingService;
    private MessageUtil messageUtil;
    private UserServiceImpl userService;
    private MfaPreAuthTokenStore mfaPreAuthTokenStore;

    @BeforeEach
    void setUp() {
        CaffeineUtil.removeConsumerByUsernameCache(USERNAME);
        dbUser.set(copyAccount(USERNAME, PASSWORD_HASH, false, null));
        upsertCount.set(0);

        userDAO = mock(IUserDAO.class);
        when(userDAO.findById(USER_ID)).thenAnswer(invocation -> copyOf(dbUser.get()));
        when(userDAO.findByUsername(USERNAME)).thenAnswer(invocation -> copyOf(dbUser.get()));
        doAnswer(invocation -> {
            MyUpdate update = invocation.getArgument(1);
            upsertCount.incrementAndGet();
            dbUser.updateAndGet(current -> {
                ConsumerDO updated = copyOf(current);
                if (updated == null) {
                    return null;
                }
                Map<String, Object> ops = update.getOperations();
                if (ops.containsKey(UserField.MFA_SECRET.getLogical())) {
                    Object secret = ops.get(UserField.MFA_SECRET.getLogical());
                    updated.setMfaSecret(secret == MyUpdate.UNSET ? null : (String) secret);
                }
                if (ops.containsKey(UserField.MFA_ENABLED.getLogical())) {
                    Object enabled = ops.get(UserField.MFA_ENABLED.getLogical());
                    updated.setMfaEnabled(enabled == MyUpdate.UNSET ? null : (Boolean) enabled);
                }
                return updated;
            });
            return null;
        }).when(userDAO).upsert(any(MyQuery.class), any(MyUpdate.class));

        userLoginHolder = mock(UserLoginHolder.class);
        when(userLoginHolder.getUserId()).thenReturn(USER_ID);
        when(userLoginHolder.getUsername()).thenReturn(USERNAME);

        settingService = mock(SettingService.class);
        when(settingService.getMfaForceEnable()).thenReturn(true);

        messageUtil = mock(MessageUtil.class);
        when(messageUtil.getMessage("login.mfaError")).thenReturn(MFA_ERROR);

        CommonUserService commonUserService = new CommonUserService(userDAO);
        userService = new UserServiceImpl(
                userDAO,
                mock(IRoleDAO.class),
                mock(IGroupDAO.class),
                mock(IWebsiteSettingDAO.class),
                commonUserService,
                mock(UserFileService.class),
                mock(MessageService.class),
                mock(IShareService.class),
                mock(RoleService.class),
                mock(IAccessTokenDAO.class),
                mock(FileProperties.class),
                userLoginHolder,
                mock(FileMonitor.class),
                textEncryptor,
                new OldPasswordAttemptLimiter(ticker::get)
        );
        mfaPreAuthTokenStore = new MfaPreAuthTokenStore(ticker::get);
    }

    @AfterEach
    void tearDown() {
        CaffeineUtil.removeConsumerByUsernameCache(USERNAME);
    }

    @Test
    void rejectsBlankInputsAndMissingUser() {
        assertFalse(userService.enableMfaIfDisabled(null, INIT_ENROLL_SECRET));
        assertFalse(userService.enableMfaIfDisabled(" ", INIT_ENROLL_SECRET));
        assertFalse(userService.enableMfaIfDisabled(USER_ID, null));
        assertFalse(userService.enableMfaIfDisabled(USER_ID, " "));
        verifyNoInteractions(userDAO);

        assertFalse(userService.enableMfaIfDisabled("non-existent-id", INIT_ENROLL_SECRET));
        assertEquals(0, upsertCount.get());
    }

    @Test
    void readsUncachedUserStateEvenWhenCacheIsStale() {
        // Cache still claims MFA is disabled while DB already has MFA enabled.
        CaffeineUtil.setConsumerByUsernameCache(USERNAME, copyAccount(USERNAME, PASSWORD_HASH, false, null));
        dbUser.set(copyAccount(USERNAME, PASSWORD_HASH, true, textEncryptor.encrypt(API_ENABLE_SECRET)));

        assertFalse(userService.enableMfaIfDisabled(USER_ID, INIT_ENROLL_SECRET));
        assertEquals(0, upsertCount.get());
        assertEquals(API_ENABLE_SECRET, textEncryptor.decrypt(dbUser.get().getMfaSecret()));
    }

    @Test
    void serializesCrossEndpointRaceBetweenInitVerifyTotpAndMfaEnable() throws Exception {
        CyclicBarrier beforeEnableBarrier = new CyclicBarrier(2);
        CodeVerifier synchronizedVerifier = (secret, code) -> {
            boolean valid = baseVerifier.isValidCode(secret, code);
            try {
                beforeEnableBarrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return valid;
        };

        TotpService totpService = new TotpService(
                mock(SecretGenerator.class),
                synchronizedVerifier,
                textEncryptor,
                userService,
                settingService
        );
        AuthServiceImpl authService = new AuthServiceImpl(
                mock(ILdapConfigDAO.class),
                userLoginHolder,
                userService,
                messageUtil,
                totpService,
                textEncryptor,
                settingService,
                new OldPasswordAttemptLimiter(ticker::get),
                mfaPreAuthTokenStore
        );
        MfaController mfaController = new MfaController(
                totpService,
                userService,
                settingService,
                userLoginHolder,
                messageUtil
        );

        String enrollToken = mfaPreAuthTokenStore.issue(USERNAME, PASSWORD_HASH, Purpose.INIT_ENROLL);
        String enrollCode = codeGenerator.generate(INIT_ENROLL_SECRET, TOTP_TIME / 30);
        String apiEnableCode = codeGenerator.generate(API_ENABLE_SECRET, TOTP_TIME / 30);

        ConsumerDTO initRequestDto = new ConsumerDTO();
        initRequestDto.setUsername(USERNAME);
        initRequestDto.setMfaToken(enrollToken);
        initRequestDto.setMfaSecret(INIT_ENROLL_SECRET);
        initRequestDto.setMfaCode(enrollCode);
        MockHttpServletRequest initRequest = new MockHttpServletRequest();
        MockHttpServletResponse initResponse = new MockHttpServletResponse();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ResponseResult<Object>> initFuture = executor.submit(
                    () -> authService.initVerifyTotp(initRequest, initResponse, initRequestDto));
            Future<Object> apiEnableFuture = executor.submit(() -> {
                try {
                    return mfaController.verifyAndEnableMfa(
                            new MfaVerifyRequest(null, USERNAME, API_ENABLE_SECRET, apiEnableCode));
                } catch (CommonException ex) {
                    return ex;
                }
            });

            ResponseResult<Object> initResult = initFuture.get(5, TimeUnit.SECONDS);
            Object apiEnableOutcome = apiEnableFuture.get(5, TimeUnit.SECONDS);

            assertEquals(1, upsertCount.get(), "MFA must be written exactly once without overwrite");
            assertTrue(Boolean.TRUE.equals(dbUser.get().getMfaEnabled()));

            if (initResult.getCode() == 0) {
                assertNotNull(initResponse.getHeader(AuthInterceptor.JMAL_TOKEN));
                CommonException rejected = assertInstanceOf(CommonException.class, apiEnableOutcome);
                assertEquals(ExceptionType.EXISTING_RESOURCES.getCode(), rejected.getCode());
                assertEquals("MFA已启用", rejected.getMsg());
                assertEquals(INIT_ENROLL_SECRET, textEncryptor.decrypt(dbUser.get().getMfaSecret()));
            } else {
                assertEquals(-1, initResult.getCode());
                assertEquals(MFA_ERROR, initResult.getMessage());
                assertNull(initResponse.getHeader(AuthInterceptor.JMAL_TOKEN));
                assertEquals(0, initResponse.getCookies().length);
                ResponseResult<?> apiResult = assertInstanceOf(ResponseResult.class, apiEnableOutcome);
                assertEquals(0, apiResult.getCode());
                assertEquals(API_ENABLE_SECRET, textEncryptor.decrypt(dbUser.get().getMfaSecret()));
            }
        }
    }

    @Test
    void allowsOnlyOneWinnerUnderHighConcurrencyForEnableMfaIfDisabled() throws Exception {
        int threads = 16;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < threads; i++) {
                    String candidateSecret = "SECRET-" + i;
                    futures.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return userService.enableMfaIfDisabled(USER_ID, candidateSecret) ? candidateSecret : null;
                    }));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }

            List<String> winners = new ArrayList<>();
            for (Future<String> future : futures) {
                String winner = future.get(5, TimeUnit.SECONDS);
                if (winner != null) {
                    winners.add(winner);
                }
            }
            assertEquals(1, winners.size());
            assertEquals(1, upsertCount.get());
            assertTrue(Boolean.TRUE.equals(dbUser.get().getMfaEnabled()));
            assertEquals(winners.get(0), textEncryptor.decrypt(dbUser.get().getMfaSecret()));
        }
    }

    private static ConsumerDO copyAccount(String username, String passwordHash, boolean mfaEnabled, String encryptedSecret) {
        ConsumerDO account = new ConsumerDO();
        account.setId(USER_ID);
        account.setUsername(username);
        account.setPassword(passwordHash);
        account.setMfaEnabled(mfaEnabled);
        account.setMfaSecret(encryptedSecret);
        return account;
    }

    private static ConsumerDO copyOf(ConsumerDO source) {
        if (source == null) {
            return null;
        }
        return copyAccount(source.getUsername(), source.getPassword(),
                Boolean.TRUE.equals(source.getMfaEnabled()), source.getMfaSecret());
    }
}
