package com.jmal.clouddisk.oss.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jmal.clouddisk.acpect.PermissionAspect;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.config.WebConfig;
import com.jmal.clouddisk.dao.IAccessTokenDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.CommonExceptionHandler;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.AuthInterceptor;
import com.jmal.clouddisk.interceptor.DirectFileInterceptor;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import com.jmal.clouddisk.interceptor.PreFileInterceptor;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.oss.PartInfo;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.RoleService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.service.impl.UserServiceImpl;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.UploadPaths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(OssControllerAuthorizationTest.MvcConfig.class)
@MockitoBean(types = {OssConfigService.class, WebOssService.class, CommonUserService.class, IAccessTokenDAO.class,
        RoleService.class, FileInterceptor.class, ShareFileInterceptor.class, DirectFileInterceptor.class, PreFileInterceptor.class})
class OssControllerAuthorizationTest {

    private static final String OWNER = "presign-owner";
    private static final String OTHER = OWNER + "2";
    private static final String MOUNT = "对象 存储+";
    private static final String OWN_MOUNT = "/" + OWNER + "/" + MOUNT;
    private static final String OTHER_MOUNT = "/" + OTHER + "/" + MOUNT;
    private static final String KEY = "资料/文档 + 终稿.txt";
    private static final String OBJECT_PATH = OWN_MOUNT + "/" + KEY;
    private static final String ENCODED_RELATIVE_PATH = OWNER + "/对象%20存储+/%E8%B5%84%E6%96%99/文档%20%2B%20终稿.txt";
    private static final String UPLOAD = "cloud:file:upload";
    private static final String DOWNLOAD = "cloud:file:download";
    private static final String UPLOAD_ID = "test-upload-id";
    private static final String CONTENT_TYPE = "text/plain";
    private static final String SIGNED_URL = "https://storage.invalid/signed";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private WebApplicationContext applicationContext;

    @Autowired
    private OssController controller;

    @MockitoBean
    private UserServiceImpl users;

