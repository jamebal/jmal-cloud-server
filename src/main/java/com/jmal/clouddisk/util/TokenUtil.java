package com.jmal.clouddisk.util;


import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.jwt.JWTUtil;
import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTCreator;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.interfaces.Claim;
import com.auth0.jwt.interfaces.DecodedJWT;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.Date;
import java.util.Map;

/**
 * @author jmal
 */
public class TokenUtil {

    public static final String SCOPE_CLAIM = "scope";
    public static final String SCOPE_SESSION = "session";
    public static final String SCOPE_REFRESH = "refresh";

    /**
     * 生成token
     *
     * @param key token key
     * @param password password
     * @param localDataTime 过期时间
     * @return token
     */
    public static String createToken(String key, String password, LocalDateTime localDataTime) {
        return createToken(key, password, localDataTime, null);
    }

    public static String createToken(String key, String password, LocalDateTime localDataTime, String scope) {
        JWTCreator.Builder builder = JWT.create();
        builder.withClaim("username", key);
        if (CharSequenceUtil.isNotBlank(scope)) {
            builder.withClaim(SCOPE_CLAIM, scope);
        }
        if (localDataTime != null) {
            builder.withExpiresAt(Date.from(localDataTime.atZone(ZoneId.systemDefault()).toInstant()));
        }
        byte[] keyBytes = password.getBytes(StandardCharsets.UTF_8);
        return builder.sign(Algorithm.HMAC256(keyBytes));

    }

    public static String getUsername(String token) {
        try {
            cn.hutool.jwt.JWT jwt = JWTUtil.parseToken(token);
            return jwt.getPayload().getClaimsJson().getStr("username");
        } catch (Exception e) {
            return null;
        }
    }

    public static String getTokenKey(String token, String password) {
        return getTokenKey(token, password, SCOPE_SESSION);
    }

    public static String getTokenKey(String token, String password, String expectedScope) {
        Map<String, Claim> claims = verifyToken(token, password);
        Claim userNameClaim = claims.get("username");
        String username = userNameClaim == null ? null : userNameClaim.asString();
        if (CharSequenceUtil.isBlank(username)) {
            return null;
        }
        if (claims.containsKey(SCOPE_CLAIM)) {
            String actualScope = claims.get(SCOPE_CLAIM).asString();
            return CharSequenceUtil.isNotBlank(expectedScope) && expectedScope.equals(actualScope) ? username : null;
        }
        // 兼容升级前签发的会话令牌和刷新令牌。
        return expectedScope == null || SCOPE_SESSION.equals(expectedScope) || SCOPE_REFRESH.equals(expectedScope)
                ? username : null;
    }

    private static Map<String, Claim> verifyToken(String token, String password) {
        DecodedJWT jwt;
        try {
            JWTVerifier verifier = JWT.require(Algorithm.HMAC256(password)).build();
            jwt = verifier.verify(token);
        } catch (Exception e) {
            return Collections.emptyMap();
        }
        if (jwt != null) {
            return jwt.getClaims();
        }
        return Collections.emptyMap();
    }

}
