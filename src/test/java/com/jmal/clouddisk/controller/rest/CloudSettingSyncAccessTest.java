package com.jmal.clouddisk.controller.rest;

import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.lucene.RebuildIndexTaskService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.ResultUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class CloudSettingSyncAccessTest {
    private final UserLoginHolder login = mock(UserLoginHolder.class);
    private final RebuildIndexTaskService rebuild = mock(RebuildIndexTaskService.class);
    private final CloudSettingController controller = new CloudSettingController(
            null, null, null, null, rebuild, null, null, login);

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "alice")
    void alwaysUsesTheLoggedInUsername(String username) {
        when(login.getUsername()).thenReturn("alice");
        when(rebuild.sync("alice", "/notes/", false)).thenReturn(ResultUtil.success());

        assertEquals(0, controller.userSync(username, "/notes/").getCode());
        verify(rebuild).sync("alice", "/notes/", false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bob", "../outside", " "})
    void rejectsOtherUsernamesBeforeSyncing(String username) {
        when(login.getUsername()).thenReturn("alice");

        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(),
                assertThrows(CommonException.class, () -> controller.userSync(username, "/")).getCode());
        verifyNoInteractions(rebuild);
    }

    @Test
    void requiresALoginForUserSync() {
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(),
                assertThrows(CommonException.class, () -> controller.userSync(null, "/")).getCode());
        verifyNoInteractions(rebuild);
    }

    @Test
    void administratorStillRequestsAFullRebuild() throws NoSuchMethodException {
        when(rebuild.sync("bob", null, true)).thenReturn(ResultUtil.success());

        assertEquals(0, controller.sync("bob").getCode());
        verify(rebuild).sync("bob", null, true);
        assertEquals("cloud:set:sync", CloudSettingController.class.getMethod("sync", String.class)
                .getAnnotation(Permission.class).value());
    }
}
