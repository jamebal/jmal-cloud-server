package com.jmal.clouddisk.webdav;

import cn.hutool.core.util.StrUtil;
import com.jmal.clouddisk.service.impl.RoleService;
import com.jmal.clouddisk.service.impl.UserServiceImpl;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.PasswordHash;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.apache.catalina.Context;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.realm.GenericPrincipal;
import org.apache.catalina.realm.RealmBase;
import org.apache.tomcat.util.descriptor.web.SecurityConstraint;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.security.Principal;
import java.util.*;

@Component
@RequiredArgsConstructor
public class MyRealm extends RealmBase {

    private final ObjectProvider<UserServiceImpl> userServiceObjectProvider;

    private final ObjectProvider<RoleService> roleServiceObjectProvider;

    /**
     * 删除资源 Options、Head、Trace、Get、PropFind、PropFind、Mkcol、Put、Post、Copy、Move、Delete。
     */
    private static final List<WebdavMethod> DELETES_METHODS = Arrays.asList(WebdavMethod.GET, WebdavMethod.HEAD, WebdavMethod.TRACE, WebdavMethod.OPTIONS, WebdavMethod.PROPFIND, WebdavMethod.PROPPATCH, WebdavMethod.MKCOL, WebdavMethod.PUT, WebdavMethod.POST, WebdavMethod.COPY, WebdavMethod.MOVE, WebdavMethod.DELETE, WebdavMethod.LOCK, WebdavMethod.UNLOCK);
    /**
     * 修改资源 Options、Head、Trace、Get、PropFind、PropFind、Mkcol、Put、Post、Copy、Move。
     */
    private static final List<WebdavMethod> UPDATE_METHODS = Arrays.asList(WebdavMethod.GET, WebdavMethod.HEAD, WebdavMethod.TRACE, WebdavMethod.OPTIONS, WebdavMethod.PROPFIND, WebdavMethod.PROPPATCH, WebdavMethod.MKCOL, WebdavMethod.PUT, WebdavMethod.POST, WebdavMethod.COPY, WebdavMethod.MOVE, WebdavMethod.LOCK, WebdavMethod.UNLOCK);
    /**
     * 创建资源 Options、Head、Trace、Get、PropFind、PropFind、Mkcol、Lock、UnLock、Put、Post。
     */
    private static final List<WebdavMethod> UPLOAD_METHODS = Arrays.asList(WebdavMethod.GET, WebdavMethod.HEAD, WebdavMethod.TRACE, WebdavMethod.OPTIONS, WebdavMethod.PROPFIND, WebdavMethod.PROPPATCH, WebdavMethod.MKCOL, WebdavMethod.PUT, WebdavMethod.POST, WebdavMethod.LOCK, WebdavMethod.UNLOCK);
    /**
     * 浏览检索资源 Options、Head、Trace、Get、PropFind、PropFind。
     */
    private static final List<WebdavMethod> LIST_METHODS = Arrays.asList(WebdavMethod.GET, WebdavMethod.HEAD, WebdavMethod.TRACE, WebdavMethod.OPTIONS, WebdavMethod.PROPFIND, WebdavMethod.PROPPATCH);

    private static final List<String> DEFAULT_ROLES = List.of("webdav");

    @Override
    protected String getPassword(String username) {
        return null;
    }

    @Override
    protected Principal getPrincipal(String username) {
        return new GenericPrincipal(username, DEFAULT_ROLES);
    }

    @Override
    public Principal authenticate(String username, String password) {
        String hashPassword = userServiceObjectProvider.getObject().getHashPasswordUserName(username);
        if (StrUtil.isBlank(hashPassword)) {
            return null;
        }
        boolean valid = PasswordHash.validatePassword(password, hashPassword);
        return valid ? getPrincipal(username) : null;
    }

    @Override
    public boolean hasResourcePermission(Request request, Response response, SecurityConstraint[] constraints, Context context)
            throws IOException {
        if (!WebdavPath.isDirectRequest(request) || !WebdavPath.isCanonicalSource(request)) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return false;
        }

        Principal principal = request.getUserPrincipal();
        if (!WebdavPath.isOwner(request.getPathInfo(), principal) ||
                allowMethods(principal.getName()).stream().noneMatch(method -> method.code.equals(request.getMethod()))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return false;
        }
        return true;
    }

    /***
     * 根据该用户拥有的权限获取允许访问的方法列表
     * @return 允许访问的方法列表
     */
    public List<WebdavMethod> allowMethods(String username) {
        int maxAuthority = maxAuthority(username);
        return switch (maxAuthority) {
            case 3 -> DELETES_METHODS;
            case 2 -> UPDATE_METHODS;
            case 1 -> UPLOAD_METHODS;
            case 0 -> LIST_METHODS;
            default -> new ArrayList<>(0);
        };
    }

    /***
     * 用户的最大权限
     *  delete > update > upload > list
     *     3   >   2    >   1    >   0
     * @return delete/update/upload/list
     */
    public int maxAuthority(String username) {
        List<String> authorities = CaffeineUtil.getAuthoritiesCache(username);
        if (authorities == null) {
            authorities = roleServiceObjectProvider.getObject().getAuthorities(username);
        }

        Map<String, Integer> authorityMap = Map.of(
                "cloud:file:delete", 3,
                "cloud:file:update", 2,
                "cloud:file:upload", 1
        );

        return authorities.stream()
                .filter(authority -> authority.startsWith("cloud:file:"))
                .map(authorityMap::get)
                .filter(Objects::nonNull)
                .max(Comparator.comparingInt(Integer::intValue))
                .orElse(0);
    }
}
