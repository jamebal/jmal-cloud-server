package com.jmal.clouddisk.service.impl;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.config.TotpConfig;
import com.jmal.clouddisk.config.WebConfig;
import com.jmal.clouddisk.controller.rest.AuthController;
import com.jmal.clouddisk.dao.IAccessTokenDAO;
import com.jmal.clouddisk.dao.ILdapConfigDAO;
import com.jmal.clouddisk.interceptor.AuthInterceptor;
import com.jmal.clouddisk.interceptor.DirectFileInterceptor;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import com.jmal.clouddisk.interceptor.PreFileInterceptor;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.model.LdapConfigDO;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.model.rbac.ConsumerDTO;
import com.jmal.clouddisk.service.impl.MfaPreAuthTokenStore.Purpose;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.MessageUtil;
import com.jmal.clouddisk.util.PasswordHash;
import com.jmal.clouddisk.util.TokenUtil;
import dev.samstevens.totp.code.CodeGenerator;
import dev.samstevens.totp.time.TimeProvider;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.query.LdapQuery;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.jmal.clouddisk.interceptor.AuthInterceptor.JMAL_TOKEN;
import static com.jmal.clouddisk.interceptor.AuthInterceptor.NAME_HEADER;
import static com.jmal.clouddisk.interceptor.AuthInterceptor.REFRESH_TOKEN;
import static com.jmal.clouddisk.util.TokenUtil.SCOPE_REFRESH;
import static com.jmal.clouddisk.util.TokenUtil.SCOPE_SESSION;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringJUnitWebConfig(MfaAuthSecurityTest.MvcConfig.class)
@MockitoBean(types = {IAccessTokenDAO.class, FileInterceptor.class, ShareFileInterceptor.class,
        DirectFileInterceptor.class, PreFileInterceptor.class})
class MfaAuthSecurityTest {

    private static final String LOGIN = "/api/login";
    private static final String VERIFY = "/api/public/verify-totp";
    private static final String ENROLL = "/api/public/init-verify-totp";
    private static final String PROTECTED = "/api/valid-old-pass";
    private static final String USERNAME = "mfa-security-test";
    private static final String USER_ID = "mfa-security-user-id";
    private static final String PASSWORD = "test-account-password";
    private static final String PASSWORD_HASH = PasswordHash.createHash(PASSWORD);
    private static final String NEW_PASSWORD_HASH = PasswordHash.createHash("changed-test-password");
    private static final String EXISTING_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    private static final String ENROLL_SECRET = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP";
    private static final String INVALID_CODE = "000000";
    private static final String LOGIN_ERROR = "Invalid username or password";
    private static final String MFA_ERROR = "Invalid MFA verification";
    private static final long TOTP_TIME = 1_700_000_000L;

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private AtomicLong ticker;

    @Autowired
    private CodeGenerator codeGenerator;

    @Autowired
    private TextEncryptor textEncryptor;

    @Autowired
    private AuthServiceImpl authService;

    @Autowired
    private TotpService totpService;

    @Autowired
    private MfaPreAuthTokenStore mfaPreAuthTokenStore;

    @MockitoBean
    private ILdapConfigDAO ldapConfigDAO;

    @MockitoBean
    private UserServiceImpl users;

    @MockitoBean
    private SettingService settings;

    @MockitoBean
    private RoleService roles;

