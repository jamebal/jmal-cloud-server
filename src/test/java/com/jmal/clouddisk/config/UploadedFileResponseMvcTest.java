package com.jmal.clouddisk.config;

import com.jmal.clouddisk.controller.FileViewController;
import com.jmal.clouddisk.controller.rest.ShareController;
import com.jmal.clouddisk.dao.IWebsiteSettingDAO;
import com.jmal.clouddisk.interceptor.AuthInterceptor;
import com.jmal.clouddisk.interceptor.DirectFileInterceptor;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import com.jmal.clouddisk.interceptor.PreFileInterceptor;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.DirectLinkService;
import com.jmal.clouddisk.service.impl.FileServiceImpl;
import com.jmal.clouddisk.service.impl.RoleService;
import com.jmal.clouddisk.service.impl.SettingService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.FileResponsePolicy;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringJUnitWebConfig(UploadedFileResponseMvcTest.MvcConfig.class)
@MockitoBean(types = {AuthInterceptor.class, FileServiceImpl.class, IShareService.class, IUserService.class,
        DirectLinkService.class, UserLoginHolder.class, WebOssService.class})
class UploadedFileResponseMvcTest {
    private static final String BASE = "/api/file/test-owner/";
    private static final String FIXTURE = "fixture bytes\n";
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jG1sAAAAASUVORK5CYII=");
    private static final String SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"1\" height=\"1\"><rect width=\"1\" height=\"1\"/></svg>";

