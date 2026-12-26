package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.acpect.LogOperatingAspect;
import com.jmal.clouddisk.acpect.PermissionAspect;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.config.WebConfig;
import com.jmal.clouddisk.controller.rest.UserController;
import com.jmal.clouddisk.dao.IAccessTokenDAO;
import com.jmal.clouddisk.dao.IGroupDAO;
import com.jmal.clouddisk.dao.ILogDAO;
import com.jmal.clouddisk.dao.IRoleDAO;
import com.jmal.clouddisk.dao.IUserDAO;
import com.jmal.clouddisk.dao.IWebsiteSettingDAO;
import com.jmal.clouddisk.dao.util.MyUpdate;
import com.jmal.clouddisk.exception.CommonExceptionHandler;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.AuthInterceptor;
import com.jmal.clouddisk.interceptor.DirectFileInterceptor;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import com.jmal.clouddisk.interceptor.PreFileInterceptor;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.listener.FileMonitor;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.PasswordHash;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(UserMutationMvcTest.MvcConfig.class)
@MockitoBean(types = {IRoleDAO.class, IGroupDAO.class, IWebsiteSettingDAO.class, IAccessTokenDAO.class,
        UserFileService.class, MessageService.class, IShareService.class, FileMonitor.class, TextEncryptor.class,
        FileInterceptor.class, ShareFileInterceptor.class, DirectFileInterceptor.class, PreFileInterceptor.class})
class UserMutationMvcTest {
    private static final String NAME = "user-mutation-mvc";
    private static final String USER_ID = "user-mutation-mvc-id";
    private static final String OTHER = "user-mutation-other-id";
    private static final String OLD = "mvc-old-password";
    private static final String NEW = "mvc-new-password";
    private static final String OLD_HASH = PasswordHash.createHash(OLD);
    private static final String BASE = "/api/user/";

    @Autowired WebApplicationContext context;
    @MockitoBean IUserDAO users;
    @MockitoBean RoleService roles;
    @MockitoBean ILogDAO logs;
    private MockMvc mvc;
    private ConsumerDO account;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        account = new ConsumerDO();
        account.setId(USER_ID);
        account.setUsername(NAME);
        account.setShowName("Current account");
        account.setPassword(OLD_HASH);
        when(users.findByUsername(NAME)).thenReturn(account);
        when(users.findById(USER_ID)).thenReturn(account);
        when(roles.getAuthorities(NAME)).thenReturn(List.of("sys:user:update"));
    }

    @AfterEach
    void cleanCache() {
        CaffeineUtil.removeAuthoritiesCache(NAME);
        CaffeineUtil.removeUserIdCache(NAME);
        CaffeineUtil.removeConsumerByUsernameCache(NAME);
    }

    @Test
    void loginAndServiceChecksApplyToAllThreeRoutes() throws Exception {
        for (String route : List.of("update", "update-pass", "reset-pass")) {
            mvc.perform(put(BASE + route).accept(MediaType.APPLICATION_JSON).param("id", OTHER)
                            .header(AuthInterceptor.NAME_HEADER, NAME))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(ExceptionType.LOGIN_EXCEPTION.getCode()));
            mvc.perform(authenticate(put(BASE + route)).param("id", OTHER).param("password", NEW)
                            .param("creator", "true").param("username", "untrusted-name"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(ExceptionType.PERMISSION_DENIED.getCode()));
        }
        verify(users, never()).findById(OTHER);
        verify(users, never()).updateExisting(any(), any(), any());
    }

    @Test
    void generalPermissionAllowsSelfProfileWithManagementFieldsIgnored() throws Exception {
        when(users.updateExisting(eq(USER_ID), isNull(), any())).thenReturn(true);
        mvc.perform(authenticate(multipart(HttpMethod.PUT, BASE + "update"))
                        .param("id", USER_ID).param("showName", "Updated display name")
                        .param("roles", "Administrators").param("groups[0]", "privileged-group").param("quota", "100")
                        .param("password", NEW).param("creator", "true").param("mfaSecret", "not-a-profile-field"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        var updates = ArgumentCaptor.forClass(MyUpdate.class);
        verify(users).updateExisting(eq(USER_ID), isNull(), updates.capture());
        assertEquals(Set.of("showName", "updatedTime"), updates.getValue().getOperations().keySet());
    }

    @Test
    void selfServicePasswordChangeBindsOldPasswordAndAuditsWithoutSecrets() throws Exception {
        when(users.updateExisting(eq(USER_ID), eq(OLD_HASH), any())).thenReturn(true);
        mvc.perform(authenticate(multipart(HttpMethod.PUT, BASE + "update-pass"))
                        .param("id", USER_ID).param("password", NEW))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(ExceptionType.WARNING.getCode()));
        mvc.perform(authenticate(multipart(HttpMethod.PUT, BASE + "update-pass"))
                        .param("id", USER_ID).param("password", NEW).param("oldPassword", OLD))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").doesNotExist());
        verify(users).updateExisting(eq(USER_ID), eq(OLD_HASH), any());
        var audit = ArgumentCaptor.forClass(LogOperation.class);
        verify(logs, timeout(5000).times(2)).save(audit.capture());
        for (LogOperation entry : audit.getAllValues()) {
            assertEquals(BASE + "update-pass", entry.getUrl());
            assertEquals(NAME, entry.getUsername());
            String metadata = entry.getUrl() + entry.getOperationFun() + entry.getRemarks();
            assertFalse(metadata.contains(OLD));
            assertFalse(metadata.contains(NEW));
            assertFalse(metadata.contains(OLD_HASH));
        }
    }

    private static MockHttpServletRequestBuilder authenticate(MockHttpServletRequestBuilder request) {
        return request.accept(MediaType.APPLICATION_JSON).header(AuthInterceptor.NAME_HEADER, NAME)
                .header(AuthInterceptor.JMAL_TOKEN, AuthInterceptor.generateJmalToken(OLD_HASH, NAME));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @ImportAutoConfiguration(AopAutoConfiguration.class)
    @Import({WebConfig.class, FileProperties.class, AuthInterceptor.class, UserLoginHolder.class, PermissionAspect.class,
            LogOperatingAspect.class, LogService.class, UserController.class, UserServiceImpl.class,
            CommonUserService.class, OldPasswordAttemptLimiter.class, CommonExceptionHandler.class})
    static class MvcConfig { }
}
