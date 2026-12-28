package com.jmal.clouddisk.lucene;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.ocr.OcrConfig;
import com.jmal.clouddisk.ocr.OcrService;
import com.jmal.clouddisk.service.impl.CommonUserFileService;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.MessageService;
import com.jmal.clouddisk.service.impl.PathService;
import io.reactivex.rxjava3.plugins.RxJavaPlugins;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Timer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class RebuildIndexSyncPathTest {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings = {"../bob", "/../bob", "//bob", "notes/../../bob", "notes\\outside"})
    void rejectsPathsOutsideTheUserDirectory(String path) throws Exception {
        Files.createDirectory(root.resolve("alice"));
        Files.createDirectory(root.resolve("bob"));
        RebuildIndexTaskService service = spy(service(mock(IFileDAO.class), mock(CommonUserFileService.class)));

        try {
            assertEquals(ExceptionType.PARAMETERS_VALUE.getCode(),
                    assertThrows(CommonException.class, () -> service.sync("alice", path, false)).getCode());
            verify(service, never()).doSync(any(), any(), anyBoolean(), anyBoolean());
        } finally {
            service.destroy();
        }
    }

    @Test
    void acceptsExistingSubdirectoryAndFileButRejectsLinks() throws Exception {
        Path notes = Files.createDirectories(root.resolve("alice/notes"));
        Path note = Files.writeString(notes.resolve("example.md"), "note");
        Path bob = Files.createDirectory(root.resolve("bob"));
        Path other = Files.writeString(bob.resolve("other.md"), "private");
        Files.createSymbolicLink(notes.resolve("folder-link"), bob);
        Files.createSymbolicLink(notes.resolve("file-link"), other);
        RebuildIndexTaskService service = service(mock(IFileDAO.class), mock(CommonUserFileService.class));

        try {
            assertEquals(note, service.resolveUserSyncPath("alice", "/notes/example.md"));
            assertEquals(notes, service.resolveUserSyncPath("alice", "notes/"));
            assertThrows(CommonException.class, () -> service.sync("alice", "/notes/folder-link/", false));
            assertThrows(CommonException.class, () -> service.sync("alice", "/notes/folder-link/other.md", false));
            assertThrows(CommonException.class, () -> service.sync("alice", "/notes/file-link", false));
        } finally {
            service.destroy();
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "/")
    void userRootSyncMarksOnlyThatUserAndSkipsLinksDuringTheScan(String path) throws Exception {
        Path notes = Files.createDirectories(root.resolve("alice/notes"));
        Path note = Files.writeString(notes.resolve("example.md"), "note");
        Path bob = Files.createDirectory(root.resolve("bob"));
        Path other = Files.writeString(bob.resolve("other.md"), "private");
        Files.createSymbolicLink(notes.resolve("folder-link"), bob);
        Files.createSymbolicLink(notes.resolve("file-link"), other);
        IFileDAO files = mock(IFileDAO.class);
        CommonUserFileService userFiles = mock(CommonUserFileService.class);
        RebuildIndexTaskService service = service(files, userFiles);
        withSynchronousSync(service, () -> {
            assertEquals(0, service.sync("alice", path, false).getCode());

            verify(files).setDelTag("alice-id", "/");
            verify(files, times(1)).setDelTag(any(), any());
            verify(userFiles).createFile("alice", notes.toFile(), null, null);
            verify(userFiles).createFile("alice", note.toFile(), null, null);
            verifyNoMoreInteractions(userFiles);
        });
    }

    @Test
    void administratorSyncScansAllUsersWithoutResolvingAUserPath() throws Exception {
        Path alice = Files.createDirectories(root.resolve("alice/notes"));
        Path bob = Files.createDirectories(root.resolve("bob/notes"));
        Path ownFile = Files.writeString(alice.resolve("example.md"), "note");
        Path otherFile = Files.writeString(bob.resolve("other.md"), "private");
        IFileDAO files = mock(IFileDAO.class);
        CommonUserFileService userFiles = mock(CommonUserFileService.class);
        RebuildIndexTaskService service = spy(service(files, userFiles));

        withSynchronousSync(service, () -> {
            assertEquals(0, service.sync("admin", null, true).getCode());
            verify(service).doSync("admin", null, true, false);
            verify(service, never()).resolveUserSyncPath(any(), any());
            verify(files).setDelTag(null, null);
            verify(userFiles).createFile("alice", ownFile.toFile(), null, null);
            verify(userFiles).createFile("bob", otherFile.toFile(), null, null);
        });
    }

    @Test
    void scopedDeleteMarksDoNotUseDirectorySymlinks() throws Exception {
        Path alice = Files.createDirectory(root.resolve("alice"));
        Path bob = Files.createDirectory(root.resolve("bob"));
        Path linkedDir = Files.createSymbolicLink(alice.resolve("linked"), bob);
        IFileDAO files = mock(IFileDAO.class);
        RebuildIndexTaskService service = service(files, mock(CommonUserFileService.class));

        try {
            ReflectionTestUtils.invokeMethod(service, "addDeleteFlagOfDoc", linkedDir, false, "alice");
            verifyNoInteractions(files);
        } finally {
            service.destroy();
        }
    }

    private static void withSynchronousSync(RebuildIndexTaskService service, Runnable test) {
        var ioScheduler = RxJavaPlugins.getIoSchedulerHandler();
        RxJavaPlugins.setIoSchedulerHandler(ignored -> Schedulers.trampoline());
        try {
            test.run();
        } finally {
            RxJavaPlugins.setIoSchedulerHandler(ioScheduler);
            if (ReflectionTestUtils.getField(service, "DELAY_DELETE_TAG_TIMER") instanceof Timer timer) {
                timer.cancel();
            }
            service.destroy();
        }
    }

    private RebuildIndexTaskService service(IFileDAO files, CommonUserFileService userFiles) {
        FileProperties properties = new FileProperties();
        properties.setRootDir(root.toString());
        properties.setMonitorIgnoreFilePrefix("");
        CommonUserService users = mock(CommonUserService.class);
        when(users.getUserIdByUserName("alice")).thenReturn("alice-id");
        OcrService ocr = mock(OcrService.class);
        when(ocr.getOcrConfig()).thenReturn(new OcrConfig());
        return new RebuildIndexTaskService(new PathService(properties), null, null, null, users,
                properties, null, userFiles, mock(MessageService.class), files, ocr, mock(LuceneReconciliationService.class));
    }
}
