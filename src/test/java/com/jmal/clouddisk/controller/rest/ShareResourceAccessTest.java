package com.jmal.clouddisk.controller.rest;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.controller.FileViewController;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.exception.CommonExceptionHandler;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.dto.FileBaseDTO;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.FileServiceImpl;
import com.jmal.clouddisk.service.impl.ShareServiceImpl;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.ShortSignedIdUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ShareResourceAccessTest {

    private static final String OWNER = "owner-id";
    private static final String READER = "reader-id";
    private static final String SHARE_ID = "507f1f77bcf86cd799439011";
    private static final String SHARE_LINK = "shared-link";

    private final IFileService files = mock(IFileService.class);
    private final IFileDAO fileDAO = mock(IFileDAO.class);
    private final IShareDAO shareDAO = mock(IShareDAO.class);
    private final CommonFileService commonFiles = mock(CommonFileService.class);
    private final CommonUserService users = mock(CommonUserService.class);
    private final UserLoginHolder login = mock(UserLoginHolder.class);
    private final WebOssService oss = mock(WebOssService.class);
    private final ShareServiceImpl service = new ShareServiceImpl(files, shareDAO, fileDAO, commonFiles,
            null, users, oss, login, null);

    private MockMvc mvc;
    private ShareDO share;
    private FileDocument root;
    private FileDocument child;
    private FileDocument folder;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ShareController(service, files, commonFiles, null, oss, login),
                        new FileViewController(files, service))
                .setControllerAdvice(new CommonExceptionHandler())
                .defaultRequest(get("/").accept(MediaType.APPLICATION_JSON))
                .build();
        root = file("root", OWNER, "/source/", "photos", true);
        folder = file("child-folder", OWNER, "/source/photos/", "trips", true);
        child = file("child", OWNER, "/source/photos/trips/", "notes.txt", false);
        share = new ShareDO();
        share.setId(SHARE_ID);
        share.setShortId(SHARE_LINK);
        share.setUserId(OWNER);
        share.setFileId(root.getId());
        share.setIsFolder(true);
        share.setOperationPermissionList(List.of(OperationPermission.DOWNLOAD));
        when(shareDAO.findById(SHARE_ID)).thenReturn(share);
        when(shareDAO.findByShortId(SHARE_LINK)).thenReturn(share);
        when(shareDAO.findByFileId(root.getId())).thenReturn(share);
        when(users.getUserInfoById(OWNER)).thenReturn(new ConsumerDO());
        when(users.getUserNameById(OWNER)).thenReturn("owner");
    }

    @Test
    void publicShareAllowsRootAndNestedTargetsAcrossReadEndpoints() throws Exception {
        when(files.getById(child.getId(), true)).thenReturn(Optional.of(child));
        when(files.getStreamById(child.getId())).thenReturn(out -> out.write('A'));
        when(files.openAuthorizedDirectory(any(), eq(folder))).thenReturn(ResultUtil.success());

        mvc.perform(get("/public/file_info").param("shareId", SHARE_LINK).param("fileId", root.getId()))
                .andExpect(jsonPath("$.data.id").value(root.getId()));
        mvc.perform(get("/public/s/preview/text").param("shareId", SHARE_ID).param("fileId", child.getId())
                        .param("content", "true")).andExpect(jsonPath("$.data.id").value(child.getId()));
        var stream = mvc.perform(get("/public/s/preview/text/stream").param("shareId", SHARE_ID)
                .param("fileId", child.getId()).accept(MediaType.TEXT_PLAIN)).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(stream)).andExpect(content().string("A"));
        mvc.perform(get("/public/access-share/open").param("share", SHARE_LINK).param("fileId", folder.getId()))
                .andExpect(jsonPath("$.code").value(0));
        verify(files).openAuthorizedDirectory(argThat(upload -> OWNER.equals(upload.getUserId())
                && "owner".equals(upload.getUsername())), eq(folder));
    }

    @Test
    void ossTextPreviewUsesTheAuthorizedObjectPath() throws Exception {
        String bucketPath = "/owner/fixture-share-store";
        CaffeineUtil.setOssDiameterPrefixCache(bucketPath, new BucketInfo());
        try {
            root.setPath("/fixture-share-store/");
            String fileId = "owner/fixture-share-store/photos/旅行.txt";
            file(fileId, OWNER, "/fixture-share-store/photos/", "旅行.txt", false);
            when(oss.readToText(bucketPath, Path.of(fileId), true)).thenReturn(Optional.empty());

            mvc.perform(get("/public/s/preview/text").param("shareId", SHARE_LINK).param("fileId", fileId)
                            .param("content", "true")).andExpect(jsonPath("$.code").value(0));
            verify(oss).readToText(bucketPath, Path.of(fileId), true);
            verifyNoInteractions(files);
        } finally {
            CaffeineUtil.removeOssDiameterPrefixCache(bucketPath);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"other-owner", "similar-prefix", "outside", "invalid-path", "missing", "mount-alias"})
    void unauthorizedTargetsNeverReachReadOrArchiveServices(String scenario) throws Exception {
        switch (scenario) {
            case "other-owner" -> file("outside-id", "different-owner", "/source/photos/trips/", "notes.txt", true);
            case "similar-prefix" -> file("outside-id", OWNER, "/source/photos-private/", "notes.txt", true);
            case "outside" -> file("outside-id", OWNER, "/source/", "private", true);
            case "invalid-path" -> file("outside-id", OWNER, "/source/photos/../", "private", true);
            case "mount-alias" -> file("outside-id", OWNER, "/source/photos/", "mount", true).setMountFileId("other-root");
        }
        var denied = jsonPath("$.code").value(ExceptionType.PERMISSION_DENIED.getCode());

        mvc.perform(get("/public/file_info").param("shareId", SHARE_ID).param("fileId", "outside-id"))
                .andExpect(denied);
        mvc.perform(get("/public/s/preview/text").param("shareId", SHARE_ID).param("fileId", "outside-id"))
                .andExpect(denied);
        mvc.perform(get("/public/s/preview/text/stream").param("shareId", SHARE_ID).param("fileId", "outside-id"))
                .andExpect(denied).andExpect(request().asyncNotStarted());
        mvc.perform(get("/public/access-share/open").param("share", SHARE_LINK).param("fileId", "outside-id"))
                .andExpect(denied);
        mvc.perform(get("/public/s/packageDownload").param("shareId", SHARE_ID)
                        .param("fileIds", child.getId(), "outside-id"))
                .andExpect(denied).andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION));
        mvc.perform(get("/public/s/packageDownload/file.zip").param("shareId", SHARE_ID).param("fileId", "outside-id"))
                .andExpect(denied);
        mvc.perform(get("/api/public/s/download/file.txt").param("shareId", SHARE_ID)
                        .param("fileId", "outside-id").param("shareToken", "none"))
                .andExpect(denied);
        verifyNoInteractions(files, oss);
    }

    @Test
    void authorizedArchiveReceivesOnlyValidatedDocumentsAndLegacySingleLinkStillWorks() throws Exception {
        mvc.perform(get("/public/s/packageDownload").param("shareId", SHARE_LINK)
                        .param("fileIds", root.getId() + "," + child.getId()))
                .andExpect(status().isOk());
        verify(files).publicPackageDownload(any(), any(), eq(List.of(root, child)));

        mvc.perform(get("/public/s/packageDownload/file.zip").param("fileId", folder.getId()))
                .andExpect(status().isOk());
        verify(files).publicPackageDownload(any(), any(), eq(List.of(folder)));

        FileDocument stale = file("stale", OWNER, "/outside/", "unrelated", true);
        mvc.perform(get("/public/s/packageDownload/file.zip").param("fileId", stale.getId()))
                .andExpect(jsonPath("$.code").value(ExceptionType.PERMISSION_DENIED.getCode()));
        verifyNoMoreInteractions(files);
    }

    @Test
    void sharedArchivesAndDirectDownloadsRequireTheDownloadOperation() throws Exception {
        share.setOperationPermissionList(List.of(OperationPermission.PUT));
        mvc.perform(get("/public/s/packageDownload").param("shareId", SHARE_LINK).param("fileIds", child.getId()))
                .andExpect(jsonPath("$.code").value(ExceptionType.PERMISSION_DENIED.getCode()))
                .andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION));
        mvc.perform(get("/public/s/packageDownload/file.zip").param("fileId", child.getId()))
                .andExpect(jsonPath("$.code").value(ExceptionType.PERMISSION_DENIED.getCode()));
        mvc.perform(get("/api/public/s/download/notes.txt").param("shareId", SHARE_LINK)
                        .param("fileId", child.getId()).param("shareToken", ""))
                .andExpect(jsonPath("$.code").value(ExceptionType.PERMISSION_DENIED.getCode()));
        verifyNoInteractions(files, oss);
    }

    @Test
    void archiveContainsValidatedFilesAndMissingSelectedFilesPreventZipOutput(@TempDir Path storage) throws Exception {
        FileProperties properties = new FileProperties();
        properties.setRootDir(storage.toString());
        FileServiceImpl archiveService = new FileServiceImpl(fileDAO, null, null, shareDAO, users, login, null,
                properties, commonFiles, null, null, null, oss, null, null, null, null, null, null, null);
        MockMvc archiveMvc = MockMvcBuilders.standaloneSetup(new ShareController(service, archiveService, commonFiles,
                        null, oss, login)).setControllerAdvice(new CommonExceptionHandler())
                .defaultRequest(get("/").accept(MediaType.APPLICATION_JSON)).build();
        Path directory = Files.createDirectories(storage.resolve("owner/source/photos/trips"));
        Files.writeString(directory.resolve("notes.txt"), "shared file");

        byte[] body = archiveMvc.perform(get("/public/s/packageDownload").param("shareId", SHARE_ID)
                        .param("fileIds", child.getId())).andExpect(header().exists(HttpHeaders.CONTENT_DISPOSITION))
                .andReturn().getResponse().getContentAsByteArray();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(body))) {
            assertEquals("notes.txt", zip.getNextEntry().getName());
            assertEquals("shared file", new String(zip.readAllBytes(), StandardCharsets.UTF_8));
        }

        FileDocument absent = file("absent", OWNER, child.getPath(), "absent.txt", false);
        archiveMvc.perform(get("/public/s/packageDownload").param("shareId", SHARE_ID)
                        .param("fileIds", child.getId(), absent.getId()))
                .andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION))
                .andExpect(jsonPath("$.code").value(ExceptionType.FILE_NOT_FIND.getCode()));
        verifyNoInteractions(fileDAO);
    }

    @Test
    void privateShareKeepsItsCodeChallengeAndAcceptsValidTokens() throws Exception {
        share.setIsPrivacy(true);
        share.setExtractionCode("abcd");
        mvc.perform(get("/public/file_info").param("shareId", SHARE_LINK).param("fileId", child.getId()))
                .andExpect(jsonPath("$.data.id").value(SHARE_ID))
                .andExpect(jsonPath("$.data.extractionCode").doesNotExist())
                .andExpect(jsonPath("$.data.fileId").doesNotExist());
        assertEquals("abcd", share.getExtractionCode());
        String token = ShortSignedIdUtil.generateToken(SHARE_ID, "abcd");

        mvc.perform(get("/public/file_info").param("shareId", SHARE_LINK).param("fileId", child.getId())
                        .header(Constants.SHARE_TOKEN, token))
                .andExpect(jsonPath("$.data.id").value(child.getId()));
        mvc.perform(get("/public/s/packageDownload/file.zip").param("fileId", folder.getId())
                        .param(Constants.SHARE_TOKEN, token)).andExpect(status().isOk());
        verify(files).publicPackageDownload(any(), any(), eq(List.of(folder)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"expired", "deleted-root", "changed-owner", "missing-owner", "deleted-share"})
    void inactiveShareCannotReturnContent(String scenario) throws Exception {
        switch (scenario) {
            case "expired" -> share.setExpireDate(LocalDateTime.now().minusDays(1));
            case "deleted-root" -> when(commonFiles.getById(root.getId())).thenReturn(null);
            case "changed-owner" -> root.setUserId("different-owner");
            case "missing-owner" -> when(users.getUserInfoById(OWNER)).thenReturn(null);
            case "deleted-share" -> when(shareDAO.findById(SHARE_ID)).thenReturn(null);
        }
        mvc.perform(get("/public/file_info").param("shareId", SHARE_ID).param("fileId", child.getId()))
                .andExpect(jsonPath("$.data").doesNotExist());
        verifyNoInteractions(files, oss);
    }

    @Test
    void subShareUsesActualRootTypeAndFileTargetsCannotBeOpenedAsDirectories() throws Exception {
        share.setFatherShareId("parent-share");
        root.setIsFolder(false);
        mvc.perform(get("/public/access-share").param("share", SHARE_LINK))
                .andExpect(jsonPath("$.data[0].id").value(root.getId()));
        mvc.perform(get("/public/file_info").param("shareId", SHARE_ID).param("fileId", child.getId()))
                .andExpect(jsonPath("$.code").value(ExceptionType.PERMISSION_DENIED.getCode()));
        mvc.perform(get("/public/access-share/open").param("share", SHARE_LINK).param("fileId", root.getId()))
                .andExpect(jsonPath("$.code").value(ExceptionType.DIR_NOT_FIND.getCode()));
        verifyNoInteractions(files);
    }

    @Test
    void singleFileShareReturnsMetadataWithoutChangingTheRootExtractionCode() throws Exception {
        root.setIsFolder(false);
        root.setExtractionCode("abcd");
        share.setIsFolder(false);
        share.setIsPrivacy(true);
        share.setExtractionCode("abcd");
        String token = ShortSignedIdUtil.generateToken(SHARE_ID, "abcd");

        mvc.perform(get("/public/access-share").param("share", SHARE_LINK).header(Constants.SHARE_TOKEN, token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].id").value(root.getId()))
                .andExpect(jsonPath("$.data[0].name").value(root.getName()))
                .andExpect(jsonPath("$.data[0].extractionCode").doesNotExist());
        assertEquals("abcd", root.getExtractionCode());
    }

    @Test
    void viewControllerForwardsAnAuthorizedSubShareTargetUsingItsOwnToken() throws Exception {
        share.setFatherShareId("parent-share");
        share.setIsPrivacy(true);
        share.setExtractionCode("abcd");
        root.setShareId("parent-share");
        String token = ShortSignedIdUtil.generateToken(SHARE_ID, "abcd");
        when(files.viewFile(root.getId(), root.getId(), token, "preview")).thenReturn("forward:/preview-target");

        mvc.perform(get("/api/public/s/preview/file.txt").param("shareId", SHARE_LINK)
                        .param("fileId", root.getId()).param("shareToken", token))
                .andExpect(forwardedUrl("/preview-target"));
    }

    @Test
    void mountedBreadcrumbAndParentUseTheOwnersPathsAndIgnoreClientIdentity() throws Exception {
        mount();
        when(fileDAO.findByUserIdAndPathAndName(OWNER, "/source/photos/", "trips")).thenReturn(folder);

        mvc.perform(get("/mount/folder/id").param("otherFileId", child.getId()).param("fileUsername", "other-owner")
                        .param("path", "/mnt/photos/trips")).andExpect(jsonPath("$.data").value(folder.getId()));
        mvc.perform(get("/mount/folder/id").param("otherFileId", child.getId()).param("path", "/mnt/photos"))
                .andExpect(jsonPath("$.data").value(root.getId()));
        mvc.perform(get("/mount/file_info").param("fileId", child.getId()).param("fileUserId", "other-owner"))
                .andExpect(jsonPath("$.data.folder").value(folder.getId()))
                .andExpect(jsonPath("$.data.path").value("/mnt/photos/trips/"));
        mvc.perform(get("/mount/file_info").param("fileId", root.getId()))
                .andExpect(jsonPath("$.data.folder").value(root.getId()))
                .andExpect(jsonPath("$.data.path").value("/mnt/photos/"));
        verify(fileDAO, never()).findByUserIdAndPathAndName(eq("other-owner"), any(), any());
        verify(fileDAO, never()).findByUserIdAndPathAndName(OWNER, "/", "source");
    }

    @Test
    void mountedPrivateFolderRequiresTheTokenForTheActualShare() throws Exception {
        mount();
        share.setIsPrivacy(true);
        share.setExtractionCode("abcd");
        when(fileDAO.findByUserIdAndPathAndName(OWNER, "/source/photos/", "trips")).thenReturn(folder);
        mvc.perform(get("/mount/folder/id").param("otherFileId", child.getId()).param("path", "/mnt/photos/trips"))
                .andExpect(jsonPath("$.data").value(""));
        mvc.perform(get("/mount/file_info").param("fileId", child.getId()))
                .andExpect(jsonPath("$.code").value(ExceptionType.WARNING.getCode()));
        verify(fileDAO, never()).findMountFilePath(any(), any());

        String token = ShortSignedIdUtil.generateToken(SHARE_ID, "abcd");
        mvc.perform(get("/mount/folder/id").param("otherFileId", child.getId()).param("path", "/mnt/photos/trips")
                        .header(Constants.SHARE_TOKEN, token))
                .andExpect(jsonPath("$.data").value(folder.getId()));
        mvc.perform(get("/mount/file_info").param("fileId", child.getId()).header(Constants.SHARE_TOKEN, token))
                .andExpect(jsonPath("$.data.folder").value(folder.getId()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/mnt", "/mnt/photos-private", "/unrelated/photos", "/mnt/photos/../private",
            "/mnt/photos/./trips"})
    void mountedBreadcrumbCannotEscapeTheActualMount(String path) throws Exception {
        mount();
        mvc.perform(get("/mount/folder/id").param("otherFileId", child.getId()).param("path", path))
                .andExpect(jsonPath("$.data").value(""));
        verify(fileDAO, never()).findByUserIdAndPathAndName(any(), any(), any());
    }

    @Test
    void staleShareMetadataAndOtherUsersMountsCannotResolveFolders() throws Exception {
        mount();
        FileDocument outside = file("outside", OWNER, "/source/photos-private/", "private", true);
        mvc.perform(get("/mount/folder/id").param("otherFileId", outside.getId()).param("path", "/mnt/photos"))
                .andExpect(jsonPath("$.data").value(""));
        when(login.getUserId()).thenReturn("different-reader");
        mvc.perform(get("/mount/folder/id").param("otherFileId", child.getId()).param("path", "/mnt/photos"))
                .andExpect(jsonPath("$.data").value(""));
        mvc.perform(get("/mount/file_info").param("fileId", child.getId()))
                .andExpect(jsonPath("$.code").value(ExceptionType.WARNING.getCode()));
        verify(fileDAO, never()).findByUserIdAndPathAndName(any(), any(), any());
    }

    @Test
    void expiredMountCannotReturnFolderIdsOrParents() throws Exception {
        mount();
        share.setExpireDate(LocalDateTime.now().minusDays(1));
        mvc.perform(get("/mount/folder/id").param("otherFileId", child.getId()).param("path", "/mnt/photos"))
                .andExpect(jsonPath("$.data").value(""));
        mvc.perform(get("/mount/file_info").param("fileId", child.getId()))
                .andExpect(jsonPath("$.code").value(ExceptionType.WARNING.getCode()));
        verify(fileDAO, never()).findMountFilePath(any(), any());
        verify(fileDAO, never()).findByUserIdAndPathAndName(any(), any(), any());
    }

    @Test
    void privateMountCreationUsesTheCurrentUserAndRequiresShareProof() throws Exception {
        when(login.getUserId()).thenReturn(READER);
        share.setIsPrivacy(true);
        share.setExtractionCode("abcd");
        String request = """
                {"shareId":"%s","userId":"forged-user","fileId":"%s"}
                """.formatted(SHARE_ID, Constants.REGION_DEFAULT);
        mvc.perform(put("/share/mount-folder").contentType("application/json").content(request))
                .andExpect(jsonPath("$.code").value(ExceptionType.PERMISSION_DENIED.getCode()));
        verify(fileDAO, never()).upsertMountFile(any());

        mvc.perform(put("/share/mount-folder").contentType("application/json").content(request)
                        .header(Constants.SHARE_TOKEN, ShortSignedIdUtil.generateToken(SHARE_ID, "abcd")))
                .andExpect(jsonPath("$.code").value(0));
        verify(fileDAO).upsertMountFile(argThat(file -> READER.equals(file.getUserId())
                && root.getId().equals(file.getMountFileId())));
    }

    private void mount() {
        when(login.getUserId()).thenReturn(READER);
        when(fileDAO.findMountFileBaseDTOByUserId(READER)).thenReturn(List.of(new FileBaseDTO(root)));
        when(fileDAO.findMountFilePath(root.getId(), READER)).thenReturn("/mnt/");
    }

    private FileDocument file(String id, String owner, String path, String name, boolean isFolder) {
        FileDocument file = new FileDocument();
        file.setId(id);
        file.setUserId(owner);
        file.setPath(path);
        file.setName(name);
        file.setIsFolder(isFolder);
        file.setShareId(SHARE_ID);
        when(commonFiles.getById(id)).thenReturn(file);
        return file;
    }
}
