package com.jmal.clouddisk.controller.rest;

import cn.hutool.core.date.TimeInterval;
import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.media.ImageMagickProcessor;
import com.jmal.clouddisk.ocr.OcrImageDownloader;
import com.jmal.clouddisk.ocr.OcrService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

@RestController
@RequiredArgsConstructor
@Tag(name = "OCR")
@Slf4j
public class OcrController {

    private final OcrService ocrService;
    private final ImageMagickProcessor imageMagickProcessor;
    private final UserLoginHolder userLoginHolder;
    private final OcrImageDownloader imageDownloader;

    @GetMapping("/ocr")
    @Permission("cloud:file:download")
    public ResponseEntity<String> performOcr(@RequestParam String fileUrl) {
        Path tempImage = null;
        try (StringWriter contentWriter = new StringWriter()) {
            tempImage = Files.createFile(Path.of(imageMagickProcessor.generateOrcTempImagePath(userLoginHolder.getUsername())));
            imageDownloader.download(fileUrl, tempImage);
            TimeInterval timeInterval = new TimeInterval();
            timeInterval.start();
            ocrService.doOCR(contentWriter, tempImage.toString(), null, "tesseract");
            log.info("OCR time consuming: {}", timeInterval.intervalMs());
            return ResponseEntity.ok()
                    .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                    .body(contentWriter.toString());
        } catch (IOException e) {
            log.warn("OCR download failed: {}", e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        } finally {
            if (tempImage != null) {
                try {
                    Files.deleteIfExists(tempImage);
                } catch (IOException e) {
                    log.warn("Failed to delete OCR temporary image", e);
                }
            }
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> ocrError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore()).build();
    }
}
