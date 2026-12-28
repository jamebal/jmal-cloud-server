package com.jmal.clouddisk.office;

import cn.hutool.crypto.SecureUtil;
import cn.hutool.jwt.JWT;
import cn.hutool.jwt.signers.JWTSignerUtil;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.office.callbacks.CallbackHandler;
import com.jmal.clouddisk.office.callbacks.implementations.SaveCallback;
import com.jmal.clouddisk.office.model.OfficeConfigDTO;
import com.jmal.clouddisk.oss.web.WebOssCommonService;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.LogService;
import com.jmal.clouddisk.service.impl.MessageService;
import com.jmal.clouddisk.service.impl.ShareServiceImpl;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OfficeCallbackSecurityTest {

    private static final String SECRET = "onlyoffice-test-signing-key";
    private static final String BASE = "http://jmalcloud:8088/api";
    private static final String FILE_ID = "document-id";
    private static final String KEY = "1765000000000-" + SecureUtil.md5(FILE_ID + BASE);
    private static final Instant NOW = Instant.parse("2026-12-15T08:00:00Z");

    @TempDir Path root;
    private final OfficeConfigDTO settings = new OfficeConfigDTO();
    private final OfficeConfigService configs = mock(OfficeConfigService.class);
    private final CommonFileService files = mock(CommonFileService.class);
    private final IUserService users = mock(IUserService.class);
    private final UserLoginHolder login = mock(UserLoginHolder.class);
    private final ShareServiceImpl shares = mock(ShareServiceImpl.class);
    private final Clock clock = mock(Clock.class);
    private final AtomicInteger firstHop = new AtomicInteger();
    private final AtomicInteger downloads = new AtomicInteger();
    private HttpServer server;
    private OfficeController controller;
    private Path document;
    private String origin;
    private FileDocument stored;

    @BeforeEach
    void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/document", exchange -> {
            downloads.incrementAndGet();
            byte[] content = "edited document".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, content.length);
            try (var output = exchange.getResponseBody()) {
                output.write(content);
            }
        });
        server.createContext("/redirect", exchange -> {
            firstHop.incrementAndGet();
            exchange.getResponseHeaders().set("Location", origin + "/document");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/truncated", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write(1);
            exchange.close();
        });
        server.start();

        settings.setSecret(SECRET);
        settings.setDocumentServer(origin + "/onlyoffice");
        settings.setCallbackServer(BASE);
        when(configs.getOfficeConfigCache()).thenReturn(settings);
        when(clock.instant()).thenReturn(NOW);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(login.getUsername()).thenReturn("alice");
        when(login.getUserId()).thenReturn("alice-id");
        when(login.getAuthorities()).thenReturn(List.of("cloud:file:update"));
        when(users.getUserNameById("alice-id")).thenReturn("alice");

        stored = new FileDocument();
        stored.setId(FILE_ID);
        stored.setUserId("alice-id");
        stored.setPath("/");
        stored.setName("document.docx");
        when(files.getById(FILE_ID)).thenReturn(stored);

        document = Files.createDirectories(root.resolve("alice")).resolve("document.docx");
        Files.writeString(document, "original");
        var properties = new FileProperties();
        properties.setRootDir(root.toString());
        var save = new SaveCallback(properties, mock(MessageService.class), mock(LogService.class),
                mock(WebOssCommonService.class), mock(ApplicationEventPublisher.class));
        var documents = new OfficeDocuments(configs, files, users, login, shares, save, new CallbackHandler(), clock);
        controller = new OfficeController(documents, shares, configs);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void bearerAndWrappedPayloadUseOnlySignedFieldsAndCanSaveWithoutSession() throws Exception {
        authorizeEditor();
        String token = sign(Map.of("payload", saveClaims(origin + "/document"), "iat", NOW.getEpochSecond()));

        assertEquals("{\"error\":0}", controller.track(FILE_ID,
                Map.of("key", "unsigned-key", "status", 4, "url", origin + "/redirect"), "Bearer " + token));
        assertEquals("edited document", Files.readString(document));
        assertEquals(1, downloads.get());
        assertEquals(0, firstHop.get());
        assertEquals("{\"error\":0}", controller.track(FILE_ID, Map.of("token", token), null));
        assertEquals(1, downloads.get());
    }

    @Test
    void bodyTokenIsSufficientAndUnsignedFieldsCannotSupplyAuthorization() throws Exception {
        authorizeEditor();
        assertRejected(FILE_ID, Map.of("key", KEY, "status", 2, "url", origin + "/document"));
        assertRejected(FILE_ID, Map.of("token", sign(Map.of("payload", Map.of("key", KEY, "status", 2))),
                "url", origin + "/document"));
        assertRejected(FILE_ID, Map.of("token", sign(Map.of("key", KEY, "url", origin + "/document")), "status", 2));

        assertEquals("{\"error\":0}", controller.track(FILE_ID, Map.of("token", sign(saveClaims(origin + "/document"))), null));
        assertEquals("edited document", Files.readString(document));
    }

    @Test
    void rejectsBadSignatureOtherAlgorithmsAndInvalidTimes() throws Exception {
        authorizeEditor();
        Map<String, Object> claims = saveClaims(origin + "/document");
        assertRejected(FILE_ID, Map.of("token", OfficeConfigService.createOfficeToken(claims, "different-secret")));
        assertRejected(FILE_ID, Map.of("token", JWT.create().addPayloads(claims)
                .sign(JWTSignerUtil.hs384(SECRET.getBytes(StandardCharsets.UTF_8)))));
        for (String field : List.of("iat", "nbf", "exp")) {
            Map<String, Object> timed = new HashMap<>(claims);
            timed.put(field, field.equals("exp") ? NOW.getEpochSecond() : NOW.plusSeconds(60).getEpochSecond());
            assertRejected(FILE_ID, Map.of("token", sign(timed)));
        }
        assertRejected(FILE_ID, Map.of("token", sign(Map.of("payload", claims, "exp", "unparseable"))));
        settings.setSecret(null);
        assertRejected(FILE_ID, Map.of("token", sign(claims)));
        assertEquals(0, downloads.get());
    }

    @Test
    void rejectsUnboundKeysWrongFilesExpiredGrantsAndChangedPaths() throws Exception {
        Map<String, Object> body = Map.of("token", sign(saveClaims(origin + "/document")));
        assertRejected(FILE_ID, body);
        authorizeEditor();
        assertRejected("some-other-file", body);
        stored.setPath("/moved/");
        assertRejected(FILE_ID, body);
        stored.setPath("/");
        when(clock.instant()).thenReturn(NOW.plusSeconds(12 * 3600));
        assertRejected(FILE_ID, body);
        assertEquals(0, downloads.get());
    }

    @Test
    void replacingTheOriginalAfterSigningInvalidatesTheLocalSave() throws Exception {
        authorizeEditor();
        Files.delete(document);
        Files.writeString(document, "new revision");

        String token = sign(saveClaims(origin + "/document"));
        assertEquals("{\"error\":1}", controller.track(FILE_ID, Map.of("token", token), null));
        assertEquals("new revision", Files.readString(document));
        assertEquals(0, downloads.get());
    }

    @Test
    void rejectsOtherOriginsRedirectsAndTruncatedDownloadsWithoutOverwriting() throws Exception {
        authorizeEditor();
        for (String url : List.of(origin.replace("127.0.0.1", "localhost") + "/document",
                "http://127.0.0.1/document", origin.replace("http:", "https:") + "/document",
                "file:///tmp/document.docx", origin + "/redirect", origin + "/truncated")) {
            assertRejected(FILE_ID, Map.of("token", sign(saveClaims(url))));
        }
        assertEquals(1, firstHop.get());
        assertEquals(0, downloads.get());
        try (var entries = Files.list(document.getParent())) {
            assertEquals(1, entries.count());
        }
    }

    @Test
    void onlySignsEditorOrHistoryShapesAndPublicSignaturesAreViewOnly() throws Exception {
        assertThrows(CommonException.class, () -> controller.signature(saveClaims(origin + "/document"), new MockHttpServletRequest()));
        assertThrows(CommonException.class, () ->
                controller.signature(Map.of("payload", saveClaims(origin + "/document")), new MockHttpServletRequest()));
        assertThrows(CommonException.class, () ->
                controller.signaturePublic(saveClaims(origin + "/document"), "share-1", "none"));

        var publicConfig = editorConfig(BASE + "/public/s/preview/document.docx?fileId=" + FILE_ID + "&shareId=share-1");
        String signedView = controller.signaturePublic(publicConfig, "share-1", "none").getData();
        var editor = JWT.of(signedView).getPayload("editorConfig").toString();
        assertTrue(editor.contains("\"mode\":\"view\""));
        assertFalse(editor.contains("callbackUrl"));
        assertRejected(FILE_ID, Map.of("token", signedView));
        assertRejected(FILE_ID, Map.of("token", sign(saveClaims(origin + "/document"))));

        String history = controller.signature(Map.of("fileType", "docx", "key", KEY, "version", 1,
                "url", BASE + "/history/preview/file?id=history-1&fileId=" + FILE_ID), new MockHttpServletRequest()).getData();
        assertNotNull(JWT.of(history).getPayload("version"));
        assertRejected(FILE_ID, Map.of("token", history));
    }

    @Test
    void acceptsTheRecoveryKeyAndTheFieldsSentWhenReloadingTheEditor() throws Exception {
        String recoveryKey = "1765000000001-" + SecureUtil.md5(FILE_ID);
        var config = new HashMap<>(editorConfig(BASE + "/file/alice/document.docx?jmal-token=frontend-token&name=alice"));
        config.put("document", Map.of("key", recoveryKey, "url", BASE + "/file/alice/document.docx"));
        config.put("token", "prior config token");
        config.put("events", Map.of());
        config.put("type", "mobile");
        controller.signature(config, new MockHttpServletRequest());

        String signed = sign(Map.of("key", recoveryKey, "status", 2, "url", origin + "/document"));
        assertEquals("{\"error\":0}", controller.track(FILE_ID, Map.of("token", signed), null));
        assertEquals("edited document", Files.readString(document));
    }

    @Test
    void authenticatedReadOnlyUsersAndMismatchedEditorSourcesCannotGrantWrites() throws Exception {
        when(login.getAuthorities()).thenReturn(List.of("cloud:file:list"));
        String view = authorizeEditor();
        assertTrue(JWT.of(view).getPayload("editorConfig").toString().contains("\"mode\":\"view\""));
        assertRejected(FILE_ID, Map.of("token", sign(saveClaims(origin + "/document"))));

        when(login.getAuthorities()).thenReturn(List.of("cloud:file:update"));
        var mismatch = editorConfig(BASE + "/file/alice/different.docx?jmal-token=frontend-token&name=alice");
        String downgraded = controller.signature(mismatch, new MockHttpServletRequest()).getData();
        assertTrue(JWT.of(downgraded).getPayload("editorConfig").toString().contains("\"mode\":\"view\""));
        assertRejected(FILE_ID, Map.of("token", sign(saveClaims(origin + "/document"))));
    }

    private String authorizeEditor() {
        return controller.signature(editorConfig(BASE + "/file/alice/document.docx?jmal-token=frontend-token&name=alice"),
                new MockHttpServletRequest()).getData();
    }

    private static Map<String, Object> editorConfig(String source) {
        return Map.of("document", Map.of("fileType", "docx", "key", KEY, "title", "document.docx", "url", source),
                "editorConfig", Map.of("mode", "edit", "callbackUrl",
                        BASE + "/office/track?jmal-token=frontend-token&name=alice&fileId=" + FILE_ID));
    }

    private static Map<String, Object> saveClaims(String url) {
        return Map.of("key", KEY, "status", 2, "url", url);
    }

    private static String sign(Map<String, Object> claims) {
        return OfficeConfigService.createOfficeToken(claims, SECRET);
    }

    private void assertRejected(String fileId, Map<String, Object> body) throws IOException {
        assertEquals("{\"error\":1}", controller.track(fileId, body, null));
        assertEquals("original", Files.readString(document));
    }
}
