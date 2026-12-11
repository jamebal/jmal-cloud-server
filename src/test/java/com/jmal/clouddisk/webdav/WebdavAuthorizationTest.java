package com.jmal.clouddisk.webdav;

import com.jmal.clouddisk.service.impl.RoleService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.Realm;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.realm.GenericPrincipal;
import org.apache.tomcat.util.descriptor.web.LoginConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebdavAuthorizationTest {

    private static final String OWNER = "webdav-test-owner";
    private static final String PATH = "/" + OWNER + "/notes.txt";
    private static final Principal OWNER_PRINCIPAL = new GenericPrincipal(OWNER, List.of("webdav"));

    private Request mappedRequest(String method) {
        Request request = mock(Request.class);
        when(request.getRequestURI()).thenReturn("/cloud/remote/dav" + PATH);
        when(request.getContextPath()).thenReturn("/cloud");
        when(request.getServletPath()).thenReturn("/remote/dav");
        when(request.getPathInfo()).thenReturn(PATH);
        when(request.getDispatcherType()).thenReturn(DispatcherType.REQUEST);
        when(request.getMethod()).thenReturn(method);
        when(request.getCoyoteRequest()).thenReturn(new org.apache.coyote.Request());
        return request;
    }

    @Test
    void validBasicCredentialsRegisterAuthenticatedOwner() throws Exception {
        Realm realm = mock(Realm.class);
        Context context = mock(Context.class);
        when(context.getRealm()).thenReturn(realm);
        when(realm.authenticate(OWNER, "test-password")).thenReturn(OWNER_PRINCIPAL);
        BasicAuthenticator authenticator = new BasicAuthenticator();
        authenticator.setContainer(context);
        Request request = mappedRequest("PROPFIND");
        setCredentials(request, OWNER, "test-password");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(authenticator.doAuthenticate(request, response));
        verify(request).setUserPrincipal(OWNER_PRINCIPAL);
        verify(request).setAuthType(HttpServletRequest.BASIC_AUTH);
        assertEquals(200, response.getStatus());
    }

    @Test
    void unauthenticatedRequestGetsBasicChallenge() throws Exception {
        Context context = mock(Context.class);
        when(context.getLoginConfig()).thenReturn(new LoginConfig("BASIC", "test-dav", null, null));
        BasicAuthenticator authenticator = new BasicAuthenticator();
        authenticator.setContainer(context);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(authenticator.doAuthenticate(mappedRequest("GET"), response));
        assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());
        assertEquals("Basic realm=\"test-dav\"", response.getHeader("WWW-Authenticate"));
    }

    @Test
    void authenticatorChecksThePrincipalReturnedByRealmBeforeRegistering() throws Exception {
        Realm realm = mock(Realm.class);
        Context context = mock(Context.class);
        when(context.getRealm()).thenReturn(realm);
        when(realm.authenticate(OWNER, "test-password")).thenReturn(new GenericPrincipal("other-owner"));
        BasicAuthenticator authenticator = new BasicAuthenticator();
        authenticator.setContainer(context);
        Request request = mappedRequest("PROPFIND");
        setCredentials(request, OWNER, "test-password");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(authenticator.doAuthenticate(request, response));
        verify(request, never()).setUserPrincipal(any());
        assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
    }

    @Test
    void cachedAuthenticationStillRequiresTheMappedOwner() throws Exception {
        BasicAuthenticator authenticator = new BasicAuthenticator();
        Request request = mappedRequest("GET");
        when(request.getUserPrincipal()).thenReturn(OWNER_PRINCIPAL);
        assertTrue(authenticator.doAuthenticate(request, new MockHttpServletResponse()));

        when(request.getUserPrincipal()).thenReturn(new GenericPrincipal(OWNER.toUpperCase(java.util.Locale.ROOT)));
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(authenticator.doAuthenticate(request, response));
        assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
        assertNull(response.getHeader("WWW-Authenticate"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void realmDeniesMissingOrWrongPrincipalBeforeAnyRoleLookup() throws Exception {
        ObjectProvider<RoleService> roles = mock(ObjectProvider.class);
        MyRealm realm = new MyRealm(null, roles);
        Request request = mappedRequest("GET");
        Response response = mock(Response.class);
        assertFalse(realm.hasResourcePermission(request, response, null, null));
        when(request.getUserPrincipal()).thenReturn(new GenericPrincipal(OWNER + "-different"));
        assertFalse(realm.hasResourcePermission(request, response, null, null));
        verify(response, times(2)).sendError(HttpServletResponse.SC_FORBIDDEN);
        verifyNoInteractions(roles);
    }

    @ParameterizedTest
    @CsvSource({"list,GET,true", "list,PUT,false", "upload,PUT,true", "upload,COPY,false", "update,MOVE,true",
            "update,DELETE,false", "delete,DELETE,true", "delete,UNKNOWN,false"})
    @SuppressWarnings("unchecked")
    void realmReevaluatesOriginalMethodForAuthenticatedOrCachedPrincipal(String authority, String method, boolean allowed)
            throws Exception {
        ObjectProvider<RoleService> roles = mock(ObjectProvider.class);
        RoleService roleService = mock(RoleService.class);
        when(roles.getObject()).thenReturn(roleService);
        when(roleService.getAuthorities(OWNER)).thenReturn(List.of("cloud:file:" + authority));
        Request request = mappedRequest(method);
        when(request.getUserPrincipal()).thenReturn(OWNER_PRINCIPAL);
        assertTrue(new BasicAuthenticator().doAuthenticate(request, new MockHttpServletResponse()));

        Response response = mock(Response.class);
        assertEquals(allowed, new MyRealm(null, roles).hasResourcePermission(request, response, null, null));
        verify(roleService).getAuthorities(OWNER);
        if (!allowed) {
            verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        } else {
            verifyNoInteractions(response);
        }
    }

    private static void setCredentials(Request req, String user, String password) {
        String credentials = Base64.getEncoder().encodeToString((user + ':' + password).getBytes(StandardCharsets.UTF_8));
        req.getCoyoteRequest().getMimeHeaders().addValue("Authorization").setString("Basic " + credentials);
    }
}
