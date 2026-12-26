package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.dao.IGroupDAO;
import com.jmal.clouddisk.dao.IRoleDAO;
import com.jmal.clouddisk.dao.IUserDAO;
import com.jmal.clouddisk.dao.util.MyUpdate;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.model.rbac.ConsumerDTO;
import com.jmal.clouddisk.model.rbac.GroupDO;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.PasswordHash;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserMutationAuthorizationTest {
    private static final String ACTOR = "mutation-actor";
    private static final String TARGET = "mutation-target";
    private static final String OLD = "original-password";
    private static final String NEW = "replacement-password";
    private static final String OLD_HASH = PasswordHash.createHash(OLD);

    @Mock IUserDAO users;
    @Mock IRoleDAO roles;
    @Mock IGroupDAO groups;
    @Mock CommonUserService commonUsers;
    @Mock UserFileService files;
    @Mock UserLoginHolder login;

    private UserServiceImpl service() {
        RoleService rbac = new RoleService(roles, users, groups, commonUsers, null, null);
        return new UserServiceImpl(users, roles, groups, null, commonUsers, files, null, null,
                rbac, null, null, login, null, null, new OldPasswordAttemptLimiter());
    }

    @AfterEach
    void clearCaches() {
        CaffeineUtil.removeConsumerByUsernameCache(ACTOR);
        CaffeineUtil.removeConsumerByUsernameCache(TARGET);
        CaffeineUtil.removeAuthoritiesCache(TARGET);
    }

    @Test
    void allThreeMutationsRequireAnAuthenticatedUser() {
        UserServiceImpl service = service();
        ConsumerDTO profile = profile(TARGET);
        assertEquals(ExceptionType.LOGIN_EXCEPTION.getCode(), assertThrows(CommonException.class,
                () -> service.update(profile, null)).getCode());
        assertEquals(ExceptionType.LOGIN_EXCEPTION.getCode(), assertThrows(CommonException.class,
                () -> service.updatePass(TARGET, NEW, OLD)).getCode());
        assertEquals(ExceptionType.LOGIN_EXCEPTION.getCode(), assertThrows(CommonException.class,
                () -> service.resetPass(TARGET, NEW)).getCode());
        verifyNoInteractions(users, files);
    }

    @Test
    void oldPasswordMustBeVerifiedInTheWriteRequestEvenForTheCreator() {
        ConsumerDO actor = authenticate();
        actor.setCreator(true);
        UserServiceImpl service = service();
        assertEquals(ExceptionType.WARNING.getCode(), service.updatePass(ACTOR, NEW, null).getCode());
        assertEquals(ExceptionType.WARNING.getCode(), service.updatePass(ACTOR, NEW, "wrong-password").getCode());
        assertEquals(ExceptionType.WARNING.getCode(), service.updatePass(ACTOR, OLD, OLD).getCode());
        verify(users, never()).updateExisting(any(), any(), any());
        verify(users, never()).upsert(any(), any());

        when(users.updateExisting(eq(ACTOR), eq(OLD_HASH), any())).thenReturn(true);
        when(commonUsers.getUserInfoByIdNoCache(ACTOR)).thenReturn(actor);
        assertEquals(0, service.updatePass(ACTOR, NEW, OLD).getCode());
        assertSanitizedPasswordWrite(ACTOR, OLD_HASH);
        assertSame(actor, CaffeineUtil.getConsumerByUsernameCache(ACTOR));
    }

    @Test
    void failedVerificationIsLimitedAndALostPasswordRaceIsNotReportedAsSuccess() {
        authenticate();
        UserServiceImpl service = service();
        // Matching old password, but the stored hash has changed by the time the write executes.
        assertEquals(ExceptionType.WARNING.getCode(), service.updatePass(ACTOR, NEW, OLD).getCode());
        verify(users).updateExisting(eq(ACTOR), eq(OLD_HASH), any());
        verifyNoInteractions(commonUsers);

        for (int attempt = 0; attempt < 5; attempt++) {
            assertEquals(ExceptionType.WARNING.getCode(), service.updatePass(ACTOR, NEW, "wrong-password").getCode());
        }
        assertEquals(ExceptionType.WARNING.getCode(), service.updatePass(ACTOR, NEW, OLD).getCode());
        verify(users, times(1)).updateExisting(any(), any(), any());
    }

    @Test
    void regularUserCannotMutateOtherAccountsEvenWithSysUserUpdate() {
        authenticate();
        // The cached copy must not grant authority to a demoted account.
        ConsumerDO stale = user(ACTOR);
        stale.setCreator(true);
        CaffeineUtil.setConsumerByUsernameCache(ACTOR, stale);
        UserServiceImpl service = service();
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.updatePass(TARGET, NEW, OLD).getCode());
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.resetPass(TARGET, NEW).getCode());
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.update(profile(TARGET), null).getCode());
        ConsumerDTO byName = profile(null);
        byName.setUsername(TARGET);
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.update(byName, null).getCode());
        verify(users, never()).findById(TARGET);
        verify(users, never()).findByUsername(any());
        verify(users, never()).updateExisting(any(), any(), any());
        verifyNoInteractions(files);
    }

    @Test
    void selfProfileIncludesOnlySafeFieldsEvenWhenTheWholeUserViewIsSubmitted() {
        authenticate();
        when(users.updateExisting(eq(ACTOR), isNull(), any())).thenReturn(true);
        ConsumerDTO profile = profile(ACTOR);
        profile.setUsername(TARGET); // ID takes precedence; username is not changed.
        profile.setShowName("New display name");
        profile.setSlogan("Slogan");
        profile.setIntroduction("");
        profile.setWebpDisabled(true);
        profile.setAvatar("own-file");
        profile.setRoles(List.of("admin-role"));
        profile.setGroups(List.of("admin-group"));
        profile.setQuota(5000);
        profile.setPassword(NEW);
        profile.setMfaSecret("not-a-profile-field");
        profile.setTakeUpSpace(0L);

        assertEquals(0, service().update(profile, null).getCode());
        verify(files).setPublic("own-file");
        var update = ArgumentCaptor.forClass(MyUpdate.class);
        verify(users).updateExisting(eq(ACTOR), isNull(), update.capture());
        assertEquals(Set.of("showName", "slogan", "introduction", "webpDisabled", "avatar", "updatedTime"),
                update.getValue().getOperations().keySet());
        assertEquals("", update.getValue().getOperations().get("introduction"));
    }

    @Test
    void uploadUsesResolvedAccountAndDoesNotPublishSubmittedAvatarId() {
        authenticate();
        when(users.updateExisting(eq(ACTOR), isNull(), any())).thenReturn(true);
        when(files.uploadConsumerImage(any())).thenReturn("uploaded-file");
        ConsumerDTO profile = profile(null);
        profile.setUsername(ACTOR);
        profile.setAvatar("ignore-this-file-id");
        var blob = new MockMultipartFile("blobAvatar", "sample.png", "image/png", new byte[]{1});
        assertEquals("uploaded-file", service().update(profile, blob).getData());
        var upload = ArgumentCaptor.forClass(UploadApiParamDTO.class);
        verify(files).uploadConsumerImage(upload.capture());
        assertEquals(ACTOR, upload.getValue().getUserId());
        assertEquals(ACTOR, upload.getValue().getUsername());
        assertSame(blob, upload.getValue().getFile());
        verify(files, never()).setPublic(any());
    }

    @Test
    void creatorCanManageMembershipAndResetAnotherUsersPasswordWithoutTheirOldPassword() {
        authenticate().setCreator(true);
        when(users.findById(TARGET)).thenReturn(user(TARGET));
        when(users.updateExisting(eq(TARGET), isNull(), any())).thenReturn(true);
        ConsumerDTO profile = profile(TARGET);
        profile.setRoles(List.of("role-id"));
        profile.setGroups(List.of("group-id"));
        profile.setQuota(50);
        UserServiceImpl service = service();
        assertEquals(0, service.update(profile, null).getCode());
        var payload = ArgumentCaptor.forClass(MyUpdate.class);
        verify(users).updateExisting(eq(TARGET), isNull(), payload.capture());
        assertEquals(Set.of("roles", "groups", "quota", "updatedTime"), payload.getValue().getOperations().keySet());

        clearInvocations(users);
        assertEquals(0, service.resetPass(TARGET, NEW).getCode());
        assertSanitizedPasswordWrite(TARGET, null);
    }

    @Test
    void administratorProfileEditsDoNotBypassTheAvatarPublicationCheck() {
        authenticate().setCreator(true);
        when(users.findById(TARGET)).thenReturn(user(TARGET));
        String avatar = "target-owned-private-file";
        doThrow(new CommonException(ExceptionType.PERMISSION_DENIED)).when(files).setPublic(avatar);
        ConsumerDTO profile = profile(TARGET);
        profile.setAvatar(avatar);
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), assertThrows(CommonException.class,
                () -> service().update(profile, null)).getCode());
        verify(files).setPublic(avatar);
        verify(users, never()).updateExisting(any(), any(), any());
    }

    @Test
    void groupAdministratorCanChangeAnotherUsersPasswordButCannotBypassSelfCheckViaAlias() {
        ConsumerDO actor = authenticate();
        actor.setGroups(List.of("admin-group"));
        GroupDO group = new GroupDO();
        group.setRoles(List.of("administrator-role"));
        when(groups.findAllByIdIn(actor.getGroups())).thenReturn(List.of(group));
        when(roles.findAllCodeByIdIn(Set.of("administrator-role"))).thenReturn(List.of(RoleService.ADMINISTRATORS));
        UserServiceImpl service = service();
        String alias = ACTOR.toUpperCase(Locale.ROOT);
        when(users.findById(alias)).thenReturn(actor);
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.resetPass(ACTOR, NEW).getCode());
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.resetPass(alias, NEW).getCode());
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.updatePass(alias, NEW, null).getCode());
        verify(users, never()).updateExisting(any(), any(), any());

        when(users.findById(TARGET)).thenReturn(user(TARGET));
        when(users.updateExisting(eq(TARGET), isNull(), any())).thenReturn(true);
        assertEquals(0, service.updatePass(TARGET, NEW, null).getCode());
        assertSanitizedPasswordWrite(TARGET, null);
    }

    @Test
    void resetRequiresAnExplicitValidPasswordAndAnExistingNonCreatorTarget() {
        ConsumerDO actor = authenticate();
        actor.setRoles(List.of("admin-role"));
        when(roles.findAllCodeByIdIn(Set.of("admin-role"))).thenReturn(List.of(RoleService.ADMINISTRATORS));
        UserServiceImpl service = service();
        assertEquals(ExceptionType.MISSING_PARAMETERS.getCode(), service.resetPass(TARGET, null).getCode());
        assertEquals(ExceptionType.WARNING.getCode(), service.resetPass(TARGET, "short").getCode());
        assertEquals(ExceptionType.USER_NOT_FIND.getCode(), service.resetPass(TARGET, NEW).getCode());
        ConsumerDO creator = user(TARGET);
        creator.setCreator(true);
        when(users.findById(TARGET)).thenReturn(creator);
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.resetPass(TARGET, NEW).getCode());
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), service.updatePass(TARGET, NEW, null).getCode());
        verify(users, never()).updateExisting(any(), any(), any());
        verify(users, never()).upsert(any(), any());
    }

    private void assertSanitizedPasswordWrite(String userId, String expectedHash) {
        var payload = ArgumentCaptor.forClass(MyUpdate.class);
        verify(users).updateExisting(eq(userId), eq(expectedHash), payload.capture());
        var fields = payload.getValue().getOperations();
        assertEquals(Set.of("password", "updatedTime"), fields.keySet());
        String newHash = (String) fields.get("password");
        assertNotEquals(NEW, newHash);
        assertTrue(PasswordHash.validatePassword(NEW, newHash));
        assertFalse(PasswordHash.validatePassword(OLD, newHash));
    }

    private ConsumerDO authenticate() {
        ConsumerDO actor = user(ACTOR);
        when(login.getUserId()).thenReturn(ACTOR);
        when(users.findById(ACTOR)).thenReturn(actor);
        return actor;
    }

    private static ConsumerDO user(String id) {
        ConsumerDO user = new ConsumerDO();
        user.setId(id);
        user.setUsername(id);
        user.setPassword(OLD_HASH);
        return user;
    }

    private static ConsumerDTO profile(String id) {
        ConsumerDTO profile = new ConsumerDTO();
        profile.setId(id);
        return profile;
    }
}
