package com.jmal.clouddisk.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.controller.rest.ShareUploadFileController;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadResponse;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.IUserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.InvalidPropertyException;
import org.springframework.beans.MutablePropertyValues;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.bind.WebDataBinder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UploadAuthorizationTest {
    @TempDir Path root;
    private final UserLoginHolder login = mock(UserLoginHolder.class);
    private final CommonUserService users = mock(CommonUserService.class);
    private final IShareService shares = mock(IShareService.class);
    private final CommonFileService common = mock(CommonFileService.class);
    private final CommonUserFileService userFiles = mock(CommonUserFileService.class);
    private final IFileDAO files = mock(IFileDAO.class);
    private final IShareDAO shareDAO = mock(IShareDAO.class);
    private FileServiceImpl service;
    private ShareUploadFileController controller;
    private MultipartUpload multipart;
    private ShareDO share;
    private MockHttpServletRequest request;

    @BeforeEach
    void init() throws IOException {
        FileProperties properties = new FileProperties();
        properties.setRootDir(root.toString());
        WebOssService oss = mock(WebOssService.class);
        LogService logs = mock(LogService.class);
        multipart = spy(new MultipartUpload(properties, common, userFiles, oss, logs, files));
        service = new FileServiceImpl(files, null, null, shareDAO, users, login, null, properties, common, userFiles,
                null, multipart, oss, null, null, null, null, null, logs, null);
        IUserService shareUsers = mock(IUserService.class);
        controller = new ShareUploadFileController(service, shares, shareUsers, common);

        share = new ShareDO();
        share.setFileId("shared-root");
        share.setUserId("alice-id");
        share.setOperationPermissionList(List.of(OperationPermission.UPLOAD));
        when(shares.getShare("share-id")).thenReturn(share);
        when(shareUsers.getUserNameById("alice-id")).thenReturn("alice");
        request = new MockHttpServletRequest();
        request.addHeader(Constants.SHARE_ID, "share-id");
        request.addHeader(Constants.SHARE_TOKEN, "verified-token");
        when(common.getFileDocumentById("shared-root", true)).thenReturn(folder("shared-root", "alice-id", "/", "dest"));
        Files.createDirectories(root.resolve("alice/dest/sub"));
    }

    @Test
    void formBindingIgnoresUploadPermissions() {
        UploadApiParamDTO upload = new UploadApiParamDTO();
        new WebDataBinder(upload).bind(new MutablePropertyValues(Map.of(
                "username", "alice", "authorizedShareUpload", "true", "operationPermissionList", "UPLOAD")));

        assertEquals("alice", upload.getUsername());
        assertFalse(upload.hasAuthorizedShareUpload());
        assertNull(upload.getOperationPermissionList());
    }

    @Test
    void formBindingRejectsIndexedUploadPermissions() {
        UploadApiParamDTO upload = new UploadApiParamDTO();
        WebDataBinder binder = new WebDataBinder(upload);
        MutablePropertyValues values = new MutablePropertyValues(Map.of("operationPermissionList[0]", "UPLOAD"));

        assertThrows(InvalidPropertyException.class, () -> binder.bind(values));
        assertNull(upload.getOperationPermissionList());
    }

    @Test
    void jacksonIgnoresUploadPermissionsWhenReadingAndWriting() throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        UploadApiParamDTO upload = mapper.readValue("{\"operationPermissionList\":[\"UPLOAD\"]}", UploadApiParamDTO.class);
        assertNull(upload.getOperationPermissionList());

        upload.grantOperationPermissions(List.of(OperationPermission.UPLOAD));
        upload.setPageIndex(1);
        upload.setPageSize(10);
        assertFalse(mapper.valueToTree(upload).has("operationPermissionList"));
    }

    @Test
    void grantedPermissionsAreCopiedAndCanBeClearedWithNull() {
        UploadApiParamDTO upload = new UploadApiParamDTO();
        List<OperationPermission> permissions = new ArrayList<>(List.of(OperationPermission.UPLOAD));
        upload.grantOperationPermissions(permissions);
        permissions.clear();

        assertEquals(List.of(OperationPermission.UPLOAD), upload.getOperationPermissionList());
        assertThrows(UnsupportedOperationException.class,
                () -> upload.getOperationPermissionList().add(OperationPermission.PUT));
        upload.grantOperationPermissions(null);
        assertNull(upload.getOperationPermissionList());
    }

    @Test
    void nonShareUploadClearsPreviouslyGrantedPermissionAndRejectsForeignOwner() throws IOException {
        when(login.getUserId()).thenReturn("bob-id");
        when(login.getUsername()).thenReturn("bob");
        UploadApiParamDTO foreign = requestUpload("abc");
        foreign.setChunkNumber(1);
        multipart.uploadChunkFile(foreign, new UploadResponse(), foreign.getFile());
        foreign.setChunkNumber(2);
        multipart.uploadChunkFile(foreign, new UploadResponse(), part("def"));
        clearInvocations(multipart);
        for (Executable operation : List.<Executable>of(
                () -> service.merge(foreign), () -> service.checkChunkUploaded(foreign), () -> service.upload(foreign))) {
            foreign.grantOperationPermissions(List.of(OperationPermission.UPLOAD));
            assertDenied(operation);
            assertNull(foreign.getOperationPermissionList());
        }
        assertFalse(Files.exists(root.resolve("alice/dest/example.txt")));
        verifyNoInteractions(multipart);
    }

    @Test
    void foreignFolderIdAndUploadMetadataDoNotProveAMount() {
        when(login.getUserId()).thenReturn("bob-id");
        when(login.getUsername()).thenReturn("bob");
        FileDocument folder = folder("shared-root", "alice-id", "/", "dest");
        folder.setOperationPermissionList(List.of(OperationPermission.UPLOAD));
        folder.setShareId("share-id");
        when(common.getFileDocumentById("shared-root", true)).thenReturn(folder);
        when(shareDAO.findById("share-id")).thenReturn(share);
        UploadApiParamDTO upload = requestUpload("abc");
        upload.setFolder("shared-root");
        assertDenied(() -> service.merge(upload));
        assertDenied(() -> service.checkChunkUploaded(upload));
        verifyNoInteractions(multipart);
    }

    @Test
    void validUploadShareCanResumeAndMergeWithinAnAuthorizedChild() throws IOException {
        when(common.getFileDocumentById("child", true)).thenReturn(folder("child", "alice-id", "/dest/", "sub"));
        UploadApiParamDTO upload = requestUpload("abc");
        upload.setFileId("child");
        upload.setFolder("ignored-client-mount");
        upload.setCurrentDirectory("/outside");
        upload.setChunkNumber(1);
        controller.uploadPost(request, upload);
        assertNull(upload.getFolder());
        assertEquals(List.of(1), ((UploadResponse) controller.checkUpload(request, upload).getData()).getResume());
        upload.setChunkNumber(2);
        upload.setFile(part("def"));
        controller.uploadPost(request, upload);
        upload.setTotalChunks(null);
        controller.merge(request, upload);
        assertEquals("abcdef", Files.readString(root.resolve("alice/dest/sub/example.txt")));
        assertFalse(Files.exists(root.resolve("alice/outside")));
        verify(common, never()).getFileDocumentById("ignored-client-mount", true);
        verify(shares, times(4)).validShare("verified-token", share);
    }

    @Test
    void shareCannotChooseSiblingForeignMountOrUnsafeFilename() throws IOException {
        when(common.getFileDocumentById("sibling", true)).thenReturn(folder("sibling", "alice-id", "/", "dest-other"));
        when(common.getFileDocumentById("foreign", true)).thenReturn(folder("foreign", "bob-id", "/dest/", "sub"));
        FileDocument mount = folder("mount", "alice-id", "/dest/", "mount");
        mount.setMountFileId("foreign");
        when(common.getFileDocumentById("mount", true)).thenReturn(mount);
        UploadApiParamDTO upload = requestUpload("abc");
        for (String id : List.of("sibling", "foreign", "mount")) {
            upload.setFileId(id);
            assertDenied(() -> controller.merge(request, upload));
            assertDenied(() -> controller.checkUpload(request, upload));
        }
        upload.setFileId(null);
        upload.setFilename("folder%2Fexample.txt");
        assertThrows(CommonException.class, () -> controller.uploadPost(request, upload));
        upload.setFilename("example.txt");
        upload.setRelativePath("../example.txt");
        assertThrows(CommonException.class, () -> controller.merge(request, upload));
        upload.setFilenames(List.of("safe.txt", "nested/%2e%2e/hidden.txt"));
        assertThrows(CommonException.class, () -> controller.publicCheckFileExist(request, upload));
        verifyNoInteractions(multipart, files, userFiles);

        Path outside = Files.createDirectory(root.resolve("outside"));
        Files.createSymbolicLink(root.resolve("alice/dest/linked"), outside);
        upload.setRelativePath("linked/example.txt");
        upload.setCurrentChunkSize(6);
        assertThrows(CommonException.class, () -> controller.uploadPost(request, upload));
        assertFalse(Files.exists(outside.resolve("example.txt")));
    }

    @Test
    void shareRequiresExplicitUploadPermissionEvenIfRequestAndFolderHaveIt() {
        share.setOperationPermissionList(List.of(OperationPermission.DOWNLOAD));
        FileDocument folder = folder("shared-root", "alice-id", "/", "dest");
        folder.setOperationPermissionList(List.of(OperationPermission.UPLOAD));
        when(common.getFileDocumentById("shared-root", true)).thenReturn(folder);
        UploadApiParamDTO upload = requestUpload("abc");
        upload.grantOperationPermissions(List.of(OperationPermission.UPLOAD));
        assertDenied(() -> controller.uploadPost(request, upload));
        assertDenied(() -> controller.checkUpload(request, upload));
        assertDenied(() -> controller.merge(request, upload));
        verifyNoInteractions(multipart, files, userFiles);
    }

    @Test
    void ownerCanUploadOneFileWithoutAnIdentifierAndOverwriteIt() throws IOException {
        when(login.getUserId()).thenReturn("alice-id");
        when(login.getUsername()).thenReturn("alice");
        UploadApiParamDTO upload = requestUpload("abc");
        upload.setUserId("forged-id");
        upload.setIdentifier(null);
        upload.setCurrentChunkSize(3);
        upload.setTotalSize(3L);
        assertTrue(((UploadResponse) service.upload(upload).getData()).isUpload());
        assertEquals("alice-id", upload.getUserId());
        assertEquals("abc", Files.readString(root.resolve("alice/dest/example.txt")));
        upload.setFile(part("X"));
        upload.setCurrentChunkSize(1);
        upload.setTotalSize(1L);
        service.upload(upload);
        assertEquals("X", Files.readString(root.resolve("alice/dest/example.txt")));
        verifyNoInteractions(multipart);
    }

    private static UploadApiParamDTO requestUpload(String data) {
        UploadApiParamDTO upload = MultipartUploadTest.upload("6-example");
        upload.setCurrentChunkSize(data.length());
        upload.setFile(part(data));
        return upload;
    }

    private static MockMultipartFile part(String data) {
        return new MockMultipartFile("file", data.getBytes(StandardCharsets.UTF_8));
    }

    private static FileDocument folder(String id, String owner, String path, String name) {
        FileDocument folder = new FileDocument();
        folder.setId(id);
        folder.setUserId(owner);
        folder.setPath(path);
        folder.setName(name);
        folder.setIsFolder(true);
        return folder;
    }

    private static void assertDenied(Executable call) {
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), assertThrows(CommonException.class, call).getCode());
    }
}
