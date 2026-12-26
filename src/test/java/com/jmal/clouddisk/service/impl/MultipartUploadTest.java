package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadResponse;
import com.jmal.clouddisk.oss.web.WebOssService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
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

    @TempDir Path sandbox;
    private Path root;
    private Path outside;
    private FileProperties properties;
    private MultipartUpload service;
    private CommonFileService common;
    private CommonUserFileService userFiles;
    private WebOssService oss;
    private LogService logs;
    private IFileDAO files;

    @BeforeEach
    void init() throws IOException {
        root = Files.createDirectory(sandbox.resolve("storage"));
        outside = Files.createDirectory(sandbox.resolve("outside"));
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
    @ValueSource(strings = {" ", ".", "..", "../other", "nested/identifier", "nested\\identifier",
            "D:drive", "%2e%2e", "x\0y"})
    void invalidIdentifiersHaveNoSideEffects(String identifier) throws IOException {
        UploadApiParamDTO upload = upload(identifier);
        Path existing = Files.writeString(root.resolve("alice/dest/example.txt"), "original");
        List<Path> original = tree();
        assertRejected(upload, 1);
        assertEquals("original", Files.readString(existing));
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, files, oss, logs);
    }

    @Test
    void absoluteIdentifierDoesNotTouchOutsideDirectory() throws IOException {
        Path sentinel = Files.writeString(outside.resolve("sentinel"), "unchanged");
        List<Path> original = tree();
        assertRejected(upload(outside.toAbsolutePath().toString()), 1);
        assertEquals("unchanged", Files.readString(sentinel));
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, files, oss, logs);
    }

    @Test
    void oversizedIdentifiersAreRejectedWithoutSideEffects() throws IOException {
        List<Path> original = tree();
        for (String oversized : List.of("a".repeat(MultipartUpload.MAX_IDENTIFIER_LENGTH + 1), "b".repeat(10 * 1024))) {
            UploadApiParamDTO upload = upload(oversized);
            assertRejected(upload, 1);
        }
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, files, oss, logs);
    }

    @Test
    void maxLengthIdentifierIsAcceptedAndMerges() throws IOException {
        String maxIdentifier = "a".repeat(MultipartUpload.MAX_IDENTIFIER_LENGTH);
        UploadApiParamDTO upload = upload(maxIdentifier);
        assertFalse(save(upload, 1, "abc").isMerge());
        assertTrue(save(upload, 2, "def").isMerge());
        assertTrue(service.mergeFile(upload).isUpload());
        assertEquals("abcdef", Files.readString(root.resolve("alice/dest/example.txt")));
    }

    @Test
    void oversizedOrTooDeepPathsAndTotalChunksAreRejectedWithoutSideEffects() throws IOException {
        List<Path> original = tree();

        // Single segment > 255 UTF-8 bytes
        String longFilename = "a".repeat(256);
        UploadApiParamDTO longFileUpload = upload("valid-id");
        longFileUpload.setFilename(longFilename);
        longFileUpload.setRelativePath(longFilename);
        assertRejected(longFileUpload, 1);

        // Relative path depth > 32 segments (combined with /dest -> > 32)
        String deepRelative = "d/".repeat(32) + "example.txt";
        UploadApiParamDTO deepUpload = upload("valid-id");
        deepUpload.setRelativePath(deepRelative);
        assertRejected(deepUpload, 1);

        // Relative path > 1024 UTF-8 bytes
        String longRelative = ("a".repeat(100) + "/").repeat(10) + "example.txt";
        UploadApiParamDTO longRelativeUpload = upload("valid-id");
        longRelativeUpload.setRelativePath(longRelative);
        assertRejected(longRelativeUpload, 1);

        // Excessive totalChunks
        UploadApiParamDTO tooManyChunks = upload("valid-id");
        tooManyChunks.setTotalChunks(MultipartUpload.MAX_LOCAL_CHUNKS + 1);
        assertParameterError(() -> save(tooManyChunks, 1, "abc"));
        assertParameterError(() -> service.checkChunk(tooManyChunks));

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

    @ParameterizedTest
    @ValueSource(strings = {"", "alice", "alice/" + MultipartUpload.PARTS_DIRECTORY})
    void rejectsLinkedChunkAncestors(String linkedPath) throws IOException {
        Path link = root.resolve(properties.getChunkFileDir()).resolve(linkedPath);
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, outside);
        List<Path> original = tree();
        assertRejected(upload("6-example"), 1);
        assertEquals(original, tree());
        try (var paths = Files.list(outside)) {
            assertEquals(0, paths.count());
        }
        verifyNoInteractions(userFiles, files, oss, logs);
    }

    @Test
    void rejectsLinkedSession() throws IOException {
        UploadApiParamDTO upload = upload("6-example");
        save(upload, 1, "abc");
        Path session = session();
        Path parked = Files.move(session, outside.resolve("session"));
        Files.createSymbolicLink(session, parked);
        List<Path> original = tree();
        assertRejected(upload, 2);
        assertEquals("abc", Files.readString(parked.resolve("1")));
        assertEquals("2", Files.readString(parked.resolve(".total")));
        assertFalse(Files.exists(parked.resolve("2")));
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, files, oss, logs);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", ".total"})
    void rejectsLinkedPartOrMetadata(String name) throws IOException {
        UploadApiParamDTO upload = upload("6-example");
        save(upload, 1, "abc");
        Path sentinel = Files.writeString(outside.resolve("sentinel"), "unchanged");
        Path entry = session().resolve(name);
        Files.deleteIfExists(entry);
        Files.createSymbolicLink(entry, sentinel);
        List<Path> original = tree();
        assertRejected(upload, 2);
        assertEquals("unchanged", Files.readString(sentinel));
        assertEquals(original, tree());
        verifyNoInteractions(userFiles, oss, logs);
    }

    @Test
    void cleanupRejectsSessionLinkPresentAfterRegistration() throws IOException {
        UploadApiParamDTO upload = upload("6-example");
        save(upload, 1, "abc");
        save(upload, 2, "def");
        Path session = session();
        Path parked = outside.resolve("session");
        doAnswer(call -> {
            Files.move(session, parked);
            Files.createSymbolicLink(session, parked);
            return null;
        }).when(logs).syncAddLogFileOperation(eq("alice"), anyString(), anyString());

        assertParameterError(() -> service.mergeFile(upload));
        assertEquals("abcdef", Files.readString(root.resolve("alice/dest/example.txt")));
        assertTrue(Files.isSymbolicLink(session));
        assertEquals("abc", Files.readString(parked.resolve("1")));
        assertEquals("def", Files.readString(parked.resolve("2")));
        assertEquals("2", Files.readString(parked.resolve(".total")));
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

    private void assertRejected(UploadApiParamDTO upload, int part) {
        assertParameterError(() -> save(upload, part, "abc"));
        assertParameterError(() -> service.checkChunk(upload));
        assertParameterError(() -> service.mergeFile(upload));
    }

    private static void assertParameterError(Executable operation) {
        assertEquals(ExceptionType.PARAMETERS_VALUE.getCode(), assertThrows(CommonException.class, operation).getCode());
    }

    private Path chunkRoot(String username) {
        return root.resolve(properties.getChunkFileDir()).resolve(username).resolve(MultipartUpload.PARTS_DIRECTORY);
    }

    private List<Path> tree() throws IOException {
        try (var paths = Files.walk(sandbox)) {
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
