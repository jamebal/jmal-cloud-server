package com.jmal.clouddisk.service.impl;

import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.util.BooleanUtil;
import com.jmal.clouddisk.controller.record.LoginResponse;
import com.jmal.clouddisk.dao.ILdapConfigDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.AuthInterceptor;
import com.jmal.clouddisk.model.LdapConfigDO;
import com.jmal.clouddisk.model.LdapConfigDTO;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.model.rbac.ConsumerDTO;
import com.jmal.clouddisk.service.IAuthService;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.impl.MfaPreAuthTokenStore.Purpose;
import com.jmal.clouddisk.util.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.ldap.AuthenticationException;
import org.springframework.ldap.CommunicationException;
import org.springframework.ldap.core.AttributesMapper;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.ldap.core.support.LdapContextSource;
import org.springframework.ldap.query.LdapQuery;
import org.springframework.ldap.query.LdapQueryBuilder;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * @author jmal
 * @Description AuthServiceImpl
 * @Date 2020-01-25 18:52
 */
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements IAuthService {

    private final ILdapConfigDAO ldapConfigDAO;

    private LdapTemplate ldapTemplate;

    private Boolean ldapEnable = false;

    private String ldapLoginName = "uid";

    private final UserLoginHolder userLoginHolder;

    private final UserServiceImpl userService;

    private final MessageUtil messageUtil;

    private final TotpService totpService;

    private final TextEncryptor textEncryptor;

    private final SettingService settingService;

    private final OldPasswordAttemptLimiter oldPasswordAttemptLimiter;

    private final MfaPreAuthTokenStore mfaPreAuthTokenStore;

    public String loginError() {
        return messageUtil.getMessage("login.error");
    }

    @EventListener(ContextRefreshedEvent.class)
    public void onApplicationReady(ContextRefreshedEvent event) {
        if (event.getApplicationContext().getParent() != null) {
            return;
        }
        ThreadUtil.execute(this::init);
    }

    public void init() {
        LdapConfigDO ldapConfigDO = ldapConfigDAO.findOne();
        if (ldapConfigDO != null) {
            LdapConfigDTO ldapConfigDTO = ldapConfigDO.toLdapConfigDTO(textEncryptor);
            LdapContextSource ldapContextSource = loadLdapConfig(ldapConfigDTO);
            ldapTemplate = new LdapTemplate(ldapContextSource);
            ldapEnable = ldapConfigDTO.getEnable();
            ldapLoginName = ldapConfigDO.getLoginName();
        }
    }

    private static LdapContextSource loadLdapConfig(LdapConfigDTO ldapConfigDTO) {
        if (isNotValidDn(ldapConfigDTO.getBaseDN())) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "BaseDN格式错误, 应为 dc=xxx,dc=xxx");
        }
        if (isNotValidDn(ldapConfigDTO.getUserDN())) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "账号格式错误, 应为 cn=xxx,ou=xxx,dc=xxx 或者 uid=xxx,ou=xxx,dc=xxx");
        }
        LdapContextSource contextSource = new LdapContextSource();
        contextSource.setUrl("ldap://" + ldapConfigDTO.getLdapServer());
        contextSource.setUserDn(ldapConfigDTO.getUserDN());
        contextSource.setPassword(ldapConfigDTO.getPassword());
        contextSource.setBase(ldapConfigDTO.getBaseDN());
        contextSource.afterPropertiesSet();
        return contextSource;
    }

    @Override
    public ResponseResult<Object> login(HttpServletRequest request, HttpServletResponse response, ConsumerDTO consumerDTO) {
        if (consumerDTO == null || CharSequenceUtil.isBlank(consumerDTO.getUsername())) {
            return ResultUtil.error(loginError());
        }
        String requestedUsername = consumerDTO.getUsername();
        String password = consumerDTO.getPassword();
        ConsumerDO consumerDO = userService.getUserInfoByUsername(requestedUsername);
        if (consumerDO == null) {
            if (ldapTemplate != null && BooleanUtil.isTrue(ldapEnable)) {
                // ldap登录
                return ldapLogin(request, response, consumerDTO);
            }
            return ResultUtil.error(loginError());
        }
        if (consumerDO.getUsername() == null || !consumerDO.getUsername().equals(requestedUsername)) {
            return ResultUtil.error(loginError());
        }
        if (CharSequenceUtil.isBlank(password) || CharSequenceUtil.isBlank(consumerDO.getPassword())
                || !PasswordHash.validatePassword(password, consumerDO.getPassword())) {
            return ResultUtil.error(loginError());
        }
        return completePasswordLogin(request, response, consumerDTO, consumerDO);
    }

    private ResponseResult<Object> completePasswordLogin(HttpServletRequest request, HttpServletResponse response,
                                                         ConsumerDTO consumerDTO, ConsumerDO consumerDO) {
        if (BooleanUtil.isTrue(consumerDO.getMfaEnabled())) {
            String mfaToken = mfaPreAuthTokenStore.issue(consumerDO.getUsername(), consumerDO.getPassword(), Purpose.VERIFY);
            return ResultUtil.success(new LoginResponse(null, true, mfaToken));
        }
        if (settingService.getMfaForceEnable()) {
            String mfaToken = mfaPreAuthTokenStore.issue(consumerDO.getUsername(), consumerDO.getPassword(), Purpose.INIT_ENROLL);
            return ResultUtil.success(new LoginResponse(true, null, mfaToken));
        }
        return loginValidSuccess(request, response, consumerDTO, consumerDO);
    }

    @Override
    public ResponseResult<Object> verifyTotp(HttpServletRequest request, HttpServletResponse response, ConsumerDTO consumerDTO) {
        if (consumerDTO == null || CharSequenceUtil.hasBlank(consumerDTO.getUsername(), consumerDTO.getMfaToken(), consumerDTO.getMfaCode())) {
            return mfaError();
        }
        String requestedUsername = consumerDTO.getUsername();
        String token = consumerDTO.getMfaToken();
        if (!mfaPreAuthTokenStore.hasActiveToken(token, requestedUsername, Purpose.VERIFY)) {
            return mfaError();
        }
        ConsumerDO consumerDO = userService.getUserInfoByUsername(requestedUsername);
        if (consumerDO == null || consumerDO.getUsername() == null || !consumerDO.getUsername().equals(requestedUsername)
                || !BooleanUtil.isTrue(consumerDO.getMfaEnabled()) || CharSequenceUtil.isBlank(consumerDO.getPassword())) {
            return mfaError();
        }
        if (!mfaPreAuthTokenStore.tryConsume(token, consumerDO.getUsername(), Purpose.VERIFY,
                consumerDO.getPassword(), () -> !totpService.isCodeInvalid(consumerDTO.getMfaCode(), consumerDO.getUsername()))) {
            return mfaError();
        }
        return loginValidSuccess(request, response, consumerDTO, consumerDO);
    }

    @Override
    public ResponseResult<Object> initVerifyTotp(HttpServletRequest request, HttpServletResponse response, ConsumerDTO consumerDTO) {
        if (consumerDTO == null || CharSequenceUtil.hasBlank(consumerDTO.getUsername(), consumerDTO.getMfaToken(),
                consumerDTO.getMfaSecret(), consumerDTO.getMfaCode())) {
            return mfaError();
        }

        String requestedUsername = consumerDTO.getUsername();
        String token = consumerDTO.getMfaToken();
        if (!mfaPreAuthTokenStore.hasActiveToken(token, requestedUsername, Purpose.INIT_ENROLL)) {
            return mfaError();
        }

        ConsumerDO consumerDO = userService.getUserInfoByUsername(requestedUsername);
        if (consumerDO == null || consumerDO.getUsername() == null || !consumerDO.getUsername().equals(requestedUsername)
                || BooleanUtil.isTrue(consumerDO.getMfaEnabled()) || !settingService.getMfaForceEnable()
                || CharSequenceUtil.isBlank(consumerDO.getPassword())) {
            mfaPreAuthTokenStore.invalidateIfMatches(token, requestedUsername, Purpose.INIT_ENROLL);
            return mfaError();
        }

        if (!mfaPreAuthTokenStore.tryConsume(token, consumerDO.getUsername(), Purpose.INIT_ENROLL, consumerDO.getPassword(),
                () -> totpService.isRawCodeValid(consumerDTO.getMfaSecret(), consumerDTO.getMfaCode()))) {
            return mfaError();
        }
        if (!userService.enableMfaIfDisabled(consumerDO.getId(), consumerDTO.getMfaSecret())) {
            return mfaError();
        }
        return loginValidSuccess(request, response, consumerDTO, consumerDO);
    }

    private ResponseResult<Object> mfaError() {
        return ResultUtil.error(messageUtil.getMessage("login.mfaError"));
    }

    private static ResponseResult<Object> loginValidSuccess(HttpServletRequest request, HttpServletResponse response, ConsumerDTO userDTO, ConsumerDO consumerDO) {
        Map<String, String> map = new HashMap<>(3);
        String username = consumerDO.getUsername();
        String hashPassword = consumerDO.getPassword();
        boolean rememberMe = BooleanUtil.isTrue(userDTO.getRememberMe());
        String jmalToken = AuthInterceptor.generateJmalToken(hashPassword, username);
        map.put(AuthInterceptor.JMAL_TOKEN, jmalToken);
        map.put(IUserService.USERNAME, username);
        map.put(IUserService.USER_ID, consumerDO.getId());
        AuthInterceptor.setRefreshCookie(request, response, hashPassword, username, rememberMe, jmalToken);
        return ResultUtil.success(map);
    }

    private ResponseResult<Object> ldapLogin(HttpServletRequest request, HttpServletResponse response, ConsumerDTO consumerDTO) {
        try {
            LdapQuery query = LdapQueryBuilder.query().where(ldapLoginName).is(consumerDTO.getUsername());
            ldapTemplate.authenticate(query, consumerDTO.getPassword());
        } catch (Exception e) {
            return ResultUtil.error(loginError());
        }
        LdapConfigDO ldapConfigDO = ldapConfigDAO.findOne();
        if (ldapConfigDO != null) {
            // 创建账号
            consumerDTO.setRoles(ldapConfigDO.getDefaultRoleList());
            consumerDTO.setShowName(consumerDTO.getUsername());
            ConsumerDO consumerDO = userService.add(consumerDTO);
            return completePasswordLogin(request, response, consumerDTO, consumerDO);
        }
        return ResultUtil.error(loginError());
    }

    /**
     * 验证LDAP DN(Distinguished Name)字符串是否有效
     *
     * @param dn 要验证的DN字符串
     * @return 如果DN无效，则为true；否则为false
     */
    public static boolean isNotValidDn(String dn) {
        if (dn == null || dn.trim().isEmpty()) {
            return true;
        }
        return !VALID_DN_PATTERN.matcher(dn.trim().toLowerCase()).matches();
    }

    // 静态常量定义正则表达式，只允许逗号分隔
    private static final Pattern VALID_DN_PATTERN = Pattern.compile(
            "^(([a-zA-Z0-9]|[a-zA-Z0-9][a-zA-Z0-9\\-]*[a-zA-Z0-9])\\.)*([A-Za-z0-9]|[A-Za-z0-9][A-Za-z0-9\\-]*[A-Za-z0-9])$|^(uid|cn|ou|dc|o|l|st|c)=([^,]*),(uid|cn|ou|dc|o|l|st|c)=([^,]*)((,(uid|cn|ou|dc|o|l|st|c)=([^,]*))*)(,)?$"
    );

    @Override
    public ResponseResult<Object> logout(String token, HttpServletResponse response) {
        String username = userLoginHolder.getUsername();
        CaffeineUtil.removeAuthoritiesCache(username);
        CaffeineUtil.removeUserIdCache(username);
        AuthInterceptor.removeCookies(response, IUserService.USERNAME, AuthInterceptor.JMAL_TOKEN, AuthInterceptor.REFRESH_TOKEN, AuthInterceptor.REMEMBER_NAME);
        return ResultUtil.success();
    }

    @Override
    public ResponseResult<Object> validOldPass(String requestedUserId, String password) {
        String currentUserId = userLoginHolder.getUserId();
        if (CharSequenceUtil.isBlank(currentUserId)) {
            return ResultUtil.error(ExceptionType.LOGIN_EXCEPTION);
        }
        // 请求中的 ID 只用于兼容旧客户端，不能作为查找密码或限流的依据。
        boolean verified = oldPasswordAttemptLimiter.tryVerify(currentUserId,
                () -> (requestedUserId == null || currentUserId.equals(requestedUserId))
                        && matchesOldPassword(currentUserId, password));
        return verified ? ResultUtil.success() : ResultUtil.warning(loginError());
    }

    private boolean matchesOldPassword(String currentUserId, String password) {
        if (CharSequenceUtil.isBlank(password)) {
            return false;
        }
        ConsumerDO user = userService.userInfoById(currentUserId);
        return user != null && CharSequenceUtil.isNotBlank(user.getPassword())
                && PasswordHash.validatePassword(password, user.getPassword());
    }

    @Override
    public ResponseResult<Object> updateLdapConfig(LdapConfigDTO ldapConfigDTO) {
        // 先测试连接
        this.ldapTemplate = testLdapConfig(ldapConfigDTO);
        // 判断操作用户是否为网盘创建者
        String userId = userLoginHolder.getUserId();
        ConsumerDO consumerDO = userService.userInfoById(userId);
        if (!BooleanUtil.isTrue(consumerDO.getCreator())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        LdapConfigDO ldapConfigDO = ldapConfigDTO.toLdapConfigDO(consumerDO.getId(), textEncryptor);
        ldapConfigDAO.save(ldapConfigDO);
        // 重新加载ldap配置
        init();
        return ResultUtil.success();
    }

    @Override
    public LdapTemplate testLdapConfig(LdapConfigDTO ldapConfigDTO) {
        LdapContextSource ldapContextSource = loadLdapConfig(ldapConfigDTO);
        LdapTemplate testLdapTemplate = new LdapTemplate(ldapContextSource);
        try {
            // 使用基本查询，以检查LDAP服务器是否可用
            testLdapTemplate.search(
                    LdapQueryBuilder.query().where("objectClass").is("*"),
                    (AttributesMapper<String>) attributes -> attributes.get("objectClass").get().toString());
            return testLdapTemplate;
        } catch (CommunicationException e) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "地址错误: 请检查LDAP服务器地址");
        } catch (AuthenticationException e) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "认证失败: 请检查 Base DN 或 密码");
        } catch (Exception e) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "配置有误: " + e.getMessage());
        }
    }

    @Override
    public LdapConfigDTO loadLdapConfig() {
        LdapConfigDO ldapConfigDO = ldapConfigDAO.findOne();
        if (ldapConfigDO == null) {
            return null;
        }
        return ldapConfigDO.toLdapConfigDTO();
    }
}


































