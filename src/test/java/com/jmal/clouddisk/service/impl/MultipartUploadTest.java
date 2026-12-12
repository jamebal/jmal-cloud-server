package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadResponse;
import com.jmal.clouddisk.oss.web.WebOssService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MultipartUploadTest {

    @TempDir Path root;
    private FileProperties properties;
    private MultipartUpload service;
    private CommonFileService common;
    private CommonUserFileService userFiles;
    private WebOssService oss;
    private LogService logs;
    private IFileDAO files;

    @BeforeEach
    void init() throws IOException {
        properties = new FileProperties();
        properties.setRootDir(root.toString());
        common = mock(CommonFileService.class);
        userFiles = mock(CommonUserFileService.class);
        oss = mock(WebOssService.class);
        logs = mock(LogService.class);
        files = mock(IFileDAO.class);
        service = new MultipartUpload(properties, common, userFiles, oss, logs, files);
        Files.createDirectories(root.resolve("alice/dest"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", ".", "..", "../other", "nested/identifier", "nested\\identifier", "/absolute",
            "D:drive", "%2e%2e", "x\0y"})
    void invalidIdentifiersHaveNoSideEffects(String identifier) throws IOException {
        UploadApiParamDTO upload = upload(identifier);
        Path existing = Files.writeString(root.resolve("alice/dest/example.txt"), "original");
        List<Path> original = tree();
        assertThrows(CommonException.class, () -> save(upload, 1, "abc"));
        assertThrows(CommonException.class, () -> service.checkChunk(upload));
        assertThrows(CommonException.class, () -> service.mergeFile(upload));
        assertEquals("original", Files.readString(existing));
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, files, oss, logs);
    }

    @Test
    void validOutOfOrderUploadResumesAndMergesWithoutClientTotalChunks() throws IOException {
        UploadApiParamDTO upload = upload("6-dir_file-1txt");
        assertFalse(save(upload, 2, "def").isMerge());
        // Recreate the service to ensure resume and expected count are recovered from disk, not caches.
        service = new MultipartUpload(properties, common, userFiles, oss, logs, files);
        assertEquals(List.of(2), service.checkChunk(upload).getResume());
        assertFalse(save(upload, 2, "def").isMerge());
        assertTrue(save(upload, 1, "abc").isMerge());
        upload.setTotalChunks(null); // Official CLI merge omits totalChunks.
        assertTrue(service.mergeFile(upload).isUpload());
        assertEquals("abcdef", Files.readString(root.resolve("alice/dest/example.txt")));
        assertFalse(Files.exists(root.resolve("alice/dest/6-dir_file-1txt")));
        try (var sessions = Files.list(chunkRoot("alice"))) {
            assertEquals(0, sessions.count());
        }
    }

    @Test
    void failureKeepsPartsAndAnExistingDestination() throws IOException {
        UploadApiParamDTO upload = upload("6-example");
        Path output = Files.writeString(root.resolve("alice/dest/example.txt"), "old");
        save(upload, 1, "abc");
        upload.setTotalChunks(null);
        upload.setTotalSize(null);
        assertThrows(CommonException.class, () -> service.mergeFile(upload));
        assertEquals("old", Files.readString(output));
        assertEquals("abc", Files.readString(session().resolve("1")));

        upload.setTotalChunks(2);
        save(upload, 2, "def");
        upload.setTotalSize(7L);
        List<Path> original = tree();
        assertThrows(CommonException.class, () -> service.mergeFile(upload));
        assertEquals("old", Files.readString(output));
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, logs);

        upload.setTotalSize(6L);
        assertEquals(List.of(1, 2), service.checkChunk(upload).getResume());
        assertEquals("abcdef", Files.readString(output));
    }

    @Test
    void rejectedPublishDoesNotDeletePartsOrTouchLinkedDestination() throws IOException {
        UploadApiParamDTO upload = upload("6-example");
        save(upload, 1, "abc");
        save(upload, 2, "def");
        Path outside = Files.writeString(root.resolve("outside.txt"), "outside");
        Path destination = root.resolve("alice/dest/example.txt");
        Files.createSymbolicLink(destination, outside);
        List<Path> original = tree();
        assertThrows(CommonException.class, () -> service.mergeFile(upload));
        assertThrows(CommonException.class, () -> service.checkChunk(upload));
        assertEquals("outside", Files.readString(outside));
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, logs);
    }

    @Test
    void rejectsLinksAtChunkRootSessionAndPart() throws IOException {
        UploadApiParamDTO upload = upload("6-example");
        Path outside = Files.createDirectory(root.resolve("outside"));
        Path chunkRoot = chunkRoot("alice");
        Files.createDirectories(chunkRoot.getParent());
        Files.createSymbolicLink(chunkRoot, outside);
        assertThrows(CommonException.class, () -> save(upload, 1, "abc"));
        assertThrows(CommonException.class, () -> service.checkChunk(upload));
        assertThrows(CommonException.class, () -> service.mergeFile(upload));
        Files.delete(chunkRoot);
        save(upload, 1, "abc");
        Path session = session();
        Path parked = Files.move(session, root.resolve("outside/session"));
        Files.createSymbolicLink(session, parked);
        assertThrows(CommonException.class, () -> save(upload, 2, "def"));
        assertThrows(CommonException.class, () -> service.checkChunk(upload));
        assertThrows(CommonException.class, () -> service.mergeFile(upload));
        assertFalse(Files.exists(parked.resolve("2")));
        Files.delete(session);
        Files.move(parked, session);

        Path sentinel = Files.writeString(outside.resolve("sentinel"), "unchanged");
        Files.createSymbolicLink(session.resolve("2"), sentinel);
        List<Path> original = tree();
        assertThrows(CommonException.class, () -> save(upload, 2, "def"));
        assertThrows(CommonException.class, () -> service.checkChunk(upload));
        assertThrows(CommonException.class, () -> service.mergeFile(upload));
        assertEquals("unchanged", Files.readString(sentinel));
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, logs);
    }

    @Test
    void sessionIsScopedByTargetAndUserAndNeverCleansLegacyDirectories() throws IOException {
        UploadApiParamDTO upload = upload(properties.getJmalcloudTrashDir());
        Path sharedTemp = chunkRoot("alice").getParent();
        Path trash = Files.createDirectories(sharedTemp.resolve(properties.getJmalcloudTrashDir()));
        Path video = Files.createDirectories(sharedTemp.resolve(properties.getVideoTranscodeCache()));
        Files.writeString(trash.resolve("trash.txt"), "trash");
        Files.writeString(video.resolve("video.txt"), "video");
        save(upload, 1, "abc");

        UploadApiParamDTO otherDirectory = upload(upload.getIdentifier());
        otherDirectory.setCurrentDirectory("/other");
        assertEquals(List.of(), service.checkChunk(otherDirectory).getResume());
        assertThrows(CommonException.class, () -> service.mergeFile(otherDirectory));
        UploadApiParamDTO otherUser = upload(upload.getIdentifier());
        otherUser.setUsername("bob");
        otherUser.setUserId("bob-id");
        assertEquals(List.of(), service.checkChunk(otherUser).getResume());
        assertThrows(CommonException.class, () -> service.mergeFile(otherUser));

        save(upload, 2, "def");
        service.mergeFile(upload);
        assertEquals("trash", Files.readString(trash.resolve("trash.txt")));
        assertEquals("video", Files.readString(video.resolve("video.txt")));
    }

    private Path chunkRoot(String username) {
        return root.resolve(properties.getChunkFileDir()).resolve(username).resolve(MultipartUpload.PARTS_DIRECTORY);
    }

    private List<Path> tree() throws IOException {
        try (var paths = Files.walk(root)) {
            return paths.sorted().toList();
        }
    }

    private Path session() throws IOException {
        try (var sessions = Files.list(chunkRoot("alice"))) {
            return sessions.findFirst().orElseThrow();
        }
    }

    private UploadResponse save(UploadApiParamDTO upload, int number, String data) throws IOException {
        upload.setChunkNumber(number);
        UploadResponse response = new UploadResponse();
        service.uploadChunkFile(upload, response, new MockMultipartFile("file", data.getBytes(StandardCharsets.UTF_8)));
        return response;
    }

    static UploadApiParamDTO upload(String identifier) {
        UploadApiParamDTO upload = new UploadApiParamDTO();
        upload.setIdentifier(identifier);
        upload.setFilename("example.txt");
        upload.setRelativePath("example.txt");
        upload.setCurrentDirectory("/dest");
        upload.setUsername("alice");
        upload.setUserId("alice-id");
        upload.setTotalChunks(2);
        upload.setTotalSize(6L);
        return upload;
    }
}
