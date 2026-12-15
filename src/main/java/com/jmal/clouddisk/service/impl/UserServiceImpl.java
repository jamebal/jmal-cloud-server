package com.jmal.clouddisk.service.impl;

import cn.hutool.core.codec.Base64;
import cn.hutool.core.convert.Convert;
import cn.hutool.core.io.file.PathUtil;
import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IAccessTokenDAO;
import com.jmal.clouddisk.dao.IGroupDAO;
import com.jmal.clouddisk.dao.IRoleDAO;
import com.jmal.clouddisk.dao.IUserDAO;
import com.jmal.clouddisk.dao.IWebsiteSettingDAO;
import com.jmal.clouddisk.dao.mapping.CommonField;
import com.jmal.clouddisk.dao.mapping.UserField;
import com.jmal.clouddisk.dao.util.MyQuery;
import com.jmal.clouddisk.dao.util.MyUpdate;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.listener.FileMonitor;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.WebsiteSettingDO;
import com.jmal.clouddisk.model.query.QueryUserDTO;
import com.jmal.clouddisk.model.rbac.ConsumerBase;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.model.rbac.ConsumerDTO;
import com.jmal.clouddisk.model.rbac.Personalization;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.PasswordHash;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.SystemUtil;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.BeanUtils;
import org.springframework.data.domain.Page;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Paths;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * @author jmal
 * @Description UserServiceImpl
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class UserServiceImpl implements IUserService {

    public static final String COLLECTION_NAME = "user";

    private static final int MFA_ENABLE_LOCK_COUNT = 64;

    private final Object[] mfaEnableLocks = new Object[MFA_ENABLE_LOCK_COUNT];

    {
        Arrays.setAll(mfaEnableLocks, index -> new Object());
    }

    private final IUserDAO userDAO;

    private final IRoleDAO roleDAO;

    private final IGroupDAO groupDAO;

    private final IWebsiteSettingDAO websiteSettingDAO;

    private final CommonUserService commonUserService;

    private final UserFileService userFileService;

    private final MessageService messageService;

    private final IShareService shareService;

    private final RoleService roleService;

    private final IAccessTokenDAO accessTokenDAO;

    private final FileProperties fileProperties;

    private final UserLoginHolder userLoginHolder;

    private final FileMonitor fileMonitor;

    private final TextEncryptor textEncryptor;

    private final OldPasswordAttemptLimiter oldPasswordAttemptLimiter;

    @Override
    public synchronized ConsumerDO add(ConsumerDTO consumerDTO) {
        String username = consumerDTO.getUsername();
        checkUsername(username);
        ConsumerDO consumerDO;
        ConsumerDO user1 = getUserInfoByUsername(username);
        if (user1 == null) {
            if (consumerDTO.getQuota() == null) {
                consumerDTO.setQuota(10);
            }
            String originalPwd = consumerDTO.getPassword();
            encryption(consumerDTO, originalPwd);
            consumerDO = new ConsumerDO();
            BeanUtils.copyProperties(consumerDTO, consumerDO);
            consumerDO.setCreatedTime(Instant.now());
            consumerDO.setId(null);
            // 新建用户目录
            createUserDir(consumerDO.getUsername());
            consumerDO = userDAO.save(consumerDO);
            // 更新用户缓存
            CaffeineUtil.setConsumerByUsernameCache(consumerDO.getUsername(), consumerDO);
        } else {
            throw new CommonException(ExceptionType.WARNING.getCode(), "该用户已存在");
        }
        return consumerDO;
    }

    private void checkUsername(String username) {
        if (isNotValidUsername(username)) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "非法的用户名格式");
        }
        if (fileProperties.notAllowUsername(username)) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "请使用其他用户名");
        }
    }

    /**
     * 验证用户名是否安全
     */
    public static boolean isNotValidUsername(String username) {
        if (username == null || username.isEmpty()) {
            return true;
        }

        // 只允许字母、数字、下划线、连字符
        return !username.matches("^[a-zA-Z0-9_-]+$");
    }

    /**
     * 新建用户目录
     *
     * @param username 用户名
     */
    private void createUserDir(String username) {
        // 新建用户目录
        PathUtil.mkdir(Paths.get(fileProperties.getRootDir(), username));
    }

    @Override
    public ResponseResult<Object> delete(List<String> idList) {
        String currentUserId = userLoginHolder.getUserId();
        if (idList.contains(currentUserId)) {
            return ResultUtil.warning("不能删除自己");
        }
        List<ConsumerDO> userList = userDAO.findAllById(idList);
        // 过滤掉创建者
        ConsumerDO creator = userList.stream().filter(user -> user.getCreator() != null && user.getCreator()).findAny().orElse(null);
        if (creator != null) {
            idList = idList.stream().filter(id -> !id.equals(creator.getId())).toList();
            userList.remove(creator);
        }
        // 删除关联文件
        userFileService.deleteAllByUser(userList);
        // 删除关联分享
        shareService.deleteAllByUser(userList);
        // 删除关联token
        accessTokenDAO.deleteAllByUser(userList);
        // 删除用户缓存
        CaffeineUtil.removeConsumerListByUsernameCache(userList);
        userDAO.deleteAllById(idList);
        return ResultUtil.success();
    }

    @Override
    public ResponseResult<Object> update(ConsumerDTO user, MultipartFile blobAvatar) {
        ConsumerDO actor = requireMutationActor();
        boolean admin = roleService.isAdministrator(actor);
        String requestedId = user.getId();
        String requestedName = user.getUsername();
        ConsumerDO target;
        if (!CharSequenceUtil.isBlank(requestedId)) {
            if (!admin && !actor.getId().equals(requestedId)) {
                return ResultUtil.error(ExceptionType.PERMISSION_DENIED);
            }
            target = actor.getId().equals(requestedId) ? actor : userDAO.findById(requestedId);
        } else if (!CharSequenceUtil.isBlank(requestedName)) {
            if (!admin && !requestedName.equals(actor.getUsername())) {
                return ResultUtil.error(ExceptionType.PERMISSION_DENIED);
            }
            target = requestedName.equals(actor.getUsername()) ? actor : userDAO.findByUsername(requestedName);
        } else {
            return ResultUtil.error(ExceptionType.MISSING_PARAMETERS);
        }
        if (target == null) {
            return ResultUtil.error(ExceptionType.USER_NOT_FIND);
        }

        MyUpdate update = new MyUpdate();
        if (!CharSequenceUtil.isBlank(user.getShowName())) {
            update.set(UserField.SHOW_NAME.getLogical(), user.getShowName());
        }
        if (!CharSequenceUtil.isBlank(user.getSlogan())) {
            update.set("slogan", user.getSlogan());
        }
        if (user.getIntroduction() != null) {
            update.set("introduction", CharSequenceUtil.isBlank(user.getIntroduction()) ? "" : user.getIntroduction());
        }
        if (user.getWebpDisabled() != null) {
            update.set(UserField.WEBP_DISABLED.getLogical(), user.getWebpDisabled());
        }

        // Older profile forms send the whole user view. Never copy admin or credential fields from it for self-service.
        boolean membershipChanged = admin && (user.getRoles() != null || user.getGroups() != null);
        if (admin) {
            if (user.getQuota() != null) {
                update.set("quota", user.getQuota());
            }
            if (user.getRoles() != null) {
                update.set(RoleService.ROLES, user.getRoles());
            }
            if (user.getGroups() != null) {
                update.set("groups", user.getGroups());
            }
        }

        String avatar = updateAvatar(user.getAvatar(), blobAvatar, target, update);
        if (update.getOperations().isEmpty()) {
            return ResultUtil.success(avatar);
        }
        if (!updateExistingConsumer(target.getId(), null, update)) {
            return ResultUtil.error(ExceptionType.USER_NOT_FIND);
        }
        if (membershipChanged) {
            Completable.fromAction(() -> roleService.refreshUserAuthoritiesCache(target.getUsername()))
                    .subscribeOn(Schedulers.io())
                    .doOnError(e -> log.error("Failed to refresh user permissions", e))
                    .onErrorComplete()
                    .subscribe();
        }
        return ResultUtil.success(avatar);
    }

    private String updateAvatar(String avatar, MultipartFile blobAvatar, ConsumerDO target, MyUpdate update) {
        if (blobAvatar != null) {
            UploadApiParamDTO upload = new UploadApiParamDTO();
            upload.setUserId(target.getId());
            upload.setUsername(target.getUsername());
            upload.setFilename("avatar-" + System.currentTimeMillis());
            upload.setFile(blobAvatar);
            String fileId = userFileService.uploadConsumerImage(upload);
            update.set("avatar", fileId);
            return fileId;
        }
        if (!CharSequenceUtil.isBlank(avatar)) {
            if (!avatar.equals(target.getAvatar())) {
                userFileService.setPublic(avatar);
                update.set("avatar", avatar);
            }
            return avatar;
        }
        return "";
    }

    @Override
    public ResponseResult<ConsumerDTO> userInfo(String id) {
        ConsumerDO consumer = userDAO.findById(id);
        return getConsumerDTOResponseResult(consumer);
    }

    @NotNull
    private ResponseResult<ConsumerDTO> getConsumerDTOResponseResult(ConsumerDO consumer) {
        if (consumer == null) {
            return ResultUtil.success(new ConsumerDTO());
        }
        ConsumerDTO consumerDTO = new ConsumerDTO();
        BeanUtils.copyProperties(consumer, consumerDTO);
        consumerDTO.setTakeUpSpace(messageService.takeUpSpace(consumerDTO.getId()));
        consumerDTO.setPassword(null);
        if (consumerDTO.getAvatar() == null) {
            consumerDTO.setAvatar("");
        }
        WebsiteSettingDO websiteSettingDO = websiteSettingDAO.findOne();
        if (websiteSettingDO != null) {
            consumerDTO.setNetdiskName(websiteSettingDO.getNetdiskName());
            consumerDTO.setNetdiskLogo(websiteSettingDO.getNetdiskLogo());
            consumerDTO.setIframe(websiteSettingDO.getIframe());
            consumerDTO.setExactSearch(fileProperties.getExactSearch());
        }
        String newVersion = fileMonitor.hasNewVersion();
        if (!StrUtil.isBlank(newVersion)) {
            consumerDTO.setNewVersion(newVersion);
        }
        return ResultUtil.success(consumerDTO);
    }

    @Override
    public ResponseResult<ConsumerDTO> info() {
        if (StrUtil.isBlank(userLoginHolder.getUsername())) {
            return ResultUtil.success(new ConsumerDTO());
        }
        ConsumerDO consumerDO = getUserInfoByUsername(userLoginHolder.getUsername());
        return getConsumerDTOResponseResult(consumerDO);
    }

    @Override
    public ConsumerDO userInfoById(String userId) {
        return getUserInfoById(userId);
    }

    @Override
    public ResponseResult<List<ConsumerDTO>> userList(QueryUserDTO queryDTO) {
        Page<ConsumerDO> consumerDOPage = userDAO.findUserList(queryDTO);
        List<ConsumerDO> userList = consumerDOPage.getContent();
        List<ConsumerDTO> consumerDTOList = userList.parallelStream().map(consumerDO -> {
            ConsumerDTO consumerDTO = new ConsumerDTO();
            consumerDTO.setId(consumerDO.getId());
            consumerDTO.setUsername(consumerDO.getUsername());
            consumerDTO.setShowName(consumerDO.getShowName());
            consumerDTO.setGroups(consumerDO.getGroups());
            consumerDTO.setRoles(consumerDO.getRoles());
            return consumerDTO;
        }).toList();
        return ResultUtil.success(consumerDTOList).setCount(consumerDOPage.getTotalElements());
    }

    @Override
    public ResponseResult<Object> updatePass(String userId, String password, String oldPassword) {
        ConsumerDO actor = requireMutationActor();
        if (CharSequenceUtil.isBlank(userId)) {
            return ResultUtil.error(ExceptionType.MISSING_PARAMETERS);
        }
        if (!actor.getId().equals(userId)) {
            return changeAnotherPassword(actor, userId, password, "修改成功!");
        }
        ResponseResult<Object> invalid = validateNewPassword(password);
        if (invalid != null) {
            return invalid;
        }
        String currentHash = actor.getPassword();
        if (!oldPasswordAttemptLimiter.tryVerify(actor.getId(), () -> matchesPassword(oldPassword, currentHash))) {
            return ResultUtil.warning("旧密码验证失败");
        }
        if (password.equals(oldPassword)) {
            return ResultUtil.warning("新密码不能与旧密码相同!");
        }
        if (!writePassword(actor.getId(), currentHash, password)) {
            return ResultUtil.warning("密码已变更或用户不存在，请重试");
        }
        return ResultUtil.successMsg("修改成功!");
    }

    @Override
    public ResponseResult<Object> resetPass(String userId, String password) {
        ConsumerDO actor = requireMutationActor();
        if (CharSequenceUtil.isBlank(userId)) {
            return ResultUtil.error(ExceptionType.MISSING_PARAMETERS);
        }
        if (actor.getId().equals(userId)) {
            return ResultUtil.error(ExceptionType.PERMISSION_DENIED);
        }
        return changeAnotherPassword(actor, userId, password, "重置密码成功!");
    }

    private ResponseResult<Object> changeAnotherPassword(ConsumerDO actor, String userId, String password, String successMessage) {
        if (!roleService.isAdministrator(actor)) {
            return ResultUtil.error(ExceptionType.PERMISSION_DENIED);
        }
        ResponseResult<Object> invalid = validateNewPassword(password);
        if (invalid != null) {
            return invalid;
        }
        ConsumerDO target = userDAO.findById(userId);
        if (target == null) {
            return ResultUtil.error(ExceptionType.USER_NOT_FIND);
        }
        // Recheck the resolved ID: some databases match aliases (such as case variants) for the same account.
        // A delegated administrator must also never take over the creator's account.
        if (actor.getId().equals(target.getId()) || Boolean.TRUE.equals(target.getCreator())) {
            return ResultUtil.error(ExceptionType.PERMISSION_DENIED);
        }
        if (matchesPassword(password, target.getPassword())) {
            return ResultUtil.warning("新密码不能与旧密码相同!");
        }
        return writePassword(target.getId(), null, password)
                ? ResultUtil.successMsg(successMessage) : ResultUtil.error(ExceptionType.USER_NOT_FIND);
    }

    private static ResponseResult<Object> validateNewPassword(String password) {
        if (CharSequenceUtil.isBlank(password)) {
            return ResultUtil.error(ExceptionType.MISSING_PARAMETERS);
        }
        if (password.length() < 8) {
            return ResultUtil.warning("密码长度不能少于8位");
        }
        return null;
    }

    private static boolean matchesPassword(String password, String hash) {
        if (CharSequenceUtil.isBlank(password) || CharSequenceUtil.isBlank(hash)) {
            return false;
        }
        try {
            return PasswordHash.validatePassword(password, hash);
        } catch (IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // A missing/invalid stored credential cannot authenticate a self-service password change.
            return false;
        }
    }

    private ConsumerDO requireMutationActor() {
        String userId = userLoginHolder.getUserId();
        ConsumerDO actor = CharSequenceUtil.isBlank(userId) ? null : userDAO.findById(userId);
        if (actor == null) {
            throw new CommonException(ExceptionType.LOGIN_EXCEPTION);
        }
        return actor;
    }

    private boolean writePassword(String userId, String expectedHash, String newPassword) {
        return updateExistingConsumer(userId, expectedHash, new MyUpdate().set("password", PasswordHash.createHash(newPassword)));
    }

    private boolean updateExistingConsumer(String userId, String expectedHash, MyUpdate update) {
        update.set(UserField.UPDATED_TIME.getLogical(), Instant.now());
        if (!userDAO.updateExisting(userId, expectedHash, update)) {
            return false;
        }
        ConsumerDO updated = commonUserService.getUserInfoByIdNoCache(userId);
        if (updated != null) {
            CaffeineUtil.setConsumerByUsernameCache(updated.getUsername(), updated);
        }
        return true;
    }

    private void updateConsumer(String userId, MyQuery query, MyUpdate update) {
        userDAO.upsert(query, update);
        ConsumerDO consumerDO = commonUserService.getUserInfoByIdNoCache(userId);
        CaffeineUtil.setConsumerByUsernameCache(consumerDO.getUsername(), consumerDO);
    }

    @Override
    public String getUserIdByUserName(String username) {
        return commonUserService.getUserIdByUserName(username);
    }

    @Override
    public String getAvatarByUsername(String username) {
        return commonUserService.getAvatarByUsername(username);
    }

    public String getHashPasswordUserName(String username) {
        if (CharSequenceUtil.isBlank(username)) {
            return null;
        }
        ConsumerDO consumer = getUserInfoByUsername(username);
        if (consumer == null) {
            return null;
        }
        return consumer.getPassword();
    }

    @Override
    public ResponseResult<Boolean> hasUser() {
        long count = userDAO.count();
        if (count > 0) {
            count = 1;
        }
        return ResultUtil.success(true).setCount(count);
    }

    @Override
    public synchronized ResponseResult<Object> initialization(ConsumerDTO consumerDTO) {
        long count = userDAO.count();
        if (count < 1) {
            ConsumerDO user = new ConsumerDO();
            checkUsername(consumerDTO.getUsername());
            BeanUtils.copyProperties(consumerDTO, user);
            // 再初始化创建者
            String roleId = roleService.getRoleIdByCode(RoleService.ADMINISTRATORS);
            user.setRoles(Collections.singletonList(roleId));
            user.setCreator(true);
            user.setShowName(user.getUsername());
            user.setQuota((int) (SystemUtil.getFreeSpace() / 2));
            String originalPwd = user.getPassword();
            encryption(user, originalPwd);
            user.setCreatedTime(Instant.now());
            user.setId(null);
            // 新建用户目录
            createUserDir(user.getUsername());
            userDAO.save(user);
        }
        return ResultUtil.success();
    }

    /**
     * 加密
     *
     * @param user        ConsumerBase
     * @param originalPwd 原始密码
     */
    private static void encryption(ConsumerBase user, String originalPwd) {
        String password = PasswordHash.createHash(originalPwd);
        user.setPassword(password);
    }

    @Override
    public String getUserNameById(String userId) {
        return commonUserService.getUserNameById(userId);
    }

    @Override
    public ConsumerDO getUserInfoByUsername(String name) {
        return commonUserService.getUserInfoByUsername(name);
    }

    @Override
    public boolean isMfaEnabled(String username) {
        ConsumerDO consumerDO = getUserInfoByUsername(username);
        if (consumerDO == null) {
            return false;
        }
        return BooleanUtil.isTrue(consumerDO.getMfaEnabled());
    }

    @Override
    public void enableMfa(String userId, String rawSecret) {
        // 加密密钥
        String encryptedSecret = textEncryptor.encrypt(rawSecret);
        MyQuery query = new MyQuery();
        query.eq(CommonField.ID.getLogical(), userId);
        MyUpdate update = new MyUpdate();
        update.set(UserField.MFA_SECRET.getLogical(), encryptedSecret);
        update.set(UserField.MFA_ENABLED.getLogical(), true);
        updateConsumer(userId, query, update);
    }

    @Override
    public boolean enableMfaIfDisabled(String userId, String rawSecret) {
        if (CharSequenceUtil.hasBlank(userId, rawSecret)) {
            return false;
        }
        synchronized (mfaEnableLocks[Math.floorMod(userId.hashCode(), MFA_ENABLE_LOCK_COUNT)]) {
            ConsumerDO consumerDO = commonUserService.getUserInfoByIdNoCache(userId);
            if (consumerDO == null || BooleanUtil.isTrue(consumerDO.getMfaEnabled())) {
                return false;
            }
            enableMfa(userId, rawSecret);
            return true;
        }
    }

    @Override
    public void disableMfa(String userId) {
        MyQuery query = new MyQuery();
        query.eq(CommonField.ID.getLogical(), userId);
        MyUpdate update = new MyUpdate();
        update.unset(UserField.MFA_SECRET.getLogical());
        update.unset(UserField.MFA_ENABLED.getLogical());
        updateConsumer(userId, query, update);
    }

    @Override
    public String getUsername(String userId) {
        return userDAO.getUsernameById(userId);
    }

    public ConsumerDO getUserInfoById(String userId) {
        return commonUserService.getUserInfoById(userId);
    }

    @Override
    public String getUserIdByShowName(String showName) {
        ConsumerDO consumerDO = userDAO.findByShowName(showName);
        if (consumerDO != null) {
            return consumerDO.getId();
        }
        return "";
    }

    /**
     * 获取创建者的头像
     *
     * @return 头像文件Id
     */
    public String getCreatorAvatar() {
        ConsumerDO consumerDO = userDAO.findOneByCreatorTrue();
        if (consumerDO == null) {
            return null;
        }
        return consumerDO.getAvatar();
    }

    // 重置管理员密码
    public void resetAdminPassword() {
        if (BooleanUtil.isTrue(fileProperties.getResetAdminPassword())) {
            ConsumerDO consumer = userDAO.findOneByCreatorTrue();
            if (consumer == null) {
                return;
            }
            if (BooleanUtil.isTrue(consumer.getCreator())) {
                // 生成密码
                String randomPass = Base64.encodeUrlSafe(Convert.toStr(RandomUtil.randomInt(100000, 1000000)));
                String hash = PasswordHash.createHash(randomPass);
                if (userDAO.resetAdminPassword(hash)) {
                    log.warn("管理员: {}, 密码已重置为: {}，请务必将环境变量'RESET_ADMIN_PASSWORD'移除或设置为false！", consumer.getUsername(), randomPass);
                }
                // 禁用MFA
                disableMfa(consumer.getId());
            }
        }
    }

    public Personalization getPersonalization(String username) {
        return java.util.Optional.ofNullable(getUserInfoByUsername(username))
                .map(ConsumerDO::getPersonalization)
                .orElseGet(Personalization::new);
    }

    public void savePersonalization(String username, Personalization personalization) {
        ConsumerDO consumerDO = getUserInfoByUsername(username);
        if (consumerDO != null) {
            MyQuery query = new MyQuery();
            query.eq(CommonField.ID.getLogical(), consumerDO.getId());
            MyUpdate update = new MyUpdate();
            update.set("personalization", personalization);
            updateConsumer(consumerDO.getId(), query, update);
        }
    }

    public void resetMfaForAllUsers() {
        if (!commonUserService.getIsCreator(userLoginHolder.getUserId())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        userDAO.resetMfaForAllUsers();
        // 清除缓存
        CaffeineUtil.invalidateAllConsumerCache();
    }
}
