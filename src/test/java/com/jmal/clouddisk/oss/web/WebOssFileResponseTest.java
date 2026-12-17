package com.jmal.clouddisk.oss.web;

import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.oss.AbstractOssObject;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.util.FileResponsePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebOssFileResponseTest {
    private static final String MOUNT = "/owner/store";
    private static final String SAFE_HOST = "fixture-bucket.s3.us-east-1.amazonaws.com";
    private static final URI SIGNED_FIXTURE = URI.create("https://" + SAFE_HOST + "/fixture?test-signature=value");
    private final IOssService storage = mock(IOssService.class);
    private final IFileDAO files = mock(IFileDAO.class);
    private WebOssService service;

    @BeforeEach
    void setUp() {
        var common = new CommonFileService(null, null, null, null, null, null, null, null, null, null, null, null);
        service = new WebOssService(null, files, null, common, null, null, null, null, null);
    }

    @ParameterizedTest
    @CsvSource({"source.svg,alias.png,image/png", "source.png,alias.png,IMAGE/SVG+XML; charset=UTF-8",
            "source.XhTmL,alias.jpg,image/jpeg", "same.txt,same.txt,TEXT/HTML; charset=UTF-8",
            "source.xml,alias.txt,application/xml", "clip.ts,clip.ts,video/mp2t",
            "profile.mobileconfig,profile.mobileconfig,application/pkcs7-mime"})
    void objectKeyAndDeclarationsAreCheckedEvenWhenProxyPreferenceIsOff(String storedKey, String requestedKey, String metadata) throws Exception {
        when(storage.getProxyEnabled()).thenReturn(false);
        when(storage.getAbstractOssObject(requestedKey)).thenAnswer(i -> object(storedKey, metadata, "fixture"));
        when(storage.headObject(requestedKey)).thenReturn(new IOssService.ObjectHead(storedKey, 7L, metadata));
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            var response = download(requestedKey, "GET", null, null);
            assertProtected(response, 200, MediaType.APPLICATION_OCTET_STREAM_VALUE);
            assertEquals("fixture", response.getContentAsString());
            assertEquals(requestedKey, ContentDisposition.parse(response.getHeader(HttpHeaders.CONTENT_DISPOSITION)).getFilename());
            assertNull(response.getHeader(HttpHeaders.LOCATION));

            var head = download(requestedKey, "HEAD", null, "显式下载名.txt");
            assertProtected(head, 200, MediaType.APPLICATION_OCTET_STREAM_VALUE);
            assertEquals(0, head.getContentAsByteArray().length);
            assertEquals("7", head.getHeader(HttpHeaders.CONTENT_LENGTH));
            assertEquals("显式下载名.txt", ContentDisposition.parse(head.getHeader(HttpHeaders.CONTENT_DISPOSITION)).getFilename());
        }
        verify(storage, times(1)).getAbstractOssObject(requestedKey);
        verify(storage, times(1)).headObject(requestedKey);
        verify(storage, never()).presignBrowserAttachment(anyString(), anyString());
        verify(storage, never()).getPresignedObjectUrl(anyString(), anyInt(), anyBoolean());
    }

    @Test
    void xmlObjectIsServedAsProtectedPlainText() throws Exception {
        String xml = "<?xml version=\"1.0\"?><example>ok</example>";
        when(storage.getAbstractOssObject("report.XML"))
                .thenAnswer(i -> object("report.XML", "Application/XML; charset=UTF-8", xml));
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            var response = download("report.XML", "GET", null, null);
            assertProtected(response, 200, MediaType.TEXT_PLAIN_VALUE);
            assertEquals(xml, response.getContentAsString());
            assertNull(response.getHeader(HttpHeaders.CONTENT_DISPOSITION));
            assertNull(response.getHeader(HttpHeaders.LOCATION));
        }
    }

    @Test
    void usesActualRangeResponseMetadataAndPreservesSafeMediaRange() throws Exception {
        when(storage.getProxyEnabled()).thenReturn(false);
        when(storage.headObject("clip.mp4")).thenReturn(new IOssService.ObjectHead("clip.mp4", 7L, "video/mp4"));
        var safeRange = object("clip.mp4", "video/mp4", "xt");
        var unsafeRange = object("clip.mp4", "TEXT/XML; charset=UTF-8", "xt");
        when(storage.getAbstractOssObject("clip.mp4", 2L, 3L)).thenReturn(safeRange, unsafeRange);
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            var inline = download("clip.mp4", "GET", "bytes=2-3", null);
            assertProtected(inline, 206, "video/mp4");
            assertNull(inline.getHeader(HttpHeaders.CONTENT_DISPOSITION));
            assertEquals("xt", inline.getContentAsString());
            assertEquals("bytes 2-3/7", inline.getHeader(HttpHeaders.CONTENT_RANGE));
            var unsafe = download("clip.mp4", "GET", "bytes=2-3", "chosen.mp4");
            assertProtected(unsafe, 206, MediaType.APPLICATION_OCTET_STREAM_VALUE);
            assertEquals("xt", unsafe.getContentAsString());
            assertEquals("bytes 2-3/7", unsafe.getHeader(HttpHeaders.CONTENT_RANGE));
            assertEquals("chosen.mp4", ContentDisposition.parse(unsafe.getHeader(HttpHeaders.CONTENT_DISPOSITION)).getFilename());
        }
        verify(storage, times(2)).headObject("clip.mp4");
        verify(storage, never()).getAbstractOssObject("clip.mp4");
        verify(storage, never()).presignBrowserAttachment(anyString(), anyString());
    }

    @Test
    void invalidRangeUsesOnlyMetadata() throws Exception {
        when(storage.headObject("file.svg")).thenReturn(new IOssService.ObjectHead("file.svg", 7L, "image/svg+xml"));
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            var response = download("file.svg", "GET", "bytes=20-30", "file.svg");
            assertProtected(response, 416, MediaType.APPLICATION_OCTET_STREAM_VALUE);
            assertEquals("bytes */7", response.getHeader(HttpHeaders.CONTENT_RANGE));
            assertEquals(0, response.getContentAsByteArray().length);
        }
        verify(storage).headObject("file.svg");
        verify(storage, never()).getAbstractOssObject(anyString());
        verify(storage, never()).getAbstractOssObject(anyString(), anyLong(), anyLong());
        verify(storage, never()).presignBrowserAttachment(anyString(), anyString());
    }

    @Test
    void explicitGetOffloadsOnlyWhenSigningSucceededAndProxyIsOff() throws Exception {
        when(storage.getProxyEnabled()).thenReturn(false, true);
        when(storage.presignBrowserAttachment("file.svg", "file.svg")).thenReturn(SIGNED_FIXTURE);
        when(storage.getAbstractOssObject("file.svg")).thenAnswer(i -> object("file.svg", "image/svg+xml", "fixture"));
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            var redirect = download("file.svg", "GET", null, "file.svg");
            assertProtected(redirect, 307, MediaType.APPLICATION_OCTET_STREAM_VALUE);
            assertEquals(SIGNED_FIXTURE.toString(), redirect.getHeader(HttpHeaders.LOCATION));
            assertEquals("no-referrer", redirect.getHeader("Referrer-Policy"));
            assertEquals(0, redirect.getContentAsByteArray().length);
            verify(storage, never()).getAbstractOssObject(anyString());
            verify(storage, never()).headObject(anyString());

            var proxied = download("file.svg", "GET", null, "file.svg");
            assertProtected(proxied, 200, MediaType.APPLICATION_OCTET_STREAM_VALUE);
            assertEquals("fixture", proxied.getContentAsString());
            assertNull(proxied.getHeader(HttpHeaders.LOCATION));
        }
        verify(storage, times(1)).presignBrowserAttachment("file.svg", "file.svg");
        verify(storage, never()).getPresignedObjectUrl(anyString(), anyInt(), anyBoolean());
    }

    @ParameterizedTest
    @CsvSource({"Host,FIXTURE-BUCKET.S3.US-EAST-1.AMAZONAWS.COM.:8443", "X-Forwarded-Host,'cloud.example, fixture-bucket.s3.us-east-1.amazonaws.com'",
            "Forwarded,'for=192.0.2.42;host=\"fixture-bucket.s3.us-east-1.amazonaws.com:443\"'", "Host,invalid/authority"})
    void applicationHostOrInvalidAuthorityFallsBack(String header, String value) throws Exception {
        when(storage.getProxyEnabled()).thenReturn(false);
        when(storage.presignBrowserAttachment("file.svg", "file.svg")).thenReturn(SIGNED_FIXTURE);
        when(storage.getAbstractOssObject("file.svg")).thenAnswer(i -> object("file.svg", "image/svg+xml", "fixture"));
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            var request = request("file.svg", "GET", null, "file.svg");
            request.addHeader(header, value);
            assertProxiedAttachment(send("file.svg", request, "file.svg"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/relative?test=value", "http://example.test/file?test=value",
            "https://localhost/file?test=value", "https://user@example.test/file?test=value", "https://example.test/file?test=value#fragment"})
    void invalidSignedTargetFallsBack(String target) throws Exception {
        when(storage.getProxyEnabled()).thenReturn(false);
        when(storage.presignBrowserAttachment("file.svg", "file.svg")).thenReturn(URI.create(target));
        when(storage.getAbstractOssObject("file.svg")).thenAnswer(i -> object("file.svg", "image/svg+xml", "fixture"));
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            assertProxiedAttachment(download("file.svg", "GET", null, "file.svg"));
        }
    }

    @Test
    void signerFailureAndUnmarkedGetFallBack() throws Exception {
        when(storage.getProxyEnabled()).thenReturn(false);
        when(storage.presignBrowserAttachment("file.svg", "file.svg")).thenThrow(new IllegalStateException("signer unavailable"));
        when(storage.getAbstractOssObject("file.svg")).thenAnswer(i -> object("file.svg", "image/svg+xml", "fixture"));
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            assertProxiedAttachment(download("file.svg", "GET", null, "file.svg"));
            assertProxiedAttachment(send("file.svg", request("file.svg", "GET", null, null), "file.svg"));
        }
        verify(storage, times(1)).presignBrowserAttachment(anyString(), anyString());
    }

    private static void assertProxiedAttachment(MockHttpServletResponse response) throws Exception {
        assertProtected(response, 200, MediaType.APPLICATION_OCTET_STREAM_VALUE);
        assertNull(response.getHeader(HttpHeaders.LOCATION));
        assertEquals("fixture", response.getContentAsString());
    }

    @Test
    void ossOriginalThumbnailFallbackDoesNotExposeDocumentType() throws Exception {
        var object = object("original.svg", "image/svg+xml", "fixture");
        when(storage.getAbstractOssObject("original.svg")).thenReturn(object);
        try (var config = mockStatic(OssConfigService.class)) {
            config.when(() -> OssConfigService.getOssStorageService(MOUNT)).thenReturn(storage);
            var response = service.thumbnail(MOUNT, "owner/store/original.svg");
            assertEquals(200, response.getStatusCode().value());
            var headers = response.getHeaders();
            assertEquals(MediaType.APPLICATION_OCTET_STREAM, headers.getContentType());
            assertEquals("attachment", headers.getContentDisposition().getType());
            assertEquals("original.svg", headers.getContentDisposition().getFilename());
            assertEquals("sandbox allow-downloads", headers.getFirst("Content-Security-Policy"));
            assertEquals("nosniff", headers.getFirst("X-Content-Type-Options"));
            assertEquals("no-store", headers.getCacheControl());
            try (var body = response.getBody().getInputStream()) {
                assertEquals("fixture", new String(body.readAllBytes(), StandardCharsets.UTF_8));
            }
            verify(object).close();
        }
    }

    private MockHttpServletResponse download(String name, String method, String range, String explicitName) {
        return send(name, request(name, method, range, explicitName), explicitName);
    }

    private MockHttpServletRequest request(String name, String method, String range, String explicitName) {
        var request = new MockHttpServletRequest(method, "/api/file/owner/store/" + name);
        request.setAttribute(FileResponsePolicy.DECLARED_TYPE_ATTRIBUTE, MediaType.APPLICATION_OCTET_STREAM_VALUE);
        if (range != null) {
            request.addHeader(HttpHeaders.RANGE, range);
        }
        if (explicitName != null) {
            request.setParameter("o", "download");
        }
        return request;
    }

    private MockHttpServletResponse send(String name, MockHttpServletRequest request, String explicitName) {
        var response = new MockHttpServletResponse();
        service.download(MOUNT, Path.of("owner/store", name), request, response, explicitName);
        return response;
    }

    private static AbstractOssObject object(String key, String type, String body) throws Exception {
        var object = mock(AbstractOssObject.class);
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        when(object.getKey()).thenReturn(key);
        when(object.getContentType()).thenReturn(type);
        when(object.getContentLength()).thenReturn((long) bytes.length);
        when(object.getInputStream()).thenAnswer(i -> new ByteArrayInputStream(bytes));
        return object;
    }

    private static void assertProtected(MockHttpServletResponse response, int status, String type) {
        assertEquals(status, response.getStatus());
        assertEquals(type, response.getContentType());
        assertEquals("sandbox allow-downloads", response.getHeader("Content-Security-Policy"));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
    }
}