    @TempDir static Path tempDir;
    @Autowired WebApplicationContext context;
    @Autowired FileProperties fileProperties;
    @Autowired FileServiceImpl files;
    @Autowired CommonFileService common;
    @Autowired IUserService users;
    @Autowired IShareService shares;
    @Autowired DirectLinkService direct;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        Files.createDirectories(tempDir.resolve("test-owner"));
        Files.createDirectories(tempDir.resolve("frontend"));
        Files.writeString(tempDir.resolve("frontend/index.html"), FIXTURE);
    }

    @ParameterizedTest
    @CsvSource({"document.HtMl,text/plain", "document.xhtml,application/xhtml+xml", "image.SvG,image/png",
            "document.XSL,application/xml", "document.XSLT,application/xslt+xml", "unknown.foo,application/unknown",
            "plain.txt,TeXT/HTmL; charset=UTF-8", "image.png,Image/SvG+Xml; charset=UTF-8", "image.png,invalid"})
    void activeOrUnknownUploadIsAnOctetStreamAttachmentForGetHeadAndRange(String name, String declaration) throws Exception {
        fixture(name, declaration);
        protectedResponse(mvc.perform(get(BASE + name))).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM)).andExpect(content().string(FIXTURE))
                .andExpect(result -> assertDownload(name, result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
        protectedResponse(mvc.perform(head(BASE + name).param("o", "download")))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(content().string("")).andExpect(header().string(HttpHeaders.CONTENT_LENGTH, "14"))
                .andExpect(result -> assertDownload(name, result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
        protectedResponse(mvc.perform(get(BASE + name).param("o", "download").header(HttpHeaders.RANGE, "bytes=1-3")))
                .andExpect(status().isPartialContent()).andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes 1-3/14")).andExpect(content().string("ixt"))
                .andExpect(result -> assertDownload(name, result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
    }

    @Test
    void noOldValidatorCanResurrectAnUnsafeRepresentation() throws Exception {
        fixture("old.html", "text/html");
        for (String tag : new String[]{"\"old-etag\"", "*"}) {
            protectedResponse(mvc.perform(get(BASE + "old.html")
                    .header(HttpHeaders.IF_NONE_MATCH, tag)
                    .header(HttpHeaders.IF_MODIFIED_SINCE, "Sat, 12 Dec 2099 00:00:00 GMT")))
                    .andExpect(status().isOk()).andExpect(content().string(FIXTURE))
                    .andExpect(header().doesNotExist(HttpHeaders.ETAG)).andExpect(header().doesNotExist(HttpHeaders.LAST_MODIFIED));
        }
        protectedResponse(mvc.perform(get(BASE + "old.html").header(HttpHeaders.RANGE, "bytes=1-3,5-7")))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM));
        protectedResponse(mvc.perform(get(BASE + "old.html").header(HttpHeaders.RANGE, "bytes=1-3")
                        .header(HttpHeaders.IF_RANGE, "\"old-etag\"")))
                .andExpect(status().isOk()).andExpect(content().string(FIXTURE));
    }

    @ParameterizedTest
    @CsvSource({"photo.PNG,image/png,image/png", "sound.mp3,audio/mpeg,audio/mpeg", "clip.mp4,video/mp4,video/mp4",
            "document.pdf,application/pdf,application/pdf", "notes.txt,text/plain,text/plain",
            "document.XML,application/xml; charset=UTF-8,text/plain", "script.js,application/javascript,text/plain",
            ".env,text/plan;charset=utf-8,text/plain"})
    void knownSafeUploadRemainsInlineAndSeekable(String name, String declaration, String mime) throws Exception {
        fixture(name, declaration);
        protectedResponse(mvc.perform(get(BASE + name))).andExpect(status().isOk())
                .andExpect(content().contentType(mime)).andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION));
        protectedResponse(mvc.perform(get(BASE + name).header(HttpHeaders.RANGE, "bytes=2-4")))
                .andExpect(status().isPartialContent()).andExpect(content().contentType(mime)).andExpect(content().string("xtu"));
        protectedResponse(mvc.perform(get(BASE + name).param("o", "download")))
                .andExpect(status().isOk()).andExpect(content().contentType(mime))
                .andExpect(result -> assertDownload(name, result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
    }

    @Test
    void safeLocalMultiRangeKeepsTheSpringMultipartResponse() throws Exception {
        fixture("clip.mp4", "video/mp4");
        protectedResponse(mvc.perform(get(BASE + "clip.mp4").header(HttpHeaders.RANGE, "bytes=1-3,5-7")))
                .andExpect(status().isPartialContent())
                .andExpect(content().contentTypeCompatibleWith(MediaType.parseMediaType("multipart/byteranges")))
                .andExpect(content().string(containsString("Content-Type: video/mp4")));
    }

    @Test
    void nonAsciiDownloadNameIsPreserved() throws Exception {
        fixture("文档 名.txt", "text/plain");
        protectedResponse(mvc.perform(get("/api/file/test-owner/{name}", "文档 名.txt").param("o", "download")))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.TEXT_PLAIN))
                .andExpect(result -> assertDownload("文档 名.txt", result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/pre-file/file-id/alias.png", "/api/share-file/file-id/alias.png", "/api/direct-file/mark/alias.png"})
    void actualForwardTargetDeterminesContentType(String outerUrl) throws Exception {
        FileDocument file = fixture("actual.SVG", "image/png");
        doReturn(file).when(common).getById("file-id");
        when(direct.getFileIdByMark("mark")).thenReturn("file-id");
        when(users.getUserNameById(file.getUserId())).thenReturn("test-owner");
        // The mock servlet records a forward instead of executing it; dispatch to the recorded target through MVC.
        var original = mvc.perform(get(outerUrl)).andExpect(forwardedUrl(BASE + "actual.SVG")).andReturn();
        var forwarded = get(original.getResponse().getForwardedUrl()).with(req -> {
            req.setDispatcherType(DispatcherType.FORWARD);
            for (String attr : new String[]{"requestId", "internalToken"}) {
                req.setAttribute(attr, original.getRequest().getAttribute(attr));
            }
            return req;
        });
        protectedResponse(mvc.perform(forwarded)).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(result -> assertDownload("actual.SVG", result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
    }

    @ParameterizedTest
    @CsvSource({"actual.XSL,application/octet-stream", "actual.XML,text/plain"})
    void publicViewControllersForwardToTheProtectedHandler(String name, String mime) throws Exception {
        FileDocument file = fixture(name, "application/xml");
        String target = BASE + name;
        ShareAccess access = new ShareAccess(new ShareDO(), file);
        when(shares.authorizeShare("test-token", "share-id")).thenReturn(access);
        when(shares.requireSharedFile(access, "file-id")).thenReturn(file);
        when(files.viewFile("file-id", "file-id", "test-token", "preview")).thenReturn("forward:" + target);
        when(files.publicViewFile("test-path", "owner-id")).thenReturn("forward:" + target);
        var share = mvc.perform(get("/api/public/s/preview/alias.png").param("fileId", "file-id")
                        .param("shareId", "share-id").param("shareToken", "test-token"))
                .andExpect(forwardedUrl(target)).andReturn();
        var relative = mvc.perform(get("/api/public/view").param("relativePath", "test-path").param("userId", "owner-id"))
                .andExpect(forwardedUrl(target)).andReturn();
        for (var view : new MvcResult[]{share, relative}) {
            var response = protectedResponse(mvc.perform(get(view.getResponse().getForwardedUrl()).with(req -> {
                req.setDispatcherType(DispatcherType.FORWARD);
                req.setAttribute(ShareFileInterceptor.AUTHORIZED_SHARE_FILE,
                        view.getRequest().getAttribute(ShareFileInterceptor.AUTHORIZED_SHARE_FILE));
                return req;
            }))).andExpect(status().isOk()).andExpect(content().contentType(mime)).andExpect(content().string(FIXTURE));
            if (MediaType.TEXT_PLAIN_VALUE.equals(mime)) {
                response.andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION));
            } else {
                response.andExpect(result -> assertDownload(name, result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
            }
        }
    }

    @Test
    void publicThumbnailOriginalFallbackIsProtectedButGeneratedMediaCoverStaysInline() throws Exception {
        FileDocument original = fixture("original.svg", "image/png");
        original.setInputStream(new ByteArrayInputStream(FIXTURE.getBytes(StandardCharsets.UTF_8)));
        when(files.thumbnail("file-id", false)).thenReturn(Optional.of(original));
        when(files.getImageInputStreamResourceEntity(any())).thenAnswer(invocation -> common
                .getImageInputStreamResourceEntity(invocation.getArgument(0)));
        protectedResponse(mvc.perform(get("/api/public/s/view/thumbnail/alias.png").param("id", "file-id").param("showCover", "false")))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(result -> assertDownload("original.svg", result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));

        FileDocument cover = fixture("music.mp3", "audio/mpeg");
        cover.setInputStream(FileResponsePolicy.generatedImageStream(new ByteArrayInputStream(PNG)));
        doReturn(cover).when(common).getById("file-id");
        when(files.coverOfMedia("file-id", "test-owner")).thenReturn(Optional.of(cover));
        protectedResponse(mvc.perform(get("/api/public/s/view/cover").param("id", "file-id").param("name", "test-owner")))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.IMAGE_PNG)).andExpect(content().bytes(PNG))
                .andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION));
    }

    @Test
    void interceptorThumbnailFallbackDoesNotContinueIntoSpringResourceRendering() throws Exception {
        FileDocument original = fixture("original.svg", "image/svg+xml");
        when(files.getFileDocumentByPathAndName("/", original.getName(), "test-owner", false)).thenReturn(original);
        protectedResponse(mvc.perform(get(BASE + original.getName()).param("o", "thumbnail")))
                .andExpect(status().isOk()).andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(content().string(FIXTURE));
    }

    @Test
    void uploadedRootLogoIsReadableAnonymously() throws Exception {
        String url = uploadLogo("logo.PNG", MediaType.IMAGE_PNG_VALUE, PNG);

        protectedResponse(mvc.perform(get(url)).andExpect(status().isOk()))
                .andExpect(content().contentType(MediaType.IMAGE_PNG)).andExpect(content().bytes(PNG))
                .andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION));
        protectedResponse(mvc.perform(head(url).param("o", "preview"))).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG)).andExpect(content().string(""));
    }

    @Test
    void uploadedRootSvgLogoIsDisplayedAnonymouslyWithRestrictedCsp() throws Exception {
        String url = uploadLogo("logo.SVG", "image/svg+xml", SVG.getBytes(StandardCharsets.UTF_8));

        mvc.perform(get(url)).andExpect(status().isOk()).andExpect(content().contentType("image/svg+xml"))
                .andExpect(content().string(SVG)).andExpect(header().doesNotExist(HttpHeaders.CONTENT_DISPOSITION))
                .andExpect(header().string("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src data:"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        mvc.perform(head(url)).andExpect(status().isOk()).andExpect(content().contentType("image/svg+xml"))
                .andExpect(content().string(""));
        protectedResponse(mvc.perform(get(url).param("o", "download"))).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(result -> assertDownload(url.substring("/api/file/".length()),
                        result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
    }

    @Test
    void anonymousLogoReadIsLimitedToRootImages() throws Exception {
        String name = "logo-1790000000001.svg";
        FileDocument nested = fixture(name, "image/svg+xml");
        nested.setIsPublic(false);
        Files.writeString(tempDir.resolve("logo-private.svg"), SVG);
        Files.writeString(tempDir.resolve("logo-1790000000001.txt"), FIXTURE);
        Path legacy = Files.createDirectories(tempDir.resolve("frontend/api/files"));
        Files.writeString(legacy.resolve(name), SVG);

        for (String denied : new String[]{BASE + name, "/api/file/logo-private.svg",
                "/api/file/logo-1790000000001.txt", "/api/files/" + name}) {
            mvc.perform(get(denied)).andExpect(status().isForbidden()).andExpect(content().string(""));
        }

        nested.setIsPublic(true);
        protectedResponse(mvc.perform(get(BASE + name))).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(result -> assertDownload(name, result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
    }

    @Test
    void rootLogoReadUsesValidatedLocalFile() throws Exception {
        String url = uploadLogo("logo.svg", "image/svg+xml", SVG.getBytes(StandardCharsets.UTF_8));
        String name = url.substring("/api/file/".length());
        mvc.perform(get(URI.create(BASE + "%2e%2e/" + name))).andExpect(status().isBadRequest())
                .andExpect(content().string(""));
        mvc.perform(post(url)).andExpect(status().isForbidden());
        mvc.perform(get(url).param("o", "webp")).andExpect(status().isForbidden());

        Path target = Files.writeString(tempDir.resolve("test-owner/linked-logo.svg"), SVG);
        String link = "logo-1790000000002.svg";
        Files.createSymbolicLink(tempDir.resolve(link), target);
        mvc.perform(get("/api/file/" + link)).andExpect(status().isNotFound()).andExpect(content().string(""));
    }

    private String uploadLogo(String filename, String contentType, byte[] bytes) {
        SettingService settings = new SettingService(fileProperties, mock(IWebsiteSettingDAO.class),
                null, null, null, null, null, null, null, null, null);
        return "/api/file/" + settings.uploadLogo(new MockMultipartFile("file", filename, contentType, bytes)).getData();
    }

    @Test
    void uploadAuthenticationAndFrontendAssetsAreUnchanged() throws Exception {
        fixture("private.html", "text/html").setIsPublic(false);
        mvc.perform(get(BASE + "private.html")).andExpect(status().isForbidden()).andExpect(content().string(""));
        mvc.perform(get("/index.html")).andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(header().doesNotExist("Content-Security-Policy")).andExpect(content().string(FIXTURE));
        mvc.perform(get("/api/files/test-owner/private.html")).andExpect(status().isForbidden());
    }

    @Test
    void legacyFilesMappingDoesNotBecomeAnotherUploadRoot() throws Exception {
        fixture("upload.svg", "image/svg+xml");
        mvc.perform(get("/api/files/test-owner/upload.svg")).andExpect(status().isNotFound());
        Path legacy = Files.createDirectories(tempDir.resolve("frontend/api/files/test-owner"));
        Files.writeString(legacy.resolve("asset.xsl"), FIXTURE);
        fixture("asset.xsl", "application/xml");
        protectedResponse(mvc.perform(get("/api/files/test-owner/asset.xsl"))).andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(result -> assertDownload("asset.xsl", result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION)));
    }

    private FileDocument fixture(String name, String type) throws Exception {
        Files.writeString(tempDir.resolve("test-owner").resolve(name), FIXTURE);
        FileDocument file = new FileDocument();
        file.setId("file-id");
        file.setUserId("owner-id");
        file.setPath("/");
        file.setName(name);
        file.setContentType(type);
        file.setIsPublic(true);
        file.setEtag("\"old-etag\"");
        when(files.getFileDocumentByPathAndName(eq("/"), eq(name), eq("test-owner"), eq(true))).thenReturn(file);
        return file;
    }

    private static ResultActions protectedResponse(ResultActions response) throws Exception {
        return response.andExpect(header().string("Content-Security-Policy", "sandbox allow-downloads"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    }

    private static void assertDownload(String name, String disposition) {
        ContentDisposition value = ContentDisposition.parse(disposition);
        assertEquals("attachment", value.getType());
        assertEquals(name, value.getFilename());
    }

    @Configuration
    @EnableWebMvc
    @Import({WebConfig.class, FileInterceptor.class, PreFileInterceptor.class, DirectFileInterceptor.class,
            ShareFileInterceptor.class, ShareController.class, FileViewController.class})
    static class MvcConfig {
        @Bean FileProperties fileProperties() {
            FileProperties props = new FileProperties();
            props.setRootDir(tempDir.toString());
            props.setFrontendResourcePath(tempDir.resolve("frontend").toString() + "/");
            return props;
        }
        @Bean CommonFileService commonFileService() {
            return spy(new CommonFileService(null, null, null, null, null, null, null, null, null, null, null, null));
        }
        @Bean RoleService roleService() {
            return mock(RoleService.class);
        }
    }
}
