package com.jmal.clouddisk.controller.rest;

import com.jmal.clouddisk.acpect.PermissionAspect;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IAccessTokenDAO;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.AuthInterceptor;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.dto.FileBaseDTO;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.RoleService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.service.impl.UserServiceImpl;
import com.jmal.clouddisk.service.impl.VideoAccessService;
import com.jmal.clouddisk.util.ShortSignedIdUtil;
import com.jmal.clouddisk.util.TimeUntils;
import jakarta.servlet.http.Cookie;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class VideoControllerAuthorizationTest {

    private static final String OWNER = "hlsOwner";
    private static final String OWNER_ID = "hls-owner-id";
    private static final String READER = "hlsReader";
    private static final String READER_ID = "hls-reader-id";
    private static final String RESTRICTED = "hlsRestricted";
    private static final String VIDEO = "clip";
    private static final String PRIVATE_ROUTE = "/api/video/hls/{username}/{asset}";
    private static final String PUBLIC_ROUTE = "/api/public/video/hls/{shareId}/{token}/{username}/{asset}";
    private static final String PLAYBACK = "hls playback content";

    @TempDir
    private Path storage;

    private final CommonFileService files = mock(CommonFileService.class);
    private final IFileDAO fileDAO = mock(IFileDAO.class);
    private final IShareService shares = mock(IShareService.class);
    private final UserServiceImpl users = mock(UserServiceImpl.class);
    private final RoleService roles = mock(RoleService.class);
    private final FileProperties properties = new FileProperties();
    private MockMvc mvc;
    private FileDocument video;

    @BeforeEach
    void setUp() {
        properties.setRootDir(storage.toString());
        var login = new UserLoginHolder();
        var access = new VideoAccessService(files, fileDAO, users, shares, login);
        var proxyFactory = new AspectJProxyFactory(new VideoController(properties, access));
        proxyFactory.addAspect(new PermissionAspect(login, mock(CommonUserService.class)));
        VideoController controller = proxyFactory.getProxy();
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addMappedInterceptors(new String[]{"/api/video/hls/**"}, new AuthInterceptor(mock(IAccessTokenDAO.class), users, roles))
                .setCustomHandlerMapping(() -> {
                    var mapping = new RequestMappingHandlerMapping();
                    mapping.setPathPrefixes(Map.of("/api", type -> true));
                    return mapping;
                }).build();
        registerUser(OWNER, OWNER_ID, "cloud:file:list");
        registerUser(READER, READER_ID, "cloud:file:list");
        registerUser(RESTRICTED, "hls-restricted-id", "cloud:file:download");
        video = file(VIDEO, OWNER_ID, "/shared/deep/", "clip.mp4", false);
    }

    @ParameterizedTest
    @ValueSource(strings = {".m3u8", ".vtt", "-vtt.jpg", "-000.ts"})
    void everyPrivateAssetRequiresLoginPreviewPermissionAndFileAccess(String suffix) throws Exception {
        String asset = VIDEO + suffix;
        writeAsset(OWNER, VIDEO, suffix);

        // Names in the request alone do not authenticate a user.
        mvc.perform(get(PRIVATE_ROUTE, OWNER, asset).header(AuthInterceptor.NAME_HEADER, OWNER))
                .andExpect(jsonPath("$.code").value(ExceptionType.LOGIN_EXCEPTION.getCode()));
        verifyNoInteractions(files);

        FileDocument restricted = file("own", "hls-restricted-id", "/", "own.mp4", false);
        writeAsset(RESTRICTED, restricted.getId(), suffix);
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, RESTRICTED, restricted.getId() + suffix), RESTRICTED)), 403);
        verifyNoInteractions(files);

        allowed(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, asset), OWNER)));
        // The exact same URL must not return the owner's cached content to another login.
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, asset), READER).param("userId", OWNER_ID)), 403);
        writeAsset(READER, VIDEO, suffix);
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, READER, asset), READER)), 403);
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, READER, asset), OWNER)), 403);
    }

    @ParameterizedTest
    @ValueSource(strings = {".m3u8", ".vtt", "-vtt.jpg", "-000.ts"})
    void everyPublicAssetRequiresAValidTokenBoundToTheVideoAndShareOwner(String suffix) throws Exception {
        ShareDO share = share("clip-share", video, true);
        String token = token(share);
        writeAsset(OWNER, VIDEO, suffix);
        allowed(mvc.perform(get(PUBLIC_ROUTE, share.getShortId(), token, OWNER, VIDEO + suffix)));

        ShareDO other = share("other-share", file("other", OWNER_ID, video.getPath(), "other.mp4", false), true);
        writeAsset(OWNER, "other", suffix);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), token, OWNER, "other" + suffix)), 403);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), token(other), OWNER, VIDEO + suffix)), 403);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "invalid-token", OWNER, VIDEO + suffix)), 403);

        writeAsset(READER, VIDEO, suffix);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), token, READER, VIDEO + suffix)), 403);
        share.setUserId(READER_ID);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), token, OWNER, VIDEO + suffix)), 403);
        share.setUserId(OWNER_ID);
        share.setExpireDate(LocalDateTime.now(TimeUntils.ZONE_ID).minusMinutes(1));
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), token, OWNER, VIDEO + suffix)), 403);
        when(shares.getShare(share.getId())).thenReturn(null);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), token, OWNER, VIDEO + suffix)), 403);
    }

    @Test
    void openFolderShareAllowsNestedVideosButNotSiblingPrefixesOrOtherOwners() throws Exception {
        FileDocument folder = file("folder", OWNER_ID, "/", "shared", true);
        ShareDO share = share("folder-share", folder, false);
        writeAsset(OWNER, VIDEO, ".m3u8");
        allowed(mvc.perform(get(PUBLIC_ROUTE, share.getShortId(), "no-code", OWNER, VIDEO + ".m3u8")));

        video.setPath("/shared-private/deep/");
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", OWNER, VIDEO + ".m3u8")), 403);
        video.setPath("/shared/../private/");
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", OWNER, VIDEO + ".m3u8")), 403);
        video.setPath("/shared/deep/");
        video.setUserId(READER_ID);
        writeAsset(READER, VIDEO, ".m3u8");
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", READER, VIDEO + ".m3u8")), 403);
        video.setUserId(OWNER_ID);
        folder.setUserId(READER_ID);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", OWNER, VIDEO + ".m3u8")), 403);
        when(files.getFileDocumentById(folder.getId(), true)).thenReturn(null);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", OWNER, VIDEO + ".m3u8")), 403);
    }

    @Test
    void inheritedShareRequiresAnActiveParentAndRemainsWithinIt() throws Exception {
        ShareDO parent = share("parent", file("folder", OWNER_ID, "/", "shared", true), true);
        ShareDO child = share("child", video, true);
        child.setFatherShareId(parent.getId());
        writeAsset(OWNER, VIDEO, "-000.ts");
        String token = token(child);
        allowed(mvc.perform(get(PUBLIC_ROUTE, child.getId(), token, OWNER, VIDEO + "-000.ts")));

        video.setPath("/different/");
        denied(mvc.perform(get(PUBLIC_ROUTE, child.getId(), token, OWNER, VIDEO + "-000.ts")), 403);
        video.setPath("/shared/deep/");
        parent.setExpireDate(LocalDateTime.now(TimeUntils.ZONE_ID).minusMinutes(1));
        denied(mvc.perform(get(PUBLIC_ROUTE, child.getId(), token, OWNER, VIDEO + "-000.ts")), 403);
        parent.setExpireDate(null);
        child.setIsPrivacy(false);
        denied(mvc.perform(get(PUBLIC_ROUTE, child.getId(), "no-code", OWNER, VIDEO + "-000.ts")), 403);
    }

    @Test
    void mountGrantIsScopedAndPrivateMountRequiresProofOfCode() throws Exception {
        FileDocument folder = file("folder", OWNER_ID, "/", "shared", true);
        ShareDO share = share("mount-share", folder, false);
        when(fileDAO.findMountFileBaseDTOByUserId(READER_ID)).thenReturn(List.of(new FileBaseDTO(folder)));
        when(shares.getShareByFileId(folder.getId())).thenReturn(share);
        String asset = VIDEO + ".m3u8";
        writeAsset(OWNER, VIDEO, ".m3u8");
        allowed(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, asset), READER)));

        share.setIsPrivacy(true);
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, asset), READER)), 403);
        allowed(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, asset), READER).header(Constants.SHARE_TOKEN, token(share))));

        video.setPath("/outside/");
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, asset), READER).header(Constants.SHARE_TOKEN, token(share))), 403);
        video.setPath("/shared/deep/");
        when(shares.getShareByFileId(folder.getId())).thenReturn(null);
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, asset), READER).header(Constants.SHARE_TOKEN, token(share))), 403);
    }

    @Test
    void explicitlyPublicFileDoesNotBypassPrivateRoutePermissionOrPublicShareScope() throws Exception {
        video.setIsPublic(true);
        writeAsset(OWNER, VIDEO, ".m3u8");
        allowed(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, VIDEO + ".m3u8"), READER)));
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, VIDEO + ".m3u8"), RESTRICTED)), 403);

        ShareDO share = share("unrelated-share", file("other", OWNER_ID, "/", "other.mp4", false), false);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", OWNER, VIDEO + ".m3u8")), 403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"index", "+1", "1.0", "2147483648", "00000000000", "１"})
    void invalidSegmentNumbersAreRejectedOnBothRoutes(String index) throws Exception {
        ShareDO share = share("clip-share", video, false);
        String suffix = "-" + index + ".ts";
        writeAsset(OWNER, VIDEO, suffix);
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, VIDEO + suffix), OWNER)), 400);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", OWNER, VIDEO + suffix)), 400);
        verifyNoInteractions(files);
    }

    @Test
    void validPaddedAndLargerSegmentNumbersKeepRangeSupport() throws Exception {
        writeAsset(OWNER, VIDEO, "-007.ts");
        writeAsset(OWNER, VIDEO, "-1000.ts");
        allowed(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, VIDEO + "-007.ts"), OWNER)));
        mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, VIDEO + "-1000.ts"), OWNER).header(HttpHeaders.RANGE, "bytes=0-2"))
                .andExpect(status().isPartialContent()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().string("hls"));
    }

    @Test
    void missingMetadataAndSymlinkedCacheAssetsDoNotServeBytes() throws Exception {
        Path own = writeAsset(OWNER, VIDEO, ".m3u8");
        ShareDO share = share("clip-share", video, false);
        Path other = writeAsset(READER, VIDEO, ".m3u8");
        Files.delete(own);
        Files.createSymbolicLink(own, other);
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, VIDEO + ".m3u8"), OWNER)), 404);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", OWNER, VIDEO + ".m3u8")), 404);

        Files.delete(own);
        Files.delete(own.getParent());
        Files.createSymbolicLink(own.getParent(), other.getParent());
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, VIDEO + ".m3u8"), OWNER)), 404);
        Files.delete(own.getParent());

        writeAsset(OWNER, VIDEO, ".m3u8");
        when(files.getFileDocumentById(VIDEO, true)).thenReturn(null);
        denied(mvc.perform(asUser(get(PRIVATE_ROUTE, OWNER, VIDEO + ".m3u8"), OWNER)), 404);
        denied(mvc.perform(get(PUBLIC_ROUTE, share.getId(), "no-code", OWNER, VIDEO + ".m3u8")), 404);
    }

    private void registerUser(String username, String userId, String permission) {
        when(users.getHashPasswordUserName(username)).thenReturn(password(username));
        when(users.getUserIdByUserName(username)).thenReturn(userId);
        when(users.getUserNameById(userId)).thenReturn(username);
        when(roles.getAuthorities(username)).thenReturn(List.of(permission));
    }

    private static MockHttpServletRequestBuilder asUser(MockHttpServletRequestBuilder request, String username) {
        return request.cookie(new Cookie(IUserService.USERNAME, username),
                new Cookie(AuthInterceptor.JMAL_TOKEN, AuthInterceptor.generateJmalToken(password(username), username)));
    }

    private static String password(String user) {
        return "test-key-" + user;
    }

    private FileDocument file(String id, String owner, String path, String name, boolean folder) {
        FileDocument file = new FileDocument();
        file.setId(id);
        file.setUserId(owner);
        file.setPath(path);
        file.setName(name);
        file.setIsFolder(folder);
        when(files.getFileDocumentById(id, true)).thenReturn(file);
        return file;
    }

    private ShareDO share(String shortId, FileDocument root, boolean isPrivate) {
        ShareDO share = new ShareDO();
        share.setId(new ObjectId().toHexString());
        share.setShortId(shortId);
        share.setUserId(root.getUserId());
        share.setFileId(root.getId());
        share.setIsFolder(root.getIsFolder());
        share.setIsPrivacy(isPrivate);
        share.setExtractionCode("abcd");
        when(shares.getShare(share.getId())).thenReturn(share);
        when(shares.getShare(shortId)).thenReturn(share);
        return share;
    }

    private static String token(ShareDO share) {
        return ShortSignedIdUtil.generateToken(share.getId(), share.getExtractionCode());
    }

    private Path writeAsset(String owner, String fileId, String suffix) throws Exception {
        Path cacheDir = storage.resolve(properties.getChunkFileDir()).resolve(owner)
                .resolve(properties.getVideoTranscodeCache()).resolve(fileId);
        Files.createDirectories(cacheDir);
        return Files.writeString(cacheDir.resolve(fileId + suffix), PLAYBACK);
    }

    private static void allowed(ResultActions result) throws Exception {
        result.andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().string(PLAYBACK));
    }

    private static void denied(ResultActions result, int statusCode) throws Exception {
        result.andExpect(status().is(statusCode)).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().string(""));
    }
}
