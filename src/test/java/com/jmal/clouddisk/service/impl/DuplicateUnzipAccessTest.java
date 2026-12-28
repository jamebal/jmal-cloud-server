package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.rbac.UserLoginContext;
import com.jmal.clouddisk.util.CompressUtils;
import com.jmal.clouddisk.util.ResponseResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DuplicateUnzipAccessTest {
    private static final String SOURCE_ID = "source-id";
    private static final String DESTINATION_ID = "destination-id";

    @Mock private IFileDAO files;
    @Mock private IShareDAO shares;
    @Mock private CommonFileService common;
    @Mock private CommonUserService users;
    @Mock private CommonUserFileService storage;
    @Mock private LogService logs;
    @Spy private FileProperties properties = new FileProperties();
    @Spy private UserLoginHolder login = new UserLoginHolder();
    @InjectMocks private FileServiceImpl service;
    @TempDir Path root;

    @BeforeEach
    void setUp() throws IOException {
        properties.setRootDir(root.toRealPath().toString());
        var user = new UserLoginContext();
        user.setUsername("alice");
        user.setUserId("alice-id");
        lenient().doReturn(user).when(login).getCurrentUser();
        lenient().when(users.getUserNameById("alice-id")).thenReturn("alice");
        lenient().when(users.getUserNameById("bob-id")).thenReturn("bob");
        lenient().when(common.getUserDirectory("/in/")).thenReturn("/in/");
        lenient().when(common.getUserDirectory("/")).thenReturn("/");
    }

    @Test
    void ownerCanDuplicateAFileBesideTheOriginal() throws IOException {
        file(SOURCE_ID, "alice", "/in/", "original.txt", false);
        Path original = textFile("alice");

        assertEquals(0, service.duplicate(SOURCE_ID, "copy.txt").getCode());

        Path copy = original.resolveSibling("copy.txt");
        assertEquals("original", Files.readString(copy));
        assertEquals("original", Files.readString(original));
        verify(storage).createFile(eq("alice"), eq(copy.toRealPath().toFile()), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cannotDuplicateIntoAnotherUsersDirectoryEvenIfTheSourceIsReadable(boolean publicShare) throws IOException {
        FileDocument source = file(SOURCE_ID, "bob", "/in/", "original.txt", false);
        Path original = textFile("bob");
        if (publicShare) {
            FileDocument folder = file("parent-id", "bob", "/", "in", true);
            lenient().when(files.findByUserIdAndPathAndName("bob-id", File.separator, "in")).thenReturn(folder);
            source.setIsShare(true);
            source.setShareId("share-id");
            source.setExpiresAt(Long.MAX_VALUE);
            var share = new ShareDO();
            share.setId("share-id");
            share.setUserId("bob-id");
            share.setIsPrivacy(false);
            share.setOperationPermissionList(List.of(OperationPermission.DOWNLOAD));
            lenient().when(shares.findById(share.getId())).thenReturn(share);
        }
        List<Path> before = paths();

        assertRejected(() -> service.duplicate(SOURCE_ID, "copy.txt"));

        assertEquals(before, paths());
        assertEquals("original", Files.readString(original));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"nested/copy.txt", "nested\\copy.txt", ".", "..", ""})
    void duplicateRequiresASingleFilename(String filename) throws IOException {
        file(SOURCE_ID, "alice", "/in/", "original.txt", false);
        Path original = textFile("alice");
        Files.createDirectory(original.resolveSibling("nested"));
        List<Path> before = paths();

        assertRejected(() -> service.duplicate(SOURCE_ID, filename));

        assertEquals(before, paths());
        assertEquals("original", Files.readString(original));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = DESTINATION_ID)
    void ownerCanPreviewOrExtractAnArchive(String destinationId) throws IOException {
        Path archive = archive("alice");
        Path destination = destination("alice");
        boolean write = destinationId != null;
        try (var compression = mockStatic(CompressUtils.class)) {
            compression.when(() -> CompressUtils.decompress(anyString(), anyString(), eq(write))).thenAnswer(call -> {
                assertEquals(archive.toRealPath(), Path.of(call.getArgument(0, String.class)).toRealPath());
                Path output = Path.of(call.getArgument(1, String.class));
                if (write) {
                    assertEquals(destination.toRealPath(), output.toRealPath());
                } else {
                    Path previewRoot = root.toRealPath().resolve(properties.getChunkFileDir()).resolve("alice");
                    assertTrue(output.toAbsolutePath().normalize().startsWith(previewRoot));
                }
                Files.createDirectories(output);
                Files.writeString(output.resolve("entry.txt"), write ? "entry" : "");
                return null;
            });

            assertEquals(0, service.unzip(SOURCE_ID, destinationId).getCode());

            compression.verify(() -> CompressUtils.decompress(anyString(), anyString(), eq(write)));
            if (write) {
                assertEquals("entry", Files.readString(destination.resolve("entry.txt")));
            } else {
                assertFalse(Files.exists(destination.resolve("entry.txt")));
            }
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = DESTINATION_ID)
    void unzipChecksSourcePermissionForPreviewAndExtraction(String destinationId) throws IOException {
        Path archive = archive("bob");
        destination("alice");

        assertUnzipRejected(archive, destinationId);
    }

    @Test
    void unzipChecksDestinationPermissionEvenWithAnOwnedSource() throws IOException {
        Path archive = archive("alice");
        Files.createDirectories(root.resolve("alice/out"));
        destination("bob");

        assertUnzipRejected(archive, DESTINATION_ID);
    }

    private void assertUnzipRejected(Path archive, String destinationId) throws IOException {
        List<Path> before = paths();
        byte[] original = Files.readAllBytes(archive);
        try (var compression = mockStatic(CompressUtils.class)) {
            assertRejected(() -> service.unzip(SOURCE_ID, destinationId));
            compression.verify(() -> CompressUtils.decompress(anyString(), anyString(), anyBoolean()), never());
        }
        assertEquals(before, paths());
        assertArrayEquals(original, Files.readAllBytes(archive));
    }

    private void assertRejected(Supplier<ResponseResult<Object>> action) {
        try {
            Integer code = action.get().getCode();
            assertNotNull(code);
            assertNotEquals(0, code);
        } catch (CommonException error) {
            assertNotEquals(0, error.getCode());
        }
        verifyNoInteractions(storage, logs);
    }

    private Path textFile(String owner) throws IOException {
        Path path = Files.createDirectories(root.resolve(owner).resolve("in"));
        return Files.writeString(path.resolve("original.txt"), "original");
    }

    private Path archive(String owner) throws IOException {
        file(SOURCE_ID, owner, "/in/", "source.zip", false);
        Path path = Files.createDirectories(root.resolve(owner).resolve("in")).resolve("source.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            zip.putNextEntry(new ZipEntry("entry.txt"));
            zip.closeEntry();
        }
        return path;
    }

    private Path destination(String owner) throws IOException {
        file(DESTINATION_ID, owner, "/", "out", true);
        return Files.createDirectories(root.resolve(owner).resolve("out"));
    }

    private FileDocument file(String id, String owner, String directory, String name, boolean folder) {
        var document = new FileDocument();
        document.setId(id);
        document.setUserId(owner + "-id");
        document.setPath(directory);
        document.setName(name);
        document.setIsFolder(folder);
        lenient().when(common.getById(id)).thenReturn(document);
        lenient().when(common.getFileDocumentById(id, true)).thenReturn(document);
        return document;
    }

    private List<Path> paths() throws IOException {
        try (var entries = Files.walk(root)) {
            return entries.sorted().toList();
        }
    }
}