    @MockitoBean
    private MessageUtil messages;

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<ConsumerDO> user = new AtomicReference<>();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ticker.addAndGet(Duration.ofMinutes(5).toNanos());
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        user.set(account(PASSWORD_HASH, null));
        when(users.getUserInfoByUsername(USERNAME)).thenAnswer(invocation -> user.get());
        when(users.getHashPasswordUserName(USERNAME)).thenAnswer(invocation -> user.get().getPassword());
        when(users.getUserIdByUserName(USERNAME)).thenReturn(USER_ID);
        when(users.userInfoById(USER_ID)).thenAnswer(invocation -> user.get());
        when(roles.getAuthorities(USERNAME)).thenReturn(List.of("cloud:file:list"));
        when(messages.getMessage("login.error")).thenReturn(LOGIN_ERROR);
        when(messages.getMessage("login.mfaError")).thenReturn(MFA_ERROR);
        when(users.enableMfaIfDisabled(eq(USER_ID), anyString())).thenAnswer(invocation -> {
            synchronized (user) {
                ConsumerDO current = user.get();
                if (current == null || Boolean.TRUE.equals(current.getMfaEnabled())) {
                    return false;
                }
                user.set(account(current.getPassword(), invocation.getArgument(1)));
                return true;
            }
        });
    }

    @AfterEach
    void clearAuthenticationCache() {
        CaffeineUtil.removeAuthoritiesCache(USERNAME);
        CaffeineUtil.removeUserIdCache(USERNAME);
    }

    @ParameterizedTest
    @EnumSource(TokenLocation.class)
    void rejectsVerificationTokenAtProtectedEndpoint(TokenLocation location) throws Exception {
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        String token = mfaLogin(false);

        expectProtectedRejection(location, token);
        verify(users, never()).userInfoById(any());
    }

    @Test
    void refusesEnrollmentForExistingMfaAndPreservesTheVerificationToken() throws Exception {
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        when(settings.getMfaForceEnable()).thenReturn(true);
        String token = mfaLogin(false);

        expectMfaRejection(enroll(token, ENROLL_SECRET, codeFor(ENROLL_SECRET)));
        verify(users, never()).enableMfa(any(), any());
        verify(users, never()).enableMfaIfDisabled(any(), any());
        assertEquals(EXISTING_SECRET, textEncryptor.decrypt(user.get().getMfaSecret()));
        expectSession(verifyTotp(token, codeFor(EXISTING_SECRET)));
    }

    @Test
    void retriesVerificationThenIssuesAUsableSessionAndRejectsReplay() throws Exception {
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        String token = mfaLogin(false);
        String code = codeFor(EXISTING_SECRET);

        expectMfaRejection(verifyTotp(token, INVALID_CODE));
        MvcResult login = expectSession(verifyTotp(token, code));
        mvc.perform(TokenLocation.SESSION_HEADER.attach(login.getResponse().getHeader(JMAL_TOKEN)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        expectMfaRejection(verifyTotp(token, code));
    }

    @Test
    void issuesOnlyOneSessionForConcurrentVerificationOfTheSameToken() throws Exception {
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        String token = mfaLogin(false);
        String code = codeFor(EXISTING_SECRET);

        List<ResultActions> results = concurrently(() -> verifyTotp(token, code), () -> verifyTotp(token, code));
        expectSingleSession(results);
    }

    @Test
    void expiresVerificationTokenAtFiveMinutes() throws Exception {
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        String token = mfaLogin(false);
        ticker.addAndGet(Duration.ofMinutes(5).toNanos());

        expectMfaRejection(verifyTotp(token, codeFor(EXISTING_SECRET)));
    }

    @Test
    void invalidatesVerificationTokenAfterFiveFailedCodes() throws Exception {
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        String token = mfaLogin(false);

        for (int attempt = 0; attempt < 5; attempt++) {
            expectMfaRejection(verifyTotp(token, INVALID_CODE));
        }
        expectMfaRejection(verifyTotp(token, codeFor(EXISTING_SECRET)));
        expectSession(verifyTotp(mfaLogin(false), codeFor(EXISTING_SECRET)));
    }

    @Test
    void invalidatesVerificationTokenWhenPasswordChanges() throws Exception {
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        String token = mfaLogin(false);
        String code = codeFor(EXISTING_SECRET);

        user.set(account(NEW_PASSWORD_HASH, EXISTING_SECRET));
        expectMfaRejection(verifyTotp(token, code));
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        expectMfaRejection(verifyTotp(token, code));
    }

    @Test
    void forcedEnrollmentIssuesASessionOnlyThroughTheEnrollmentEndpoint() throws Exception {
        when(settings.getMfaForceEnable()).thenReturn(true);
        String token = mfaLogin(true);
        String code = codeFor(ENROLL_SECRET);

        expectMfaRejection(verifyTotp(token, code));
        for (TokenLocation location : TokenLocation.values()) {
            expectProtectedRejection(location, token);
        }
        expectMfaRejection(enroll(token, ENROLL_SECRET, INVALID_CODE));
        expectSession(enroll(token, ENROLL_SECRET, code));
        assertTrue(user.get().getMfaEnabled());
        assertEquals(ENROLL_SECRET, textEncryptor.decrypt(user.get().getMfaSecret()));
        expectMfaRejection(enroll(token, ENROLL_SECRET, code));
        verify(users).enableMfaIfDisabled(USER_ID, ENROLL_SECRET);
        verify(users, never()).enableMfa(any(), any());
    }

    @Test
    void rejectsEnrollmentTokenAfterMfaHasBeenEnabledAndRevokesIt() throws Exception {
        when(settings.getMfaForceEnable()).thenReturn(true);
        String token = mfaLogin(true);
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));

        expectMfaRejection(verifyTotp(token, codeFor(EXISTING_SECRET)));
        expectMfaRejection(enroll(token, ENROLL_SECRET, codeFor(ENROLL_SECRET)));
        assertEquals(EXISTING_SECRET, textEncryptor.decrypt(user.get().getMfaSecret()));
        user.set(account(PASSWORD_HASH, null));
        expectMfaRejection(enroll(token, ENROLL_SECRET, codeFor(ENROLL_SECRET)));
        verify(users, never()).enableMfa(any(), any());
        verify(users, never()).enableMfaIfDisabled(any(), any());
    }

    @Test
    void rejectsEnrollmentWhenForcedMfaIsDisabledAndRevokesTheToken() throws Exception {
        when(settings.getMfaForceEnable()).thenReturn(true);
        String token = mfaLogin(true);
        String code = codeFor(ENROLL_SECRET);

        when(settings.getMfaForceEnable()).thenReturn(false);
        expectMfaRejection(enroll(token, ENROLL_SECRET, code));
        when(settings.getMfaForceEnable()).thenReturn(true);
        expectMfaRejection(enroll(token, ENROLL_SECRET, code));
        verify(users, never()).enableMfa(any(), any());
        verify(users, never()).enableMfaIfDisabled(any(), any());
        assertNull(user.get().getMfaSecret());
    }

    @Test
    void bindsOnlyOneSecretForConcurrentRequestsWithDifferentEnrollmentTokens() throws Exception {
        when(settings.getMfaForceEnable()).thenReturn(true);
        String firstToken = mfaLogin(true);
        String secondToken = mfaLogin(true);

        List<ResultActions> results = concurrently(
                () -> enroll(firstToken, ENROLL_SECRET, codeFor(ENROLL_SECRET)),
                () -> enroll(secondToken, EXISTING_SECRET, codeFor(EXISTING_SECRET)));
        int successfulRequest = expectSingleSession(results);
        String expectedSecret = successfulRequest == 0 ? ENROLL_SECRET : EXISTING_SECRET;
        assertEquals(expectedSecret, textEncryptor.decrypt(user.get().getMfaSecret()));
        verify(users, atLeastOnce()).enableMfaIfDisabled(eq(USER_ID), anyString());
        verify(users, never()).enableMfa(any(), any());
    }

    @Test
    void refusesEnrollmentWithoutEnforcementAndRejectsSessionTokensAsMfaTokens() throws Exception {
        MvcResult login = expectSession(mvc.perform(loginRequest()));
        String session = login.getResponse().getHeader(JMAL_TOKEN);
        String enrollCode = codeFor(ENROLL_SECRET);

        expectNoSession(mvc.perform(loginRequest().content(json.createObjectNode().put("username", USERNAME)
                .put("password", "wrong-password").toString())))
                .andExpect(jsonPath("$.code").value(-1)).andExpect(jsonPath("$.data.mfaToken").doesNotExist());
        expectMfaRejection(enroll(session, ENROLL_SECRET, enrollCode));
        expectMfaRejection(verifyTotp(session, enrollCode));
        when(settings.getMfaForceEnable()).thenReturn(true);
        expectMfaRejection(enroll(session, ENROLL_SECRET, enrollCode));
        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        expectMfaRejection(verifyTotp(session, codeFor(EXISTING_SECRET)));
        verify(users, never()).enableMfa(any(), any());
        verify(users, never()).enableMfaIfDisabled(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void appliesForcedMfaPolicyWhenProvisioningAnLdapAccount(boolean forceMfa) throws Exception {
        LdapTemplate ldap = mock(LdapTemplate.class);
        LdapConfigDO ldapConfig = new LdapConfigDO();
        ldapConfig.setDefaultRoleList(List.of("ldap-role"));
        when(ldapConfigDAO.findOne()).thenReturn(ldapConfig);
        when(settings.getMfaForceEnable()).thenReturn(forceMfa);
        user.set(null);
        when(users.add(any())).thenAnswer(invocation -> {
            ConsumerDO created = account(PASSWORD_HASH, null);
            user.set(created);
            return created;
        });
        ReflectionTestUtils.setField(authService, "ldapTemplate", ldap);
        ReflectionTestUtils.setField(authService, "ldapEnable", true);
        try {
            if (forceMfa) {
                expectSession(enroll(mfaLogin(true), ENROLL_SECRET, codeFor(ENROLL_SECRET)));
            } else {
                expectSession(mvc.perform(loginRequest()));
            }
            verify(ldap).authenticate(any(LdapQuery.class), eq(PASSWORD));
        } finally {
            ReflectionTestUtils.setField(authService, "ldapTemplate", null);
            ReflectionTestUtils.setField(authService, "ldapEnable", false);
        }
    }

    @Test
    void isolatesSessionAndRefreshScopesAndRejectsMfaScope() throws Exception {
        MvcResult login = expectSession(mvc.perform(loginRequest()));
        String session = login.getResponse().getHeader(JMAL_TOKEN);
        String refresh = login.getResponse().getCookie(REFRESH_TOKEN).getValue();
        String mfaScopedJwt = TokenUtil.createToken(USERNAME, PASSWORD_HASH, LocalDateTime.now().plusMinutes(5), "mfa");
        String expiredSession = TokenUtil.createToken(USERNAME, PASSWORD_HASH, LocalDateTime.now().minusMinutes(1), SCOPE_SESSION);

        assertEquals(USERNAME, TokenUtil.getTokenKey(session, PASSWORD_HASH));
        assertNull(TokenUtil.getTokenKey(refresh, PASSWORD_HASH));
        assertNull(TokenUtil.getTokenKey(mfaScopedJwt, PASSWORD_HASH));
        for (TokenLocation location : TokenLocation.values()) {
            expectProtectedRejection(location, mfaScopedJwt);
            expectProtectedRejection(location, location == TokenLocation.REFRESH_COOKIE ? session : refresh);
        }
        expectRenewal(TokenLocation.REFRESH_COOKIE.attach(refresh));
        expectRenewal(TokenLocation.SESSION_HEADER.attach(expiredSession)
                .cookie(new Cookie(REFRESH_TOKEN, refresh)));
        expectProtectedRejection(TokenLocation.SESSION_HEADER.attach(expiredSession)
                .cookie(new Cookie(REFRESH_TOKEN, session)));
    }

    @Test
    void acceptsLegacyJwtWithoutScopeForBothSessionAndRefresh() throws Exception {
        String legacy = TokenUtil.createToken(USERNAME, PASSWORD_HASH, LocalDateTime.now().plusHours(1));

        mvc.perform(TokenLocation.SESSION_HEADER.attach(legacy))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        expectRenewal(TokenLocation.REFRESH_COOKIE.attach(legacy));
        assertEquals(USERNAME, TokenUtil.getTokenKey(legacy, PASSWORD_HASH, null));
        assertNull(TokenUtil.getTokenKey(legacy, PASSWORD_HASH, "mfa"));
    }

    @Test
    void tokenValidationRequiresUsernameSignatureAndExactScopeWhenPresent() {
        String scoped = TokenUtil.createToken(USERNAME, PASSWORD_HASH, LocalDateTime.now().plusMinutes(5), SCOPE_SESSION);
        String noUsername = TokenUtil.createToken(" ", PASSWORD_HASH, LocalDateTime.now().plusMinutes(5), SCOPE_SESSION);
        String blankScope = JWT.create().withClaim("username", USERNAME).withClaim(TokenUtil.SCOPE_CLAIM, " ")
                .sign(Algorithm.HMAC256(PASSWORD_HASH));

        assertNull(TokenUtil.getTokenKey(scoped, PASSWORD_HASH, null));
        assertNull(TokenUtil.getTokenKey(scoped, PASSWORD_HASH, ""));
        assertNull(TokenUtil.getTokenKey(scoped, PASSWORD_HASH, " "));
        assertNull(TokenUtil.getTokenKey(scoped, NEW_PASSWORD_HASH));
        assertNull(TokenUtil.getTokenKey(noUsername, PASSWORD_HASH));
        assertNull(TokenUtil.getTokenKey(blankScope, PASSWORD_HASH));
        assertNull(TokenUtil.getTokenKey(blankScope, PASSWORD_HASH, " "));
        assertNull(TokenUtil.getTokenKey(blankScope, PASSWORD_HASH, ""));
        assertNull(TokenUtil.getTokenKey(blankScope, PASSWORD_HASH, null));

        String intScope = JWT.create().withClaim("username", USERNAME).withClaim(TokenUtil.SCOPE_CLAIM, 123)
                .sign(Algorithm.HMAC256(PASSWORD_HASH));
        String boolScope = JWT.create().withClaim("username", USERNAME).withClaim(TokenUtil.SCOPE_CLAIM, true)
                .sign(Algorithm.HMAC256(PASSWORD_HASH));
        java.util.Base64.Encoder b64 = java.util.Base64.getUrlEncoder().withoutPadding();
        byte[] headerB64 = b64.encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] payloadB64 = b64.encode(("{\"username\":\"" + USERNAME + "\",\"scope\":null}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String signatureB64 = b64.encodeToString(Algorithm.HMAC256(PASSWORD_HASH).sign(headerB64, payloadB64));
        String nullScope = new String(headerB64, java.nio.charset.StandardCharsets.UTF_8) + "."
                + new String(payloadB64, java.nio.charset.StandardCharsets.UTF_8) + "." + signatureB64;
        assertTrue(JWT.decode(nullScope).getClaims().containsKey(TokenUtil.SCOPE_CLAIM));
        assertTrue(JWT.decode(nullScope).getClaim(TokenUtil.SCOPE_CLAIM).isNull());
        String legacy = TokenUtil.createToken(USERNAME, PASSWORD_HASH, LocalDateTime.now().plusMinutes(5));

        for (String malformed : List.of(intScope, boolScope, nullScope)) {
            assertNull(TokenUtil.getTokenKey(malformed, PASSWORD_HASH, SCOPE_SESSION));
            assertNull(TokenUtil.getTokenKey(malformed, PASSWORD_HASH, SCOPE_REFRESH));
            assertNull(TokenUtil.getTokenKey(malformed, PASSWORD_HASH, null));
            assertNull(TokenUtil.getTokenKey(malformed, PASSWORD_HASH, ""));
            assertNull(TokenUtil.getTokenKey(malformed, PASSWORD_HASH, " "));
        }
        assertNull(TokenUtil.getTokenKey(legacy, PASSWORD_HASH, ""));
        assertNull(TokenUtil.getTokenKey(legacy, PASSWORD_HASH, " "));
    }

    @Test
    void rejectsCaseVariantUsernameAcrossLoginVerifyAndEnrollment() throws Exception {
        String canonicalName = "Admin";
        String variantName = "admin";
        ConsumerDO canonical = account(canonicalName, PASSWORD_HASH, EXISTING_SECRET);
        when(users.getUserInfoByUsername(canonicalName)).thenReturn(canonical);
        when(users.getUserInfoByUsername(variantName)).thenReturn(canonical);
        when(settings.getMfaForceEnable()).thenReturn(true);

        // Case-variant login must be rejected with login error and no session/mfaToken
        expectNoSession(mvc.perform(jsonRequest(LOGIN,
                json.createObjectNode().put("username", variantName).put("password", PASSWORD))))
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value(LOGIN_ERROR))
                .andExpect(jsonPath("$.data.mfaToken").doesNotExist());

        // Case-variant verify-totp with canonical token or variant-issued token must be rejected
        String canonicalVerifyToken = mfaPreAuthTokenStore.issue(canonicalName, PASSWORD_HASH, Purpose.VERIFY);
        String variantVerifyToken = mfaPreAuthTokenStore.issue(variantName, PASSWORD_HASH, Purpose.VERIFY);
        String validCode = codeFor(EXISTING_SECRET);
        expectMfaRejection(mvc.perform(jsonRequest(VERIFY,
                json.createObjectNode().put("username", variantName).put("mfaToken", canonicalVerifyToken).put("mfaCode", validCode))));
        expectMfaRejection(mvc.perform(jsonRequest(VERIFY,
                json.createObjectNode().put("username", variantName).put("mfaToken", variantVerifyToken).put("mfaCode", validCode))));

        // Case-variant init-verify-totp must be rejected and never overwrite/enable MFA
        ConsumerDO unconfiguredCanonical = account(canonicalName, PASSWORD_HASH, null);
        when(users.getUserInfoByUsername(canonicalName)).thenReturn(unconfiguredCanonical);
        when(users.getUserInfoByUsername(variantName)).thenReturn(unconfiguredCanonical);
        String canonicalEnrollToken = mfaPreAuthTokenStore.issue(canonicalName, PASSWORD_HASH, Purpose.INIT_ENROLL);
        String variantEnrollToken = mfaPreAuthTokenStore.issue(variantName, PASSWORD_HASH, Purpose.INIT_ENROLL);
        String enrollCode = codeFor(ENROLL_SECRET);
        expectMfaRejection(mvc.perform(jsonRequest(ENROLL,
                json.createObjectNode().put("username", variantName).put("mfaToken", canonicalEnrollToken)
                        .put("mfaSecret", ENROLL_SECRET).put("mfaCode", enrollCode))));
        expectMfaRejection(mvc.perform(jsonRequest(ENROLL,
                json.createObjectNode().put("username", variantName).put("mfaToken", variantEnrollToken)
                        .put("mfaSecret", ENROLL_SECRET).put("mfaCode", enrollCode))));

        verify(users, never()).enableMfa(any(), any());
        verify(users, never()).enableMfaIfDisabled(any(), any());
        assertEquals(EXISTING_SECRET, textEncryptor.decrypt(canonical.getMfaSecret()));
        assertNull(unconfiguredCanonical.getMfaSecret());
    }

    @Test
    void rejectsForgedMfaTokensWithoutQueryingUsersOrSettings() throws Exception {
        expectMfaRejection(verifyTotp("forged-verify-token", codeFor(EXISTING_SECRET)));
        expectMfaRejection(enroll("forged-enroll-token", ENROLL_SECRET, codeFor(ENROLL_SECRET)));
        verifyNoInteractions(users, settings);
    }

    @Test
    void rejectsLoginWithNullDtoBlankUsernameOrBlankStoredPassword() throws Exception {
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        var nullResult = authService.login(request, response, null);
        assertEquals(-1, nullResult.getCode());
        assertEquals(LOGIN_ERROR, nullResult.getMessage());

        ConsumerDTO blankUsername = new ConsumerDTO();
        blankUsername.setUsername(" ");
        blankUsername.setPassword(PASSWORD);
        var blankResult = authService.login(request, response, blankUsername);
        assertEquals(-1, blankResult.getCode());
        assertEquals(LOGIN_ERROR, blankResult.getMessage());
        verifyNoInteractions(users);

        user.set(account(" ", null));
        expectNoSession(mvc.perform(loginRequest()))
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value(LOGIN_ERROR));

        user.set(account(null, null));
        expectNoSession(mvc.perform(loginRequest()))
                .andExpect(jsonPath("$.code").value(-1))
                .andExpect(jsonPath("$.message").value(LOGIN_ERROR));
    }

    @Test
    void rejectsMfaRequestsWhenTheAccountOrPasswordHashIsMissing() throws Exception {
        when(settings.getMfaForceEnable()).thenReturn(true);
        String enrollmentToken = mfaLogin(true);
        String enrollCode = codeFor(ENROLL_SECRET);
        user.set(account(" ", null));
        expectMfaRejection(enroll(enrollmentToken, ENROLL_SECRET, enrollCode));
        user.set(null);
        expectMfaRejection(enroll(enrollmentToken, ENROLL_SECRET, enrollCode));

        user.set(account(PASSWORD_HASH, EXISTING_SECRET));
        String verificationToken = mfaLogin(false);
        String verifyCode = codeFor(EXISTING_SECRET);
        user.set(account(" ", EXISTING_SECRET));
        expectMfaRejection(verifyTotp(verificationToken, verifyCode));
        user.set(null);
        expectMfaRejection(verifyTotp(verificationToken, verifyCode));
        verify(users, never()).enableMfa(any(), any());
        verify(users, never()).enableMfaIfDisabled(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"username", "mfaToken", "mfaCode", "mfaSecret"})
    void rejectsBlankMfaFieldsBeforeLookingUpTheUser(String field) throws Exception {
        ObjectNode body = mfaBody("test-token", "123456").put("mfaSecret", ENROLL_SECRET).put(field, " ");
        if (!"mfaSecret".equals(field)) {
            expectMfaRejection(mvc.perform(jsonRequest(VERIFY, body)));
        }
        expectMfaRejection(mvc.perform(jsonRequest(ENROLL, body)));
        verifyNoInteractions(users);
    }

    @Test
    void rejectsNullDtosAndBlankTotpInputs() throws Exception {
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        assertEquals(MFA_ERROR, authService.verifyTotp(request, response, null).getMessage());
        assertEquals(MFA_ERROR, authService.initVerifyTotp(request, response, null).getMessage());
        assertFalse(totpService.isRawCodeValid(null, codeFor(EXISTING_SECRET)));
        assertFalse(totpService.isRawCodeValid(EXISTING_SECRET, " "));
        assertTrue(totpService.isCodeInvalid("123456", " "));
        assertTrue(totpService.isCodeInvalid(null, USERNAME));
        verifyNoInteractions(users);

        ConsumerDO missingSecret = account(PASSWORD_HASH, null);
        missingSecret.setMfaEnabled(true);
        user.set(missingSecret);
        expectMfaRejection(verifyTotp(mfaLogin(false), "123456"));
    }

    private ConsumerDO account(String passwordHash, String secret) {
        return account(USERNAME, passwordHash, secret);
    }

    private ConsumerDO account(String username, String passwordHash, String secret) {
        ConsumerDO account = new ConsumerDO();
        account.setId(USER_ID);
        account.setUsername(username);
        account.setPassword(passwordHash);
        account.setMfaEnabled(secret != null);
        account.setMfaSecret(secret == null ? null : textEncryptor.encrypt(secret));
        return account;
    }

    private String codeFor(String secret) throws Exception {
        return codeGenerator.generate(secret, TOTP_TIME / 30);
    }

    private String mfaLogin(boolean enrollment) throws Exception {
        MvcResult result = expectNoSession(mvc.perform(loginRequest()))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath(enrollment ? "$.data.mfaForceEnable" : "$.data.mfaRequired").value(true))
                .andExpect(jsonPath(enrollment ? "$.data.mfaRequired" : "$.data.mfaForceEnable").doesNotExist())
                .andExpect(jsonPath("$.data.mfaToken").isString()).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).path("data").path("mfaToken").asText();
    }

    private MockHttpServletRequestBuilder loginRequest() {
        return jsonRequest(LOGIN, json.createObjectNode().put("username", USERNAME).put("password", PASSWORD));
    }

    private ResultActions verifyTotp(String token, String code) throws Exception {
        return mvc.perform(jsonRequest(VERIFY, mfaBody(token, code)));
    }

    private ResultActions enroll(String token, String secret, String code) throws Exception {
        return mvc.perform(jsonRequest(ENROLL, mfaBody(token, code).put("mfaSecret", secret)));
    }

    private ObjectNode mfaBody(String token, String code) {
        return json.createObjectNode().put("username", USERNAME).put("mfaToken", token).put("mfaCode", code);
    }

    private static MockHttpServletRequestBuilder jsonRequest(String route, ObjectNode body) {
        return post(route).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).content(body.toString());
    }

    private void expectProtectedRejection(TokenLocation location, String token) throws Exception {
        expectProtectedRejection(location.attach(token));
    }

    private void expectProtectedRejection(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(5))
                .andExpect(header().doesNotExist(JMAL_TOKEN)).andExpect(cookie().doesNotExist(REFRESH_TOKEN));
    }

    private void expectRenewal(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0)).andReturn();
        assertScopedCookies(result.getResponse());
    }

    private static void expectMfaRejection(ResultActions result) throws Exception {
        expectNoSession(result).andExpect(jsonPath("$.code").value(-1)).andExpect(jsonPath("$.message").value(MFA_ERROR));
    }

    private static ResultActions expectNoSession(ResultActions result) throws Exception {
        return result.andExpect(status().isOk()).andExpect(header().doesNotExist(JMAL_TOKEN))
                .andExpect(cookie().doesNotExist(JMAL_TOKEN)).andExpect(cookie().doesNotExist(REFRESH_TOKEN))
                .andExpect(jsonPath("$.data['jmal-token']").doesNotExist());
    }

    private static MvcResult expectSession(ResultActions result) throws Exception {
        MvcResult session = result.andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value(USERNAME)).andReturn();
        assertScopedCookies(session.getResponse());
        result.andExpect(jsonPath("$.data['jmal-token']").value(session.getResponse().getHeader(JMAL_TOKEN)));
        return session;
    }

    private static void assertScopedCookies(MockHttpServletResponse response) {
        String session = response.getHeader(JMAL_TOKEN);
        assertEquals(session, response.getCookie(JMAL_TOKEN).getValue());
        assertEquals(SCOPE_SESSION, JWT.decode(session).getClaim(TokenUtil.SCOPE_CLAIM).asString());
        String refresh = response.getCookie(REFRESH_TOKEN).getValue();
        assertEquals(SCOPE_REFRESH, JWT.decode(refresh).getClaim(TokenUtil.SCOPE_CLAIM).asString());
    }

    private static int expectSingleSession(List<ResultActions> results) throws Exception {
        if (results.get(0).andReturn().getResponse().containsHeader(JMAL_TOKEN)) {
            expectSession(results.get(0));
            expectMfaRejection(results.get(1));
            return 0;
        }
        expectMfaRejection(results.get(0));
        expectSession(results.get(1));
        return 1;
    }

    private static List<ResultActions> concurrently(Callable<ResultActions> first, Callable<ResultActions> second)
            throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstResponse = executor.submit(() -> {
                ready.countDown();
                start.await();
                return first.call();
            });
            var secondResponse = executor.submit(() -> {
                ready.countDown();
                start.await();
                return second.call();
            });
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            return List.of(firstResponse.get(5, TimeUnit.SECONDS), secondResponse.get(5, TimeUnit.SECONDS));
        }
    }

    private enum TokenLocation {
        SESSION_HEADER, SESSION_QUERY, SESSION_COOKIE, REFRESH_COOKIE;

        MockHttpServletRequestBuilder attach(String token) {
            MockHttpServletRequestBuilder request = post(PROTECTED).contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .content("{\"password\":\"" + PASSWORD + "\"}");
            return switch (this) {
                case SESSION_HEADER -> request.header(NAME_HEADER, USERNAME).header(JMAL_TOKEN, token);
                case SESSION_QUERY -> request.queryParam(NAME_HEADER, USERNAME).queryParam(JMAL_TOKEN, token);
                case SESSION_COOKIE -> request.cookie(new Cookie("username", USERNAME), new Cookie(JMAL_TOKEN, token));
                case REFRESH_COOKIE -> request.cookie(new Cookie(REFRESH_TOKEN, token));
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({WebConfig.class, FileProperties.class, AuthInterceptor.class, UserLoginHolder.class, AuthController.class,
            AuthServiceImpl.class, OldPasswordAttemptLimiter.class, TotpService.class, TotpConfig.class})
    static class MvcConfig {

        @Bean
        AtomicLong ticker() {
            return new AtomicLong();
        }

        @Bean
        MfaPreAuthTokenStore mfaPreAuthTokenStore(AtomicLong ticker) {
            return new MfaPreAuthTokenStore(ticker::get);
        }

        @Bean
        @Primary
        TimeProvider fixedTotpTime() {
            return () -> TOTP_TIME;
        }

        @Bean
        TextEncryptor textEncryptor() {
            return Encryptors.text("test-encryption-key", "0011223344556677");
        }
    }
}
