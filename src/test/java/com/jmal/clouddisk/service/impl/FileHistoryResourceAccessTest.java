package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.controller.rest.FileVersionController;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IFileHistoryDAO;
import com.jmal.clouddisk.dao.IFileQueryDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.lucene.LuceneIndexQueueEvent;
import com.jmal.clouddisk.model.GridFSBO;
import com.jmal.clouddisk.model.Metadata;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.FileHistoryDTO;
import com.jmal.clouddisk.model.rbac.UserLoginContext;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.util.CaffeineUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FileHistoryResourceAccessTest {

    private static final String ALICE_ID = "alice-id";
    private static final String BOB_ID = "bob-id";
    private static final String ALICE_FILE = "alice-file";
    private static final String BOB_FILE = "bob-file";
    private static final String SECOND_ALICE_FILE = "alice-other-file";
    private static final String ALICE_VERSION = "alice-version";
    private static final String BOB_VERSION = "bob-version";
    private static final String NAME = "notes.txt";
    private static final String ARCHIVED_TEXT = "archived notes";

    @Mock private IFileHistoryDAO history;
    @Mock private IFileDAO files;
    @Mock private IFileQueryDAO fileQuery;
    @Mock private ApplicationEventPublisher events;
    @Spy private FileProperties properties = new FileProperties();
    @Spy private UserLoginHolder login = new UserLoginHolder();
    @InjectMocks private FileService fileLookup;
    @InjectMocks private CommonUserFileService pathLookup;

    @TempDir Path root;
    private FileVersionController controller;

    @BeforeEach
    void setUp() throws IOException {
        properties.setRootDir(root.toRealPath().toString());
        var actor = new UserLoginContext();
        actor.setUserId(ALICE_ID);
        actor.setUsername("alice");
        lenient().doReturn(actor).when(login).getCurrentUser();
        var service = new FileVersionServiceImpl(pathLookup, fileLookup, history, files, properties, login, events);
        controller = new FileVersionController(service);
    }

    @Test
    void ownerCanListHistoryByIdForOfficeAndByPath() {
        FileDocument owned = file(ALICE_FILE, ALICE_ID);
        when(files.findByUserIdAndPathAndName(ALICE_ID, File.separator, NAME)).thenReturn(owned);
        GridFSBO version = listingEntry(ALICE_VERSION, ALICE_FILE, "bob");
        when(history.findPageByFileId(eq(ALICE_FILE), any())).thenReturn(new PageImpl<>(List.of(version)));

        var byId = controller.list(ALICE_FILE, 10, 1);
        var forOffice = controller.officeList(ALICE_FILE, 10, 1);
        var byPath = controller.listByPath(NAME, 10, 1);

        assertAll(
                () -> assertEquals(List.of(version), byId.getData()),
                () -> assertEquals(ALICE_VERSION, forOffice.getData().getFirst().getKey()),
                () -> assertEquals(List.of(version), byPath.getData()));
    }

    @Test
    void listingsCheckTheCurrentOwnerEvenWhenThePathResolverReturnsAForeignFile() {
        FileDocument foreign = file(BOB_FILE, BOB_ID);
        when(files.findByUserIdAndPathAndName(ALICE_ID, File.separator, NAME)).thenReturn(foreign);
        lenient().when(history.findPageByFileId(eq(BOB_FILE), any()))
                .thenReturn(new PageImpl<>(List.of(listingEntry(BOB_VERSION, BOB_FILE, "alice"))));

        assertAll(
                () -> assertDenied(() -> controller.list(BOB_FILE, 10, 1)),
                () -> assertDenied(() -> controller.officeList(BOB_FILE, 10, 1)),
                () -> assertDenied(() -> controller.listByPath(NAME, 10, 1)),
                () -> verify(history, never()).findPageByFileId(anyString(), any()));
    }

    @Test
    void foreignOssHistoryIsRejectedBeforeTheStorageAdapterIsUsed() {
        String bucketPath = "/bob/history-access-fixture";
        String fileId = bucketPath.substring(1) + "/" + NAME;
        CaffeineUtil.setOssDiameterPrefixCache(bucketPath, new BucketInfo());
        try (var config = mockStatic(OssConfigService.class)) {
            assertAll(
                    () -> assertDenied(() -> controller.list(fileId, 10, 1)),
                    () -> assertDenied(() -> controller.officeList(fileId, 10, 1)),
                    () -> assertDenied(() -> controller.previewText(BOB_VERSION, fileId)),
                    () -> assertDenied(() -> controller.readHistoryFile(BOB_VERSION, fileId)),
                    () -> assertDenied(() -> controller.delete(BOB_VERSION, fileId)),
                    () -> assertDenied(() -> controller.recovery(BOB_VERSION, fileId)),
                    config::verifyNoInteractions);
        } finally {
            CaffeineUtil.removeOssDiameterPrefixCache(bucketPath);
        }
    }

    @Test
    void ownerCanPreviewTextDownloadAndStreamTheVersion() throws IOException {
        file(ALICE_FILE, ALICE_ID);
        version(ALICE_VERSION, ALICE_FILE);
        when(history.getInputStream(ALICE_FILE, ALICE_VERSION)).thenAnswer(ignored -> archivedContent());

        var preview = assertInstanceOf(FileDocument.class, controller.previewText(ALICE_VERSION, ALICE_FILE).getData());
        assertEquals(ARCHIVED_TEXT, preview.getContentText());
        var download = controller.readHistoryFile(ALICE_VERSION, ALICE_FILE);
        assertTrue(download.getStatusCode().is2xxSuccessful());
        assertNotNull(download.getBody());
        try (InputStream input = download.getBody().getInputStream()) {
            assertEquals(ARCHIVED_TEXT, new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        var stream = controller.previewTextStream(ALICE_VERSION);
        assertTrue(stream.getStatusCode().is2xxSuccessful());
        assertNotNull(stream.getBody());
        var output = new ByteArrayOutputStream();
        stream.getBody().writeTo(output);
        assertEquals(ARCHIVED_TEXT, output.toString(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @CsvSource({
            BOB_VERSION + ", " + BOB_FILE,
            BOB_VERSION + ", " + ALICE_FILE,
            ALICE_VERSION + ", " + BOB_FILE,
            ALICE_VERSION + ", " + SECOND_ALICE_FILE
    })
    void previewAndMutationsRequireTheVersionsActualFileAndOwner(String versionId, String suppliedFileId)
            throws IOException {
        file(ALICE_FILE, ALICE_ID);
        file(BOB_FILE, BOB_ID);
        file(SECOND_ALICE_FILE, ALICE_ID);
        version(ALICE_VERSION, ALICE_FILE);
        version(BOB_VERSION, BOB_FILE);
        Path aliceFile = currentFile("alice", "alice current");
        Path bobFile = currentFile("bob", "bob current");

        assertAll(
                () -> assertDenied(() -> controller.previewText(versionId, suppliedFileId)),
                () -> assertDenied(() -> controller.readHistoryFile(versionId, suppliedFileId)),
                () -> assertDenied(() -> controller.delete(versionId, suppliedFileId)),
                () -> assertDenied(() -> controller.recovery(versionId, suppliedFileId)),
                () -> verify(history, never()).getInputStream(anyString(), anyString()),
                () -> verify(history, never()).deleteByIdIn(anyList()),
                () -> verify(files, never()).setUpdateDateById(anyString(), any()),
                () -> verifyNoInteractions(events),
                () -> assertEquals("alice current", Files.readString(aliceFile)),
                () -> assertEquals("bob current", Files.readString(bobFile)));
    }

    @Test
    void streamWithOnlyAVersionIdRejectsTheForeignFileBeforeReturningABody() throws IOException {
        file(BOB_FILE, BOB_ID);
        version(BOB_VERSION, BOB_FILE);

        assertDenied(() -> controller.previewTextStream(BOB_VERSION));

        verify(history, never()).getInputStream(anyString(), anyString());
    }

    @Test
    void streamWithOnlyAVersionIdRejectsVersionsWithoutACurrentFile() throws IOException {
        version(ALICE_VERSION, ALICE_FILE);

        assertDenied(() -> controller.previewTextStream(ALICE_VERSION));

        verify(history, never()).getInputStream(anyString(), anyString());
    }

    @Test
    void ownerCanRecoverToTheCurrentFilenameAndDeleteAMatchingVersion() throws IOException {
        file(ALICE_FILE, ALICE_ID);
        version(ALICE_VERSION, ALICE_FILE).setFilename("previous-notes.txt");
        Path target = currentFile("alice", "alice current");
        when(history.getInputStream(ALICE_FILE, ALICE_VERSION)).thenAnswer(ignored -> archivedContent());

        var restored = controller.recovery(ALICE_VERSION, ALICE_FILE);

        assertEquals(0, restored.getCode());
        assertNotNull(restored.getData());
        assertEquals(ARCHIVED_TEXT, Files.readString(target));
        verify(files).setUpdateDateById(eq(ALICE_FILE), any());
        verify(events).publishEvent(any(LuceneIndexQueueEvent.class));

        assertEquals(0, controller.delete(ALICE_VERSION, ALICE_FILE).getCode());
        verify(history).deleteByIdIn(List.of(ALICE_VERSION));
    }

    private FileDocument file(String fileId, String ownerId) {
        var file = new FileDocument();
        file.setId(fileId);
        file.setUserId(ownerId);
        file.setPath(File.separator);
        file.setName(NAME);
        file.setIsFolder(false);
        lenient().when(fileQuery.findBaseFileDocumentById(eq(fileId), anyBoolean())).thenReturn(file);
        return file;
    }

    private FileHistoryDTO version(String versionId, String fileId) {
        var version = new FileHistoryDTO(versionId, fileId, NAME, null, StandardCharsets.UTF_8.name(),
                (long) ARCHIVED_TEXT.getBytes(StandardCharsets.UTF_8).length);
        lenient().when(history.getFileHistoryDTO(versionId)).thenReturn(version);
        return version;
    }

    private Path currentFile(String username, String content) throws IOException {
        return Files.writeString(Files.createDirectory(root.resolve(username)).resolve(NAME), content);
    }

    private static GridFSBO listingEntry(String versionId, String fileId, String operator) {
        var metadata = new Metadata();
        metadata.setOperator(operator);
        metadata.setTime("2026-01-01 12:00:00");
        var entry = new GridFSBO();
        entry.setId(versionId);
        entry.setFilename(fileId);
        entry.setMetadata(metadata);
        return entry;
    }

    private static InputStream archivedContent() {
        return new ByteArrayInputStream(ARCHIVED_TEXT.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertDenied(Executable operation) {
        int code = assertThrows(CommonException.class, operation).getCode();
        assertTrue(code == ExceptionType.PERMISSION_DENIED.getCode() || code == ExceptionType.FILE_NOT_FIND.getCode(),
                () -> "Unexpected denial code: " + code);
    }
}
