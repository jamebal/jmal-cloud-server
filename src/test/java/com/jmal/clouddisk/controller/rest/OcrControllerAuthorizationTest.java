package com.jmal.clouddisk.controller.rest;

import com.jmal.clouddisk.acpect.PermissionAspect;
import com.jmal.clouddisk.exception.CommonExceptionHandler;
import com.jmal.clouddisk.media.ImageMagickProcessor;
import com.jmal.clouddisk.ocr.OcrImageDownloader;
import com.jmal.clouddisk.ocr.OcrService;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OcrControllerAuthorizationTest {

    private static final String PUBLIC_URL = "https://image.example/scan.png";
    private final UserLoginHolder login = mock(UserLoginHolder.class);
    private final ImageMagickProcessor images = mock(ImageMagickProcessor.class);
    private final OcrService ocr = mock(OcrService.class);
    private final OcrImageDownloader downloader = mock(OcrImageDownloader.class);

    @TempDir
    private Path directory;
    private Path tempImage;

    @BeforeEach
    void setUp() {
        tempImage = directory.resolve("temp.png");
        when(login.getUsername()).thenReturn("reader");
        when(images.generateOrcTempImagePath("reader")).thenReturn(tempImage.toString());
    }

    @Test
    void permissionAspectReturns403BeforeTheControllerCanDownload() throws Exception {
        when(login.getAuthorities()).thenReturn(null).thenReturn(List.of("cloud:file:list"));
        MockMvc mvc = mvc(downloader);

        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(get("/ocr").param("fileUrl", PUBLIC_URL))
                    .andExpect(status().isForbidden())
                    .andExpect(content().string(""));
        }
        verifyNoInteractions(downloader, ocr, images);
    }

    @Test
    void authorizedRequestRejectsNonPublicAddressAndCleansUp() throws Exception {
        allowDownload();
        mvc(new OcrImageDownloader()).perform(get("/ocr").param("fileUrl", "http://127.0.0.1/scan.png"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(ocr);
        assertFalse(Files.exists(tempImage));
    }

    @Test
    void authorizedRequestReturnsPlainOcrTextAndCleansUp() throws Exception {
        allowDownload();
        doAnswer(invocation -> Files.writeString(tempImage, "normalized image"))
                .when(downloader).download(PUBLIC_URL, tempImage);
        doAnswer(invocation -> {
            assertEquals("normalized image", Files.readString(tempImage));
            invocation.<Writer>getArgument(0).write("识别结果\n");
            return null;
        }).when(ocr).doOCR(any(), eq(tempImage.toString()), isNull(), eq("tesseract"));

        mvc(downloader).perform(get("/ocr").param("fileUrl", PUBLIC_URL))
                .andExpect(status().isOk())
                .andExpect(content().contentType("text/plain;charset=UTF-8"))
                .andExpect(content().string("识别结果\n"));

        assertFalse(Files.exists(tempImage));
    }

    @Test
    void failedDownloadCleansUpPartiallyWrittenImageAndSkipsOcr() throws Exception {
        allowDownload();
        doAnswer(invocation -> {
            Files.writeString(tempImage, "incomplete");
            throw new IOException("connection lost");
        }).when(downloader).download(PUBLIC_URL, tempImage);

        mvc(downloader).perform(get("/ocr").param("fileUrl", PUBLIC_URL))
                .andExpect(status().isBadGateway());

        assertFalse(Files.exists(tempImage));
        verifyNoInteractions(ocr);
    }

    private void allowDownload() {
        when(login.getAuthorities()).thenReturn(List.of("cloud:file:download"));
    }

    private MockMvc mvc(OcrImageDownloader imageDownloader) {
        var proxyFactory = new AspectJProxyFactory(new OcrController(ocr, images, login, imageDownloader));
        proxyFactory.addAspect(new PermissionAspect(login, mock(CommonUserService.class)));
        OcrController controller = proxyFactory.getProxy();
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new CommonExceptionHandler())
                .build();
    }
}
