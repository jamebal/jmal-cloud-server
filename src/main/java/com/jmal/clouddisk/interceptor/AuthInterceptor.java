package com.jmal.clouddisk.interceptor;

import cn.hutool.core.text.CharSequenceUtil;
import com.jmal.clouddisk.dao.IAccessTokenDAO;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.UserAccessTokenDO;
import com.jmal.clouddisk.model.rbac.UserLoginContext;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.impl.RoleService;
import com.jmal.clouddisk.service.impl.UserServiceImpl;
import com.jmal.clouddisk.util.*;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

/**
 * @author jmal
 * @Description 鉴权拦截器
 * @Date 2020-01-31 22:04
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    public static final String JMAL_TOKEN = "jmal-token";

    public static final String REMEMBER_NAME = "rememberName";

    public static final String NAME_HEADER = "name";

    public static final String ACCESS_TOKEN = "access-token";

    public static final String REFRESH_TOKEN = "refresh-token";

    private static final int TWO_HOURS_IN_SECONDS = 2 * 60 * 60; // 7200

    private static final int SECONDS_IN_DAY = 24 * 60 * 60; // 86400
    private static final int NINETY_DAYS_IN_SECONDS = 90 * SECONDS_IN_DAY; // 7776000

    private final IAccessTokenDAO accessTokenDAO;

    private final UserServiceImpl userService;

    private final RoleService roleService;


    @Override
    public boolean preHandle(@NotNull HttpServletRequest request, @NotNull HttpServletResponse response, @NotNull Object handler) {
        // 身份认证
        return authentication(request, response);
    }

    public boolean authentication(@NotNull HttpServletRequest request, @NotNull HttpServletResponse response) {
        String username = getUserNameByHeader(request, response);
        if (!CharSequenceUtil.isBlank(username)) {
            // jmal-token 身份认证通过, 设置该身份的权限
            setAuthorities(username);
            return true;
        }
        returnJson(response);
        return false;
    }

    /***
     * 根据header获取用户名
     * @param request request
     * @return 用户名
     */
    public String getUserNameByHeader(HttpServletRequest request, HttpServletResponse response) {
        String name = request.getHeader(NAME_HEADER);
        String jmalToken = request.getHeader(JMAL_TOKEN);
        if (CharSequenceUtil.isBlank(jmalToken)) {
            jmalToken = request.getParameter(JMAL_TOKEN);
        }
        if (CharSequenceUtil.isBlank(name)) {
            name = request.getParameter(NAME_HEADER);
        }
        if (CharSequenceUtil.isBlank(name)) {
            name = request.getParameter(IUserService.USERNAME);
        }
        if (CharSequenceUtil.isBlank(jmalToken)) {
            jmalToken = getCookie(request, JMAL_TOKEN);
        }
        if (CharSequenceUtil.isBlank(name)) {
            name = getCookie(request, IUserService.USERNAME);
        }
        if (CharSequenceUtil.isBlank(jmalToken)) {
            String refreshToken = getCookie(request, REFRESH_TOKEN);
            if (CharSequenceUtil.isNotBlank(refreshToken)) {
                // 自动续token
                return renewJmalToken(request, response, refreshToken);
            }
            return getUserNameByAccessToken(request);
        }
        return getUserNameByJmalToken(request, response, jmalToken, name);
    }

    /***
     * jmal-token 身份认证通过, 设置该身份的权限
     * @param username username
     */
    public void setAuthorities(String username) {
        List<String> authorities = CaffeineUtil.getAuthoritiesCache(username);
        if (authorities == null || authorities.isEmpty()) {
            authorities = roleService.getAuthorities(username);
            CaffeineUtil.setAuthoritiesCache(username, authorities);
        }
        setAuthorities(username, authorities);
    }

    /***
     * 设置用户登录信息
     * access-token, jmal-token 通用
     * @param username username
     * @param authorities 权限标示列表
     */
    private void setAuthorities(String username, List<String> authorities) {
        ServletRequestAttributes requestAttributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (requestAttributes != null) {
            String userId = CaffeineUtil.getUserIdCache(username);
            if (CharSequenceUtil.isBlank(userId)) {
                userId = userService.getUserIdByUserName(username);
                CaffeineUtil.setUserIdCache(username, userId);
            }
            UserLoginContext userLoginContext = new UserLoginContext();
            userLoginContext.setAuthorities(authorities);
            userLoginContext.setUserId(userId);
            userLoginContext.setUsername(username);
            requestAttributes.setAttribute("user", userLoginContext, 0);
        }
    }

    /***
     * 根据access-token获取用户名
     * @param request request
     * @return 用户名
     */
    public String getUserNameByAccessToken(HttpServletRequest request) {
        String token = request.getHeader(ACCESS_TOKEN);
        if (CharSequenceUtil.isBlank(token)) {
            token = request.getParameter(ACCESS_TOKEN);
        }
        if (CharSequenceUtil.isBlank(token)) {
            return null;
        }
        UserAccessTokenDO userAccessTokenDO = accessTokenDAO.getUserNameByAccessToken(token);
        if (userAccessTokenDO == null) {
            return null;
        }
        String username = userAccessTokenDO.getUsername();
        if (CharSequenceUtil.isBlank(username)) {
            return null;
        }
        // access-token 认证通过 设置该身份的权限
        Completable.fromAction(() -> accessTokenDAO.updateAccessToken(username, userAccessTokenDO.getAccessToken()))
                .subscribeOn(Schedulers.io())
                .doOnError(e -> log.error(e.getMessage(), e))
                .onErrorComplete()
                .subscribe();
        setAuthorities(username);
        return userAccessTokenDO.getUsername();
    }

    /**
     * 根据jmal-token获取用户名
     *
     * @param request   HttpServletRequest
     * @param response  HttpServletResponse
     * @param jmalToken jmal-token
     * @param name      username
     * @return username
     */
    public String getUserNameByJmalToken(HttpServletRequest request, HttpServletResponse response, String jmalToken, String name) {
        if (!CharSequenceUtil.isBlank(jmalToken) && !CharSequenceUtil.isBlank(name)) {
            String hashPassword = userService.getHashPasswordUserName(name);
            if (hashPassword == null) {
                return null;
            }
            String username = TokenUtil.getTokenKey(jmalToken, hashPassword, TokenUtil.SCOPE_SESSION);
            if (username == null && request != null) {
                String refreshToken = getCookie(request, REFRESH_TOKEN);
                if (CharSequenceUtil.isBlank(refreshToken)) {
                    return null;
                }
                // 自动续token
                username = renewJmalToken(request, response, name, hashPassword, refreshToken);
            }
            if (name.equals(username)) {
                return username;
            }
            return null;
        }
        return null;
    }

    /**
     * 自动续token
     */
    private String renewJmalToken(HttpServletRequest request, HttpServletResponse response, String name, String hashPassword, String refreshToken) {
        String username = TokenUtil.getTokenKey(refreshToken, hashPassword, TokenUtil.SCOPE_REFRESH);
        if (name.equals(username)) {
            boolean rememberMe = Boolean.parseBoolean(getCookie(request, REMEMBER_NAME));
            String jmalToken = generateJmalToken(hashPassword, username);
            setRefreshCookie(request, response, hashPassword, username, rememberMe, jmalToken);
            return username;
        }
        return null;
    }

    private String renewJmalToken(HttpServletRequest request, HttpServletResponse response, String refreshToken) {
        String username = TokenUtil.getUsername(refreshToken);
        if (CharSequenceUtil.isBlank(username)) {
            return null;
        }
        String hashPassword = userService.getHashPasswordUserName(username);
        if (CharSequenceUtil.isBlank(hashPassword)) {
            return null;
        }
        return renewJmalToken(request, response, username, hashPassword, refreshToken);
    }

    private static void setJmalTokenCookie(HttpServletRequest request, HttpServletResponse response, String username, String jmalToken) {

        addHttpOnlyCookie(request, response, JMAL_TOKEN, jmalToken, TWO_HOURS_IN_SECONDS);
        addHttpOnlyCookie(request, response, IUserService.USERNAME, username, TWO_HOURS_IN_SECONDS);

        response.addHeader(JMAL_TOKEN, jmalToken);
    }

    /**
     * 生成jmal-token
     *
     * @param hashPassword hashPassword
     * @param username     username
     * @return jmal-token
     */
    public static String generateJmalToken(String hashPassword, String username) {
        LocalDateTime jmalTokenExpiration = LocalDateTime.now();
        // jmal-token 期限为2小时
        jmalTokenExpiration = jmalTokenExpiration.plusSeconds(TWO_HOURS_IN_SECONDS);
        return TokenUtil.createToken(username, hashPassword, jmalTokenExpiration, TokenUtil.SCOPE_SESSION);
    }

    /**
     * 设置 refreshToken
     *
     * @param request      HttpServletRequest
     * @param response     HttpServletResponse
     * @param hashPassword hashPassword
     * @param username     username
     * @param rememberMe   rememberMe
     */
    public static void setRefreshCookie(HttpServletRequest request, HttpServletResponse response, String hashPassword, String username, boolean rememberMe, String jmalToken) {
        LocalDateTime refreshTokenExpiration = LocalDateTime.now();
        // 如果用户勾选了记住我, refreshToken期限为90天, 否则为1天
        int refreshMaxAge = rememberMe ? NINETY_DAYS_IN_SECONDS : SECONDS_IN_DAY;
        refreshTokenExpiration = refreshTokenExpiration.plusSeconds(refreshMaxAge);

        String refreshToken = TokenUtil.createToken(username, hashPassword, refreshTokenExpiration, TokenUtil.SCOPE_REFRESH);
        addHttpOnlyCookie(request, response, REFRESH_TOKEN, refreshToken, refreshMaxAge);
        addHttpOnlyCookie(request, response, REMEMBER_NAME, String.valueOf(rememberMe), refreshMaxAge);

        setJmalTokenCookie(request, response, username, jmalToken);
    }

    private static void addHttpOnlyCookie(HttpServletRequest request, HttpServletResponse response, String name, String value, int maxAge) {

        String scheme = request.getHeader("X-Forwarded-Proto");
        if (CharSequenceUtil.isNotBlank(scheme)) {
            scheme = scheme.split(",")[0].trim();
        } else {
            scheme = request.getScheme();
        }
        boolean isHttps = "https".equalsIgnoreCase(scheme);

        Cookie cookie = new Cookie(name, value);
        cookie.setMaxAge(maxAge);
        cookie.setHttpOnly(true);
        cookie.setPath("/");
        cookie.setSecure(isHttps);
        // SameSite
        cookie.setAttribute("SameSite", "Strict");
        response.addCookie(cookie);
    }

    public static void removeCookies(HttpServletResponse response, String ...keys) {
        for (String key : keys) {
            Cookie cookie = new Cookie(key, null);
            cookie.setMaxAge(0);
            cookie.setPath("/");
            response.addCookie(cookie);
        }
    }

    public static String getCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (cookie.getName().equals(name)) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }

    private void returnJson(HttpServletResponse response) {
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json; charset=utf-8");
        ResponseResult<Object> result = ResultUtil.error(
                ExceptionType.LOGIN_EXCEPTION.getCode(),
                ExceptionType.LOGIN_EXCEPTION.getMsg()
        );
        String json = JacksonUtil.toJSONString(result);

        try (ServletOutputStream out = response.getOutputStream()) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            log.error("Failed to write JSON response", e);
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        } finally {
            removeCookies(response, IUserService.USERNAME, AuthInterceptor.JMAL_TOKEN);
        }
    }
}
