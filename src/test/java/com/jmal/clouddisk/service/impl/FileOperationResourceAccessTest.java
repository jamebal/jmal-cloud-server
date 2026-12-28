package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IFileQueryDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.dao.ITrashDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.lucene.LuceneService;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.dto.FileBaseOssPathDTO;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.FileInfo;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.ShortSignedIdUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FileOperationResourceAccessTest {
    private static final String ALICE = "alice-id";
    private static final String BOB = "bob-id";
    private static final String BOB_BUCKET = "/bob/operation-test";
    private static final String ALICE_BUCKET = "/alice/operation-test";

    @Mock private IFileDAO files;
    @Mock private IFileQueryDAO query;
    @Mock private IShareDAO shares;
    @Mock private ITrashDAO trash;
    @Mock private CommonUserService users;
    @Mock private CommonUserFileService userFiles;
    @Mock private UserLoginHolder login;
    @Mock private CommonFileService common;
    @Mock private MessageService messages;
    @Mock private LogService logs;
    @Mock private LuceneService lucene;
    @Mock private WebOssService oss;
    @Spy private FileProperties properties = new FileProperties();
    @InjectMocks private FileServiceImpl service;
    @TempDir Path root;

    private final MockHttpServletRequest request = new MockHttpServletRequest();

    @BeforeEach
    void setUp() {
        properties.setRootDir(root.toString());
        lenient().when(login.getUserId()).thenReturn(ALICE);
        lenient().when(login.getUsername()).thenReturn("alice");
        lenient().when(users.getUserNameById(ALICE)).thenReturn("alice");
        lenient().when(users.getUserNameById(BOB)).thenReturn("bob");
        lenient().when(users.getUserIdByUserName("bob")).thenReturn(BOB);
        lenient().when(common.getUserDirectory(nullable(String.class))).thenAnswer(call -> {
            String path = call.getArgument(0);
            return path == null ? "/" : path.endsWith("/") ? path : path + "/";
        });
        lenient().when(logs.getLogOperation()).thenReturn(new LogOperation());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
        CaffeineUtil.removeOssDiameterPrefixCache(ALICE_BUCKET);
        CaffeineUtil.removeOssDiameterPrefixCache(BOB_BUCKET);
    }

    @Test
    void downloadsOwnedFileAndChecksAllIdsBeforeLoggingOrWriting() throws Exception {
        FileDocument owned = file("owned", ALICE, "/", "owned.txt", false);
        file("foreign", BOB, "/", "private.txt", false);
        stored("alice/owned.txt", "owner data");
        for (String denied : List.of("foreign", "missing")) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            response.setHeader("X-Test", "untouched");
            List<String> batch = List.of(owned.getId(), denied);
            assertDenied(() -> service.isAllowDownload(batch));
            assertDenied(() -> service.isAllowPackageDownload(batch));
            assertDenied(() -> service.packageDownload(request, response, batch));
            assertEquals("untouched", response.getHeader("X-Test"));
            assertEquals(0, response.getContentAsByteArray().length);
        }
        verifyNoInteractions(logs, messages, oss);

        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(service.isAllowPackageDownload(List.of(owned.getId())).getData().allowDownload());
        service.packageDownload(request, response, List.of(owned.getId()));
        try (var zip = new ZipInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            assertEquals("owned.txt", zip.getNextEntry().getName());
            assertEquals("owner data", new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            assertNull(zip.getNextEntry());
        }
    }

    @Test
    void downloadUsesActiveSharePermissionsAndExactRootIncludingPrivateTokens() throws Exception {
        FileDocument shareRoot = file("root", BOB, "/", "shared", true);
        FileDocument child = file("child", BOB, "/shared/", "notes.txt", false);
        FileDocument neighbor = file("neighbor", BOB, "/shared-other/", "notes.txt", false);
        FileDocument duplicateRoot = file("same-location", BOB, "/", "shared", true);
        ShareDO share = share(shareRoot, child, true, OperationPermission.DOWNLOAD);
        markShared(neighbor, share);
        markShared(duplicateRoot, share);
        stored("bob/shared/notes.txt", "shared data");

        assertDenied(() -> service.isAllowDownload(List.of(child.getId())));
        setToken(ShortSignedIdUtil.generateToken("unrelated", "abcd"));
        assertDenied(() -> service.isAllowDownload(List.of(child.getId())));
        setToken(token(share));
        assertDenied(() -> service.isAllowDownload(List.of(neighbor.getId())));
        assertDenied(() -> service.isAllowDownload(List.of(duplicateRoot.getId())));
        assertDenied(() -> service.isAllowDownload(List.of(child.getId(), neighbor.getId())));
        MockHttpServletResponse response = new MockHttpServletResponse();
        service.packageDownload(request, response, List.of(child.getId()));
        assertTrue(response.getContentAsByteArray().length > 0);

        share.setExpireDate(java.time.LocalDateTime.of(2000, 1, 1, 0, 0));
        assertDenied(() -> service.isAllowDownload(List.of(child.getId())));
        share.setExpireDate(null);
        share.setIsPrivacy(false);
        request.removeHeader(Constants.SHARE_TOKEN);
        assertTrue(service.isAllowDownload(List.of(child.getId())).getData().allowDownload());
    }

    @Test
    void deleteAndSweepFromDrivePreflightTheWholeBatchIncludingItsStorage() throws Exception {
        FileDocument owned = file("owned", ALICE, "/", "owned.txt", false);
        file("foreign", BOB, "/", "private.txt", false);
        String ownedOss = ALICE_BUCKET.substring(1) + "/object.txt";
        file(ownedOss, ALICE, "/operation-test/", "object.txt", false);
        CaffeineUtil.setOssDiameterPrefixCache(ALICE_BUCKET, new BucketInfo());
        Path source = stored("alice/owned.txt", "untouched");
        for (boolean sweep : List.of(false, true)) {
            for (String denied : List.of("foreign", "missing", ownedOss)) {
                assertDenied(() -> service.delete("bob", "/operation-test", List.of("owned", denied), "bob", sweep));
            }
        }
        file("stale", ALICE, "/", "no-longer-on-disk.txt", false);
        CommonException stale = assertThrows(CommonException.class,
                () -> service.delete("alice", "/", List.of(owned.getId(), "stale"), "alice", true));
        assertEquals(ExceptionType.FILE_NOT_FIND.getCode(), stale.getCode());
        assertEquals("untouched", Files.readString(source));
        verifyNoInteractions(files, trash, oss, messages, logs);
        verify(common, never()).deleteDependencies(anyString(), anyList());

        assertEquals(0, service.delete("bob", "/operation-test", List.of(owned.getId()), "bob", true).getCode());
        assertFalse(Files.exists(source));
        verify(files).removeById(owned.getId());
    }

    @Test
    void deleteRequiresDeletePermissionOnEachSharedFile() throws Exception {
        FileDocument directory = file("root", BOB, "/", "shared", true);
        FileDocument child = file("child", BOB, "/shared/", "file.txt", false);
        FileDocument outside = file("outside", BOB, "/other/", "file.txt", false);
        ShareDO share = share(directory, child, true, OperationPermission.PUT);
        markShared(outside, share);
        Path target = stored("bob/shared/file.txt", "content");
        setToken(token(share));
        assertDenied(() -> service.delete("bob", "/shared", List.of(child.getId()), "bob", true));
        share.setOperationPermissionList(List.of(OperationPermission.DELETE));
        assertDenied(() -> service.delete("bob", "/shared", List.of(child.getId(), outside.getId()), "bob", true));
        assertTrue(Files.exists(target));
        verifyNoInteractions(files, logs, trash, messages, oss);
        assertEquals(0, service.delete("alice", "/", List.of(child.getId()), "alice", true).getCode());
        assertFalse(Files.exists(target));
        verify(files).removeById(child.getId());
    }

    @Test
    void renameChecksTheTargetAndAnyFileItWouldReplace() throws Exception {
        FileDocument shared = file("folder", BOB, "/", "shared", true);
        FileDocument member = file("member", BOB, "/shared/", "notes.txt", false);
        FileDocument outside = file("outside", BOB, "/other/", "secret.txt", false);
        ShareDO share = share(shared, member, true, OperationPermission.PUT);
        Path original = stored("bob/shared/notes.txt", "before");

        assertDenied(() -> service.rename("renamed.txt", "bob", member.getId(), shared.getId()));
        setToken(token(share));
        assertDenied(() -> service.rename("renamed.txt", "bob", outside.getId(), shared.getId()));
        FileDocument occupied = file("occupied", BOB, "/shared/", "occupied.txt", false);
        when(files.findByUserIdAndPathAndName(BOB, "/shared/", "occupied.txt")).thenReturn(occupied);
        assertDenied(() -> service.rename("occupied.txt", "alice", member.getId(), shared.getId()));
        verify(files, never()).setNameAndSuffixById(anyString(), anyString(), anyString());
        verifyNoInteractions(logs, messages, oss);
        assertTrue(Files.exists(original));

        when(files.findFileBaseOssPathDTOById(member.getId())).thenReturn(new FileBaseOssPathDTO(
                member.getId(), member.getName(), member.getPath(), member.getUserId(), false, null));
        assertEquals(0, service.rename("renamed.txt", "alice", member.getId(), null).getCode());
        verify(common, timeout(3000)).pushMessageOperationFileSuccess(anyString(), anyString(), eq("alice"), eq("重命名"));
        assertEquals("before", Files.readString(root.resolve("bob/shared/renamed.txt")));
        assertFalse(Files.exists(original));
    }

    @Test
    void creationUsesTheAuthorizedParentAndCannotEscapeThroughClientPaths() throws Exception {
        FileDocument shareRoot = file("root", BOB, "/", "shared", true);
        FileDocument child = file("child", BOB, "/shared/", "sub", true);
        FileDocument sibling = file("sibling", BOB, "/shared-other/", "sub", true);
        ShareDO share = share(shareRoot, child, true, OperationPermission.UPLOAD);
        markShared(sibling, share);
        Files.createDirectories(root.resolve("bob/shared/sub"));
        Files.createDirectories(root.resolve("bob/shared-other/sub"));
        UploadApiParamDTO upload = forgedDirectory();
        upload.setFilename("new-folder");
        upload.setFolder(child.getId());

        assertDenied(() -> service.addFile("new.txt", false, "bob", "/shared-other/sub", child.getId()));
        assertDenied(() -> service.newFolder(upload));
        setToken(token(share));
        assertDenied(() -> service.addFile("new.txt", false, "bob", "/shared-other/sub", sibling.getId()));
        assertThrows(CommonException.class, () -> service.addFile("../elsewhere", false, "bob", "/", child.getId()));
        assertEquals(0, service.addFile("new.txt", false, "alice", "/shared-other/sub", child.getId()).getCode());
        assertEquals(0, service.newFolder(upload).getCode());
        assertTrue(Files.isRegularFile(root.resolve("bob/shared/sub/new.txt")));
        assertTrue(Files.isDirectory(root.resolve("bob/shared/sub/new-folder")));
        assertFalse(Files.exists(root.resolve("bob/shared-other/sub/new.txt")));
        assertFalse(Files.exists(root.resolve("bob/shared-other/sub/new-folder")));
    }

    @Test
    void directoryEndpointsScopeQueryToCallerOrAuthorizedDirectory() {
        FileDocument shareRoot = file("root", BOB, "/", "shared", true);
        FileDocument child = file("child", BOB, "/shared/", "sub", true);
        FileDocument outside = file("outside", BOB, "/", "private", true);
        ShareDO share = share(shareRoot, child, true, OperationPermission.UPLOAD);
        markShared(outside, share);
        CaffeineUtil.setOssDiameterPrefixCache(BOB_BUCKET, new BucketInfo());
        CaffeineUtil.setOssDiameterPrefixCache(ALICE_BUCKET, new BucketInfo());
        String ownedOss = ALICE_BUCKET.substring(1) + "/folder/";
        file(ownedOss, ALICE, "/operation-test/", "folder", true);

        assertDenied(() -> service.queryFileTree(forgedDirectory(), child.getId()));
        assertDenied(() -> service.searchFileAndOpenDir(forgedDirectory(), outside.getId(), child.getId()));
        assertDenied(() -> service.searchFileAndOpenDir(forgedDirectory(), BOB_BUCKET + "/unshared/", child.getId()));
        verifyNoInteractions(query, oss, messages);

        service.queryFileTree(forgedDirectory(), null);
        verify(query).getDirDocuments(argThat(dto -> ALICE.equals(dto.getUserId()) && "/".equals(dto.getCurrentDirectory())
                && "alice".equals(dto.getUsername()) && dto.getFolder() == null));
        setToken(token(share));
        when(query.getFileIntroVO(any())).thenReturn(Page.empty());
        service.searchFileAndOpenDir(forgedDirectory(), child.getId(), outside.getId());
        verify(query).getFileIntroVO(argThat(dto -> BOB.equals(dto.getUserId()) && "/shared/sub/".equals(dto.getCurrentDirectory())
                && "bob".equals(dto.getUsername()) && "path".equals(dto.getQueryFileType()) && !dto.getIsTrash()));

        when(oss.searchFileAndOpenOssFolder(eq(Path.of("alice", "operation-test", "folder")), any()))
                .thenReturn(ResultUtil.success());
        service.queryFileTree(forgedDirectory(), ownedOss);
        CommonException archiveDenied = assertThrows(CommonException.class,
                () -> service.isAllowPackageDownload(List.of(ownedOss)));
        assertEquals(ExceptionType.WARNING.getCode(), archiveDenied.getCode());
        verify(oss).searchFileAndOpenOssFolder(eq(Path.of("alice", "operation-test", "folder")),
                argThat(dto -> ALICE.equals(dto.getUserId()) && "alice".equals(dto.getUsername())));
    }

    @Test
    void ownerCanOpenAnOssPrefixWithoutADirectoryMarker() {
        CaffeineUtil.setOssDiameterPrefixCache(ALICE_BUCKET, new BucketInfo());
        CaffeineUtil.setOssDiameterPrefixCache(BOB_BUCKET, new BucketInfo());
        IOssService storage = mock(IOssService.class);
        try (var configuration = mockStatic(OssConfigService.class)) {
            configuration.when(() -> OssConfigService.getOssStorageService(ALICE_BUCKET)).thenReturn(storage);
            when(storage.getFileInfoListCache("virtual/")).thenReturn(List.of(new FileInfo("virtual/file.txt", null, 1, null)));
            when(oss.searchFileAndOpenOssFolder(eq(Path.of("alice", "operation-test", "virtual")), any()))
                    .thenReturn(ResultUtil.success());

            assertDenied(() -> service.queryFileTree(forgedDirectory(), BOB_BUCKET + "/virtual/"));
            configuration.verifyNoInteractions();
            assertEquals(0, service.queryFileTree(forgedDirectory(), ALICE_BUCKET + "/virtual/").getCode());
            verify(storage).getFileInfoListCache("virtual/");
            verify(oss).searchFileAndOpenOssFolder(eq(Path.of("alice", "operation-test", "virtual")),
                    argThat(dto -> ALICE.equals(dto.getUserId()) && "alice".equals(dto.getUsername())));
        }
    }

    @Test
    void searchOpensOnlyTheActualParentOfAnAuthorizedFile() {
        FileDocument own = file("owned", ALICE, "/actual/", "file.txt", false);
        FileDocument shared = file("shared", BOB, "/hidden/", "file.txt", false);
        ShareDO share = share(shared, shared, true, OperationPermission.DOWNLOAD);
        when(query.getFileIntroVO(any())).thenReturn(Page.empty());
        service.searchFileAndOpenDir(forgedDirectory(), own.getId(), "outside");
        verify(query).getFileIntroVO(argThat(dto -> ALICE.equals(dto.getUserId())
                && "/actual/".equals(dto.getCurrentDirectory())));
        setToken(token(share));
        assertDenied(() -> service.searchFileAndOpenDir(forgedDirectory(), shared.getId(), "outside"));
        verifyNoMoreInteractions(query);
    }

    @Test
    void trashMutationsPreflightEveryIdBeforeScheduling() {
        when(trash.findIdsByUserIdAndIdIn(ALICE, List.of("owned", "foreign"))).thenReturn(List.of("owned"));
        assertDenied(() -> service.restore(List.of("owned", "foreign"), "alice"));
        assertDenied(() -> service.sweep(List.of("owned", "foreign"), "alice"));
        assertDenied(() -> service.restore(List.of("owned"), "bob"));
        verifyNoInteractions(logs, messages, oss);
        verify(trash, never()).findAndRemoveByUserIdAndId(anyString(), anyString());
        verify(trash, never()).findAllFileBaseDTOAndRemoveByUserIdAndIdIn(anyString(), anyList());
        verify(common, never()).deleteDependencies(anyString(), anyList());

        when(trash.findIdsByUserIdAndIdIn(ALICE, List.of("owned"))).thenReturn(List.of("owned"));
        assertEquals(0, service.restore(List.of("owned"), "alice").getCode());
        verify(trash, timeout(3000)).findAndRemoveByUserIdAndId(ALICE, "owned");
        assertEquals(0, service.sweep(List.of("owned"), "alice").getCode());
        verify(trash, timeout(3000)).findAllFileBaseDTOAndRemoveByUserIdAndIdIn(ALICE, List.of("owned"));
    }

    private static UploadApiParamDTO forgedDirectory() {
        UploadApiParamDTO upload = new UploadApiParamDTO();
        upload.setUsername("bob");
        upload.setUserId(BOB);
        upload.setQueryFileType("trash");
        upload.setIsTrash(true);
        upload.setFolder("outside");
        upload.setCurrentDirectory("/shared-other/sub");
        return upload;
    }

    private FileDocument file(String id, String owner, String path, String name, boolean directory) {
        FileDocument file = new FileDocument();
        file.setId(id);
        file.setUserId(owner);
        file.setPath(path);
        file.setName(name);
        file.setIsFolder(directory);
        lenient().when(common.getFileDocumentById(id, true)).thenReturn(file);
        return file;
    }

    private ShareDO share(FileDocument rootFile, FileDocument target, boolean privateShare, OperationPermission permission) {
        ShareDO share = new ShareDO();
        share.setId("share");
        share.setUserId(rootFile.getUserId());
        share.setFileId(rootFile.getId());
        share.setIsPrivacy(privateShare);
        share.setExtractionCode("abcd");
        share.setOperationPermissionList(List.of(permission));
        markShared(rootFile, share);
        markShared(target, share);
        when(shares.findById(share.getId())).thenReturn(share);
        return share;
    }

    private static void markShared(FileDocument file, ShareDO share) {
        file.setIsShare(true);
        file.setShareId(share.getId());
    }

    private void setToken(String token) {
        request.removeHeader(Constants.SHARE_TOKEN);
        request.addHeader(Constants.SHARE_TOKEN, token);
    }

    private static String token(ShareDO share) {
        return ShortSignedIdUtil.generateToken(share.getId(), share.getExtractionCode());
    }

    private Path stored(String relative, String content) throws Exception {
        Path path = root.resolve(relative);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    private static void assertDenied(Executable operation) {
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), assertThrows(CommonException.class, operation).getCode());
    }
}
