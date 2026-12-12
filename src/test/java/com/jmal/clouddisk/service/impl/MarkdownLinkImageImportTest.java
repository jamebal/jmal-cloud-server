package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.controller.rest.MarkDownController;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.UploadImageDTO;
import com.jmal.clouddisk.model.UploadImageResult;
import com.jmal.clouddisk.model.rbac.UserLoginContext;
import com.jmal.clouddisk.util.TimeUntils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;

import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MarkdownLinkImageImportTest {
    private static final String URL = "https://image.test/../../bad%2Fname.svg";
    private static final String IMAGE_ID = "downloaded-image-id";
    private static final String FILE_PATTERN = "[a-f0-9-]{36}\\.webp";
    private final MarkdownLinkImageDownloader downloader = mock(MarkdownLinkImageDownloader.class);
    private final CommonUserFileService storage = mock(CommonUserFileService.class);
    private final CommonFileService files = mock(CommonFileService.class);
    private final IFileDAO dao = mock(IFileDAO.class);
    private final UserLoginHolder login = new UserLoginHolder();
    @TempDir Path root;
    private MarkdownServiceImpl service;
    private Path directory;

    @BeforeEach
    void setUp() {
        FileProperties properties = new FileProperties();
        properties.setRootDir(root.toString());
        directory = Path.of("Image", "Document", TimeUntils.getFileTimeStrOfMonth());
        service = new MarkdownServiceImpl(null, properties, null, null, null, files, storage, null,
                null, null, login, null, dao, downloader);
    }

    @AfterEach
    void clearLogin() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void endpointIgnoresBodyAndHeadersAndPreservesSuccessContract() throws Exception {
        var controller = new MarkDownController(service, null, files, null, null, login, null);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        byte[] png = png(3, true);
        when(downloader.download(URL)).thenReturn(new MarkdownLinkImageDownloader.Download(URL, png));
        successfulFileStorage();
        mvc.perform(post("/upload-markdown-link-image")
                        .requestAttr("user", alice())
                        .header("username", "bob").header("userId", "bob-id")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .content("""
                                {"url":"%s","username":"victim","userId":"victim-id","fileId":"victim-file",
                                 "relativePath":"../../victim","filename":"unsafe.svg","files":"not a multipart file"}
                                """.formatted(URL)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.originalURL").value(URL))
                .andExpect(jsonPath("$.data.fileId").value(IMAGE_ID))
                .andExpect(jsonPath("$.data.filename").value(matchesPattern(FILE_PATTERN)))
                .andExpect(jsonPath("$.data.url").value(matchesPattern("/api/share-file/" + IMAGE_ID + "/" + FILE_PATTERN)))
                .andExpect(jsonPath("$.data.filepath").value(matchesPattern("/api/share-file/" + IMAGE_ID + "/" + FILE_PATTERN)));
        verify(storage).upsertFolder(directory, "alice", "alice-id");
        verify(storage).createFile(eq("alice"), any(File.class), eq("alice-id"), eq(true));
        verifyNoInteractions(files);
        assertFalse(Files.exists(root.resolve("victim")));
        assertFalse(Files.exists(root.resolve("bob")));
        try (var entries = Files.list(root.resolve("alice").resolve(directory))) {
            byte[] stored = Files.readAllBytes(entries.findFirst().orElseThrow());
            assertWebp(stored);
            assertFalse(Arrays.equals(png, stored));
            assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("ORIGINAL-TAIL"));
        }
    }

    @Test
    void serviceDoesNotLetForgeableFieldsReplaceOrOverrideAuthenticatedIdentity() throws Exception {
        UploadImageDTO upload = submitted();
        CommonException failure = assertThrows(CommonException.class, () -> service.uploadMarkdownLinkImage(upload));
        assertEquals(ExceptionType.LOGIN_EXCEPTION.getCode(), failure.getCode());
        verifyNoInteractions(downloader, storage, files, dao);

        useAlice();
        when(downloader.download(URL)).thenReturn(new MarkdownLinkImageDownloader.Download(URL, png(3, false)));
        successfulFileStorage();
        assertInstanceOf(UploadImageResult.class, service.uploadMarkdownLinkImage(upload).getData());
        verify(storage).upsertFolder(directory, "alice", "alice-id");
        verify(storage).createFile(eq("alice"), any(File.class), eq("alice-id"), eq(true));
        verifyNoInteractions(files);
    }

    @Test
    void rejectedDownloadsAndInvalidImagesHaveNoStorageSideEffects() throws Exception {
        useAlice();
        when(downloader.download(URL)).thenThrow(new CommonException(ExceptionType.ACCESS_FORBIDDEN));
        assertEquals(ExceptionType.ACCESS_FORBIDDEN.getCode(),
                assertThrows(CommonException.class, () -> service.uploadMarkdownLinkImage(submitted())).getCode());
        for (byte[] bad : new byte[][]{
                "<svg xmlns='http://www.w3.org/2000/svg'><text>not a raster</text></svg>".getBytes(StandardCharsets.UTF_8),
                Arrays.copyOf(png(3, false), 16), png(4097, false)}) {
            doReturn(new MarkdownLinkImageDownloader.Download(URL, bad)).when(downloader).download(URL);
            assertEquals(ExceptionType.WARNING.getCode(),
                    assertThrows(CommonException.class, () -> service.uploadMarkdownLinkImage(submitted())).getCode());
        }
        verifyNoInteractions(storage, files, dao);
        assertFalse(Files.exists(root.resolve("alice")));
    }

    @Test
    void rejectsSymlinkedStorageComponentsAndDoesNotRegister() throws Exception {
        useAlice();
        Path outsideUser = Files.createDirectory(root.resolve("bob"));
        Files.createSymbolicLink(root.resolve("alice"), outsideUser);
        when(downloader.download(URL)).thenReturn(new MarkdownLinkImageDownloader.Download(URL, png(3, false)));
        assertThrows(CommonException.class, () -> service.uploadMarkdownLinkImage(submitted()));
        verifyNoInteractions(storage, files, dao);
        assertFalse(Files.exists(outsideUser.resolve(directory)));
    }

    @Test
    void deletesNewFileWhenIndexWasNotPersisted() throws Exception {
        useAlice();
        when(downloader.download(URL)).thenReturn(new MarkdownLinkImageDownloader.Download(URL, png(3, false)));
        successfulFileStorage();
        when(dao.existsById(IMAGE_ID)).thenReturn(false);
        assertThrows(CommonException.class, () -> service.uploadMarkdownLinkImage(submitted()));
        try (var entries = Files.list(root.resolve("alice").resolve(directory))) {
            assertEquals(0, entries.count());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"jpeg", "gif", "webp"})
    void reencodesCommonRasterFormats(String format) throws Exception {
        byte[] image;
        if (format.equals("webp")) {
            image = Base64.getDecoder().decode("UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoDAAIAAgA0JaACdLoB+AADsAD+8MQL/yC5YXXI1/8gP+QH/ID/+PIAAAA=");
        } else {
            var output = new ByteArrayOutputStream();
            assertTrue(ImageIO.write(new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), format, output));
            image = output.toByteArray();
        }
        assertWebp(MarkdownLinkImageRaster.reencode(image));
    }

    private void successfulFileStorage() {
        doAnswer(invocation -> {
            Files.createDirectories(root.resolve("alice").resolve(directory));
            return null;
        }).when(storage).upsertFolder(directory, "alice", "alice-id");
        when(storage.createFile(eq("alice"), any(File.class), eq("alice-id"), eq(true))).thenAnswer(invocation -> {
            Path stored = invocation.<File>getArgument(1).toPath();
            assertEquals(root.resolve("alice").resolve(directory), stored.getParent());
            assertWebp(Files.readAllBytes(stored));
            return IMAGE_ID;
        });
        when(dao.existsById(IMAGE_ID)).thenReturn(true);
    }

    private void useAlice() {
        var request = new MockHttpServletRequest();
        request.setAttribute("user", alice());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static UserLoginContext alice() {
        var user = new UserLoginContext();
        user.setUsername("alice");
        user.setUserId("alice-id");
        return user;
    }

    private static UploadImageDTO submitted() {
        var upload = new UploadImageDTO();
        upload.setUsername("victim");
        upload.setUserId("victim-id");
        upload.setFileId("victim-file");
        upload.setUrl(URL);
        return upload;
    }

    private static byte[] png(int width, boolean withTail) throws IOException {
        var output = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(width, 2, BufferedImage.TYPE_INT_ARGB), "png", output));
        if (withTail) {
            output.write("ORIGINAL-TAIL<svg/>".getBytes(StandardCharsets.US_ASCII));
        }
        return output.toByteArray();
    }

    private static void assertWebp(byte[] bytes) {
        assertTrue(bytes.length > 16);
        assertEquals("RIFF", new String(bytes, 0, 4, StandardCharsets.US_ASCII));
        assertEquals("WEBP", new String(bytes, 8, 4, StandardCharsets.US_ASCII));
    }
}
