package com.jmal.clouddisk.webdav;

import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.service.impl.LogService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.Request;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.security.Principal;
import java.util.Arrays;
import java.util.List;

@Component
public class WebdavAuthenticator extends BasicAuthenticator {

    /**
     * 不记录日志的方法 Get、PropFind、PropFind、Lock。
     */
    private static final List<String> NO_LOG_METHODS = Arrays.asList(WebdavMethod.GET.getCode(), WebdavMethod.PROPFIND.getCode(), WebdavMethod.LOCK.getCode(), WebdavMethod.UNLOCK.getCode());

    private final ObjectProvider<LogService> logServiceObjectProvider;

    public WebdavAuthenticator(ObjectProvider<LogService> logServiceObjectProvider) {
        this.logServiceObjectProvider = logServiceObjectProvider;
    }

    @Override
    protected boolean doAuthenticate(Request request, HttpServletResponse response) throws IOException {
        long time = System.currentTimeMillis();
        boolean auth = super.doAuthenticate(request, response);
        recordLog(request, response, time, auth);
        return auth;
    }

    /**
     * 记录webDAV请求日志
     */
    private void recordLog(HttpServletRequest request, HttpServletResponse response, long time, boolean authenticated) {
        if (response.getStatus() == HttpServletResponse.SC_BAD_REQUEST || NO_LOG_METHODS.contains(request.getMethod())) {
            return;
        }
        LogOperation logOperation = new LogOperation();
        logOperation.setTime(System.currentTimeMillis() - time);
        Principal principal = authenticated ? request.getUserPrincipal() : null;
        logOperation.setUsername(principal == null ? null : principal.getName());
        logOperation.setOperationModule("WEBDAV");
        logOperation.setOperationFun("WebDAV请求");
        logOperation.setType(LogOperation.Type.WEBDAV.name());
        logServiceObjectProvider.getObject().addLogBefore(logOperation, null, request, response);
    }

}
