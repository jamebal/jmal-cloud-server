package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.acpect.PermissionAspect;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.config.WebConfig;
import com.jmal.clouddisk.controller.rest.AuthController;
import com.jmal.clouddisk.dao.IAccessTokenDAO;
import com.jmal.clouddisk.dao.ILdapConfigDAO;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.AuthInterceptor;
import com.jmal.clouddisk.interceptor.DirectFileInterceptor;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import com.jmal.clouddisk.interceptor.PreFileInterceptor;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.MessageUtil;
import com.jmal.clouddisk.util.PasswordHash;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(AuthControllerOldPasswordTest.MvcConfig.class)
@MockitoBean(types = {IAccessTokenDAO.class, ILdapConfigDAO.class, CommonUserService.class, TotpService.class,
        TextEncryptor.class, SettingService.class, FileInterceptor.class, ShareFileInterceptor.class,
        DirectFileInterceptor.class, PreFileInterceptor.class})
class AuthControllerOldPasswordTest {

    private static final String ROUTE = "/api/valid-old-pass";
    private static final String USERNAME = "old-password-validator";
    private static final String USER_ID = "old-password-user-id";
    private static final String PASSWORD = "my-test-password";
    private static final String HASH = PasswordHash.createHash(PASSWORD);
    private static final String LOGIN_ERROR = "Invalid username or password";

    @Autowired
    private WebApplicationContext context;

    @MockitoBean
    private UserServiceImpl users;

    @MockitoBean
    private RoleService roles;

    @MockitoBean
    private MessageUtil messages;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        when(users.getHashPasswordUserName(USERNAME)).thenReturn(HASH);
        when(users.getUserIdByUserName(USERNAME)).thenReturn(USER_ID);
        when(roles.getAuthorities(USERNAME)).thenReturn(List.of("cloud:file:list"));
        when(messages.getMessage("login.error")).thenReturn(LOGIN_ERROR);
    }

    @AfterEach
    void clearAuthenticationCache() {
        CaffeineUtil.removeAuthoritiesCache(USERNAME);
        CaffeineUtil.removeUserIdCache(USERNAME);
    }

    @Test
    void requiresLoginThroughWebConfig() throws Exception {
        mvc.perform(request("""
                {"id":"old-password-user-id","username":"old-password-validator","password":"my-test-password"}
                """).header(AuthInterceptor.NAME_HEADER, USERNAME))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ExceptionType.LOGIN_EXCEPTION.getCode()));
        verifyNoInteractions(users);
    }

    @Test
    void acceptsOwnPasswordWithoutUserListPermissionWithOrWithoutId() throws Exception {
        ConsumerDO user = new ConsumerDO();
        user.setPassword(HASH);
        when(users.userInfoById(USER_ID)).thenReturn(user);

        mvc.perform(authenticated("""
                {"id":"old-password-user-id","password":"my-test-password"}
                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        mvc.perform(authenticated("""
                {"username":"some-other-username","password":"my-test-password"}
                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    void rejectsOtherIdEvenWithUserListPermissionBeforePasswordLookup() throws Exception {
        when(roles.getAuthorities(USERNAME)).thenReturn(List.of("sys:user:list"));
        ConsumerDO otherUser = new ConsumerDO();
        otherUser.setPassword(PasswordHash.createHash("other-test-password"));
        when(users.userInfoById("some-other-id")).thenReturn(otherUser);

        mvc.perform(authenticated("""
                {"id":"some-other-id","password":"other-test-password"}
                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ExceptionType.WARNING.getCode()))
                .andExpect(jsonPath("$.message").value(LOGIN_ERROR));
        verify(users, never()).userInfoById(any());
    }

    private static MockHttpServletRequestBuilder request(String body) {
        return post(ROUTE).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder authenticated(String body) {
        return request(body).header(AuthInterceptor.NAME_HEADER, USERNAME)
                .header(AuthInterceptor.JMAL_TOKEN, AuthInterceptor.generateJmalToken(HASH, USERNAME));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @ImportAutoConfiguration(AopAutoConfiguration.class)
    @Import({WebConfig.class, FileProperties.class, AuthInterceptor.class, UserLoginHolder.class,
            PermissionAspect.class, AuthController.class, AuthServiceImpl.class, OldPasswordAttemptLimiter.class,
            MfaPreAuthTokenStore.class})
    static class MvcConfig { }
}
