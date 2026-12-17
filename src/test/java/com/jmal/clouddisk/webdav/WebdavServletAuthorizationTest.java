package com.jmal.clouddisk.webdav;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.service.IFileService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.WebResourceRoot;
import org.apache.catalina.realm.GenericPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class WebdavServletAuthorizationTest {

    private final WebResourceRoot resources = mock(WebResourceRoot.class);
    private final ObjectProvider<IFileService> index = indexProvider();
    private final MyWebdavServlet servlet = new MyWebdavServlet(new FileProperties(), index);

    @SuppressWarnings("unchecked")
    private static ObjectProvider<IFileService> indexProvider() {
        return mock(ObjectProvider.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"COPY", "MOVE"})
    void deniesWrongDestinationOwnerWithoutReadingOrChangingAnyResource(String method) throws Exception {
        ReflectionTestUtils.setField(servlet, "resources", resources);
        MockHttpServletRequest request = WebdavPathTest.request(method, "/alice/source.txt");
        request.setUserPrincipal(new GenericPrincipal("alice"));
        request.addHeader("Destination", "/example/remote/dav/other-user/target.txt");
        MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(request, response);
        assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
        verifyNoInteractions(resources, index);
    }

    @Test
    void deniesWrongSourceOwnerBeforeMethodDispatch() throws Exception {
        ReflectionTestUtils.setField(servlet, "resources", resources);
        MockHttpServletRequest request = WebdavPathTest.request("PUT", "/alice/source.txt");
        request.setUserPrincipal(new GenericPrincipal("other-user"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(request, response);
        assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
        verifyNoInteractions(resources, index);
    }

    @ParameterizedTest
    @EnumSource(value = DispatcherType.class, names = "REQUEST", mode = EnumSource.Mode.EXCLUDE)
    void deniesInternalDispatchBeforeAnyResourceAccess(DispatcherType dispatchType) throws Exception {
        ReflectionTestUtils.setField(servlet, "resources", resources);
        MockHttpServletRequest request = WebdavPathTest.request("GET", "/alice/source.txt");
        request.setUserPrincipal(new GenericPrincipal("alice"));
        request.setDispatcherType(dispatchType);
        if (dispatchType == DispatcherType.INCLUDE) {
            request.setAttribute(RequestDispatcher.INCLUDE_REQUEST_URI, "/example/remote/dav/other-user/target.txt");
            request.setAttribute(RequestDispatcher.INCLUDE_PATH_INFO, "/other-user/target.txt");
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(request, response);
        assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
        verifyNoInteractions(resources, index);
    }
}