    private final IOssService storage = mock(IOssService.class);
    private MockMvc mvc;
    private MockedStatic<OssConfigService> storageLookup;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(applicationContext).build();
        registerMount(OWNER);
        registerMount(OTHER);
        when(users.getHashPasswordUserName(OWNER)).thenReturn("presign-test-password");
        when(users.getUserIdByUserName(OWNER)).thenReturn("presign-owner-id");
        storageLookup = mockStatic(OssConfigService.class);
    }

    @AfterEach
    void tearDown() {
        if (storageLookup != null) {
            storageLookup.close();
        }
        CaffeineUtil.removeOssDiameterPrefixCache(OWN_MOUNT);
        CaffeineUtil.removeOssDiameterPrefixCache(OTHER_MOUNT);
        CaffeineUtil.removeUserIdCache(OWNER);
        CaffeineUtil.removeAuthoritiesCache(OWNER);
    }

    @ParameterizedTest
    @EnumSource(Endpoint.class)
    void rejectsUnauthenticatedRequests(Endpoint endpoint) throws Exception {
        var request = endpoint.forObject(OBJECT_PATH).header(AuthInterceptor.NAME_HEADER, OWNER);
        expectCode(mvc.perform(request), ExceptionType.LOGIN_EXCEPTION);
        storageLookup.verifyNoInteractions();
    }

    @ParameterizedTest
    @EnumSource(Endpoint.class)
    void rejectsOtherUsersMountEvenWithTheRequiredPermission(Endpoint endpoint) throws Exception {
        var request = endpoint.forObject(OTHER_MOUNT + "/" + KEY).param("username", OTHER);
        expectCode(mvc.perform(asOwner(request, endpoint.permission)), ExceptionType.PERMISSION_DENIED);
        storageLookup.verifyNoInteractions();
    }

    @ParameterizedTest
    @EnumSource(Endpoint.class)
    void permissionAspectRejectsTheWrongPermissionEvenOnOwnMount(Endpoint endpoint) throws Exception {
        assertTrue(AopUtils.isAopProxy(controller));
        String wrongPermission = endpoint.permission.equals(DOWNLOAD) ? UPLOAD : DOWNLOAD;
        expectCode(mvc.perform(asOwner(endpoint.forObject(OBJECT_PATH), wrongPermission)), ExceptionType.PERMISSION_DENIED);
        storageLookup.verifyNoInteractions();
    }

    @ParameterizedTest
    @EnumSource(Endpoint.class)
    void allowsOwnObjectWithTheRequiredPermission(Endpoint endpoint) throws Exception {
        storageLookup.when(() -> OssConfigService.getOssStorageService(OWN_MOUNT)).thenReturn(storage);
        when(storage.getPresignedObjectUrl(KEY, 3600, false)).thenReturn(SIGNED_URL);
        when(storage.getPresignedPutUrl(KEY, CONTENT_TYPE, 3600)).thenReturn(SIGNED_URL);
        when(storage.initiateMultipartUpload(KEY)).thenReturn(UPLOAD_ID);
        when(storage.getPresignedUploadPartUrls(KEY, UPLOAD_ID, 2, 3600)).thenReturn(Map.of(1, SIGNED_URL));

        var result = mvc.perform(asOwner(endpoint.forObject(endpoint == Endpoint.GET ? OBJECT_PATH : ENCODED_RELATIVE_PATH),
                endpoint.permission));
        expectCode(result, ExceptionType.SYSTEM_SUCCESS);
        switch (endpoint) {
            case GET -> {
                result.andExpect(jsonPath("$.data").value(SIGNED_URL));
                verify(storage).getPresignedObjectUrl(KEY, 3600, false);
            }
            case PUT -> {
                result.andExpect(jsonPath("$.data").value(SIGNED_URL));
                verify(storage).getPresignedPutUrl(KEY, CONTENT_TYPE, 3600);
            }
            case INIT -> {
                result.andExpect(jsonPath("$.data").value(UPLOAD_ID));
                verify(storage).initiateMultipartUpload(KEY);
            }
            case PARTS -> {
                result.andExpect(jsonPath("$.data['1']").value(SIGNED_URL));
                verify(storage).getPresignedUploadPartUrls(KEY, UPLOAD_ID, 2, 3600);
            }
            case COMPLETE -> {
                PartInfo part = new PartInfo();
                part.setPartNumber(1);
                part.setEtag("part-etag");
                verify(storage).completeMultipartUploadWithParts(KEY, UPLOAD_ID, List.of(part), 42L);
            }
            case ABORT -> verify(storage).abortMultipartUpload(KEY, UPLOAD_ID);
        }
        storageLookup.verify(() -> OssConfigService.getOssStorageService(OWN_MOUNT));
        storageLookup.verifyNoMoreInteractions();
        verifyNoMoreInteractions(storage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", OWN_MOUNT, OWN_MOUNT + "/", OWN_MOUNT + "/%20", "/" + OBJECT_PATH,
            OWN_MOUNT + "//x", OWN_MOUNT + "/x/", OWN_MOUNT + "/./x", OWN_MOUNT + "/%2e%2e/x",
            OWN_MOUNT + "/x%2Fy", OWN_MOUNT + "/x\\y", OWN_MOUNT + "/x%5cy", OWN_MOUNT + "/x/%00/y",
            OWN_MOUNT + "/x%2520y", OWN_MOUNT + "/x%FFy"})
    void rejectsAmbiguousPathsAndEmptyKeysBeforeStorageLookup(String path) throws Exception {
        expectCode(mvc.perform(asOwner(Endpoint.GET.forObject(path), DOWNLOAD)), ExceptionType.PARAMETERS_VALUE);
        storageLookup.verifyNoInteractions();
    }

    @Test
    void rejectsMissingObjectNameInCompletionBodyBeforeStorageLookup() throws Exception {
        expectCode(mvc.perform(asOwner(Endpoint.COMPLETE.forObject(null), UPLOAD)), ExceptionType.PARAMETERS_VALUE);
        storageLookup.verifyNoInteractions();
    }

    @ParameterizedTest
    @ValueSource(strings = {"100%.txt", "100%25.txt"})
    void allowsUnambiguousLiteralPercentInOwnKey(String fileName) throws Exception {
        storageLookup.when(() -> OssConfigService.getOssStorageService(OWN_MOUNT)).thenReturn(storage);
        when(storage.getPresignedObjectUrl("100%.txt", 3600, false)).thenReturn(SIGNED_URL);

        var result = mvc.perform(asOwner(Endpoint.GET.forObject(OWN_MOUNT + "/" + fileName), DOWNLOAD));
        expectCode(result, ExceptionType.SYSTEM_SUCCESS);
        result.andExpect(jsonPath("$.data").value(SIGNED_URL));
        verify(storage).getPresignedObjectUrl("100%.txt", 3600, false);
    }

    @Test
    void sharedGuardRejectsMissingIdentityWithoutMvcInterceptors() {
        OssController target = AopTestUtils.getTargetObject(controller);
        CommonException error = assertThrows(CommonException.class, () -> target.getDownloadUrl(OBJECT_PATH));
        assertEquals(ExceptionType.LOGIN_EXCEPTION.getCode(), error.getCode());
        storageLookup.verifyNoInteractions();
    }

    @Test
    void rejectsOversizedOrTooDeepObjectPathsBeforeStorageLookup() throws Exception {
        // Segment > 255 UTF-8 bytes
        String overSegment = OWN_MOUNT + "/" + "a".repeat(UploadPaths.MAX_SEGMENT_BYTES + 1);
        expectCode(mvc.perform(asOwner(Endpoint.INIT.forObject(overSegment), UPLOAD)), ExceptionType.PARAMETERS_VALUE);

        // Multi-byte UTF-8 segment > 255 bytes (86 * 3 = 258 bytes)
        String overUtf8Segment = OWN_MOUNT + "/" + "测".repeat(86);
        expectCode(mvc.perform(asOwner(Endpoint.INIT.forObject(overUtf8Segment), UPLOAD)), ExceptionType.PARAMETERS_VALUE);

        // Depth > 32 segments
        String overDepth = OWN_MOUNT + "/" + String.join("/", java.util.Collections.nCopies(UploadPaths.MAX_PATH_DEPTH + 1, "d"));
        expectCode(mvc.perform(asOwner(Endpoint.INIT.forObject(overDepth), UPLOAD)), ExceptionType.PARAMETERS_VALUE);

        // realityObjectName > 1024 UTF-8 bytes (5 * 210 + 4 slashes = 1054 bytes)
        String overTotalLength = OWN_MOUNT + "/" + String.join("/", java.util.Collections.nCopies(5, "x".repeat(210)));
        expectCode(mvc.perform(asOwner(Endpoint.INIT.forObject(overTotalLength), UPLOAD)), ExceptionType.PARAMETERS_VALUE);

        // Huge raw path (10KB)
        String hugePath = OWN_MOUNT + "/" + "a".repeat(10 * 1024);
        expectCode(mvc.perform(asOwner(Endpoint.INIT.forObject(hugePath), UPLOAD)), ExceptionType.PARAMETERS_VALUE);

        storageLookup.verifyNoInteractions();
    }

    @Test
    void allowsBoundaryValidObjectPathLengthAndDepth() throws Exception {
        String depth32Key = String.join("/", java.util.Collections.nCopies(UploadPaths.MAX_PATH_DEPTH, "d"));
        storageLookup.when(() -> OssConfigService.getOssStorageService(OWN_MOUNT)).thenReturn(storage);
        when(storage.initiateMultipartUpload(depth32Key)).thenReturn(UPLOAD_ID);

        var result = mvc.perform(asOwner(Endpoint.INIT.forObject(OWN_MOUNT + "/" + depth32Key), UPLOAD));
        expectCode(result, ExceptionType.SYSTEM_SUCCESS);
        verify(storage).initiateMultipartUpload(depth32Key);
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, OssController.MAX_MULTIPART_PARTS + 1, Integer.MAX_VALUE})
    void rejectsInvalidTotalPartsForMultipartPresignUrls(int totalParts) throws Exception {
        storageLookup.when(() -> OssConfigService.getOssStorageService(OWN_MOUNT)).thenReturn(storage);
        var req = request(HttpMethod.GET, "/api/oss/presign/upload/multipart/presign-urls")
                .accept(MediaType.APPLICATION_JSON)
                .param("objectName", OBJECT_PATH)
                .param("uploadId", UPLOAD_ID)
                .param("totalParts", String.valueOf(totalParts));

        expectCode(mvc.perform(asOwner(req, UPLOAD)), ExceptionType.PARAMETERS_VALUE);
        verifyNoMoreInteractions(storage);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, OssController.MAX_MULTIPART_PARTS})
    void allowsBoundaryValidTotalPartsForMultipartPresignUrls(int totalParts) throws Exception {
        storageLookup.when(() -> OssConfigService.getOssStorageService(OWN_MOUNT)).thenReturn(storage);
        when(storage.getPresignedUploadPartUrls(KEY, UPLOAD_ID, totalParts, 3600)).thenReturn(Map.of(1, SIGNED_URL));
        var req = request(HttpMethod.GET, "/api/oss/presign/upload/multipart/presign-urls")
                .accept(MediaType.APPLICATION_JSON)
                .param("objectName", OBJECT_PATH)
                .param("uploadId", UPLOAD_ID)
                .param("totalParts", String.valueOf(totalParts));

        expectCode(mvc.perform(asOwner(req, UPLOAD)), ExceptionType.SYSTEM_SUCCESS);
        verify(storage).getPresignedUploadPartUrls(KEY, UPLOAD_ID, totalParts, 3600);
    }

    private static void registerMount(String username) {
        BucketInfo bucket = new BucketInfo();
        bucket.setUsername(username);
        bucket.setFolderName(MOUNT);
        CaffeineUtil.setOssDiameterPrefixCache(bucket.getWebPathPrefix(), bucket);
    }

    private static MockHttpServletRequestBuilder asOwner(MockHttpServletRequestBuilder request, String permission) {
        CaffeineUtil.setAuthoritiesCache(OWNER, List.of(permission));
        return request.header(AuthInterceptor.NAME_HEADER, OWNER)
                .header(AuthInterceptor.JMAL_TOKEN, AuthInterceptor.generateJmalToken("presign-test-password", OWNER));
    }

    private static void expectCode(ResultActions result, ExceptionType code) throws Exception {
        result.andExpect(status().isOk()).andExpect(jsonPath("$.code").value(code.getCode()));
    }

    private enum Endpoint {
        GET(HttpMethod.GET, "/download", DOWNLOAD),
        PUT(HttpMethod.GET, "/upload", UPLOAD),
        INIT(HttpMethod.POST, "/upload/multipart/init", UPLOAD),
        PARTS(HttpMethod.GET, "/upload/multipart/presign-urls", UPLOAD),
        COMPLETE(HttpMethod.POST, "/upload/multipart/complete", UPLOAD),
        ABORT(HttpMethod.POST, "/upload/multipart/abort", UPLOAD);

        private final HttpMethod method;
        private final String path;
        private final String permission;

        Endpoint(HttpMethod method, String path, String permission) {
            this.method = method;
            this.path = path;
            this.permission = permission;
        }

        MockHttpServletRequestBuilder forObject(String objectName) {
            var request = request(method, "/api/oss/presign" + path).accept(MediaType.APPLICATION_JSON);
            if (this == COMPLETE) {
                var body = JSON.createObjectNode();
                if (objectName != null) {
                    body.put("objectName", objectName);
                }
                body.put("uploadId", UPLOAD_ID).put("fileTotalSize", 42);
                body.putArray("parts").addObject().put("partNumber", 1).put("etag", "part-etag");
                return request.contentType(MediaType.APPLICATION_JSON).content(body.toString());
            }
            request.param("objectName", objectName);
            return switch (this) {
                case PUT -> request.param("contentType", CONTENT_TYPE);
                case PARTS -> request.param("uploadId", UPLOAD_ID).param("totalParts", "2");
                case ABORT -> request.param("uploadId", UPLOAD_ID);
                default -> request;
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @ImportAutoConfiguration(AopAutoConfiguration.class)
    @Import({WebConfig.class, FileProperties.class, CommonExceptionHandler.class, OssController.class,
            AuthInterceptor.class, UserLoginHolder.class, PermissionAspect.class})
    static class MvcConfig { }
}
