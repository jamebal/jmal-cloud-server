package com.jmal.clouddisk.oss.web;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadResponse;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.service.IFileVersionService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.CommonUserFileService;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.MessageService;
import com.jmal.clouddisk.util.CaffeineUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.mock.web.MockMultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebOssServiceMultipartCacheTest {

    private static final String OSS_PATH = "/alice/s3";
    private static final Path TARGET = Path.of("alice", "s3", "docs", "file.bin");
    private static final String OBJECT_NAME = "docs/file.bin";

    private WebOssCommonService webOssCommonService;
    private WebOssService webOssService;
    private IOssService ossService;
    private MockedStatic<OssConfigService> ossLookup;

    @BeforeEach
    void setUp() {
        WebOssService.getListPartsCache().invalidateAll();
        BucketInfo bucketInfo = new BucketInfo();
        bucketInfo.setUsername("alice");
        bucketInfo.setFolderName("s3");
        bucketInfo.setBucketName("test-bucket");
        CaffeineUtil.setOssDiameterPrefixCache(OSS_PATH, bucketInfo);
        webOssCommonService = mock(WebOssCommonService.class);
        webOssService = new WebOssService(
                webOssCommonService,
                mock(IFileDAO.class),
                mock(MessageService.class),
                mock(CommonFileService.class),
                mock(CommonUserFileService.class),
                new FileProperties(),
                mock(IFileVersionService.class),
                mock(CommonUserService.class),
                mock(IShareDAO.class)
        );
        ossService = mock(IOssService.class);
        ossLookup = mockStatic(OssConfigService.class);
        ossLookup.when(() -> OssConfigService.getOssStorageService(OSS_PATH)).thenReturn(ossService);
    }

    @AfterEach
    void tearDown() {
        if (ossLookup != null) {
            ossLookup.close();
        }
        CaffeineUtil.removeOssDiameterPrefixCache(OSS_PATH);
        WebOssService.getListPartsCache().invalidateAll();
    }

    @Test
    void listPartsCacheIsBounded() {
        var cache = WebOssService.getListPartsCache();
        for (int i = 0; i < WebOssService.LIST_PARTS_CACHE_MAX_SIZE + 500; i++) {
            cache.put("upload-" + i, new CopyOnWriteArrayList<>(List.of(1)));
        }
        cache.cleanUp();
        assertTrue(cache.estimatedSize() <= WebOssService.LIST_PARTS_CACHE_MAX_SIZE,
                "Expected cache size <= " + WebOssService.LIST_PARTS_CACHE_MAX_SIZE
                        + " but was " + cache.estimatedSize());
    }

    @Test
    void duplicateChunkUploadsAreDeduplicatedInListPartsCache() throws IOException {
        when(ossService.getUploadId(OBJECT_NAME)).thenReturn("upload-dup");
        when(ossService.getListParts(OBJECT_NAME, "upload-dup")).thenReturn(new CopyOnWriteArrayList<>());
        when(ossService.uploadPart(any(InputStream.class), eq(OBJECT_NAME), eq(3), anyInt(), eq("upload-dup"))).thenReturn(true);

        // Upload part 1 three times for a 2-part file: must not grow list or trigger premature merge.
        for (int i = 0; i < 3; i++) {
            UploadResponse res = webOssService.upload(OSS_PATH, TARGET, chunkParam(1, 2));
            assertTrue(res.isUpload());
            assertFalse(res.isMerge());
        }
        CopyOnWriteArrayList<Integer> cached = WebOssService.getListPartsCache().getIfPresent("upload-dup");
        assertEquals(List.of(1), cached);

        // Uploading part 2 completes the expected set and sets merge=true.
        UploadResponse second = webOssService.upload(OSS_PATH, TARGET, chunkParam(2, 2));
        assertTrue(second.isUpload());
        assertTrue(second.isMerge());
        assertEquals(List.of(1, 2), WebOssService.getListPartsCache().getIfPresent("upload-dup"));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, WebOssService.MAX_OSS_PARTS + 1})
    void rejectsInvalidTotalChunksInUploadCheckAndMerge(int invalidTotalChunks) {
        UploadApiParamDTO upload = chunkParam(1, invalidTotalChunks);

        CommonException uploadEx = assertThrows(CommonException.class,
                () -> webOssService.upload(OSS_PATH, TARGET, upload));
        assertEquals(ExceptionType.PARAMETERS_VALUE.getCode(), uploadEx.getCode());

        CommonException checkEx = assertThrows(CommonException.class,
                () -> webOssService.checkChunk(OSS_PATH, TARGET, upload));
        assertEquals(ExceptionType.PARAMETERS_VALUE.getCode(), checkEx.getCode());

        CommonException mergeEx = assertThrows(CommonException.class,
                () -> webOssService.mergeFile(OSS_PATH, TARGET, upload));
        assertEquals(ExceptionType.PARAMETERS_VALUE.getCode(), mergeEx.getCode());

        verify(ossService, never()).getUploadId(anyString());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 3})
    void rejectsInvalidChunkNumberInUpload(int invalidChunkNumber) {
        UploadApiParamDTO upload = chunkParam(invalidChunkNumber, 2);
        CommonException ex = assertThrows(CommonException.class,
                () -> webOssService.upload(OSS_PATH, TARGET, upload));
        assertEquals(ExceptionType.PARAMETERS_VALUE.getCode(), ex.getCode());
        verify(ossService, never()).getUploadId(anyString());
    }

    @Test
    void mergeFileReusesSingleUploadIdAndClearsListPartsCache() {
        when(ossService.getUploadId(OBJECT_NAME)).thenReturn("upload-merge");
        WebOssService.getListPartsCache().put("upload-merge", new CopyOnWriteArrayList<>(List.of(1, 2)));

        UploadApiParamDTO upload = chunkParam(2, 2);
        upload.setTotalChunks(null); // CLI merge may omit totalChunks.
        UploadResponse response = webOssService.mergeFile(OSS_PATH, TARGET, upload);

        assertTrue(response.isUpload());
        verify(ossService, times(1)).getUploadId(OBJECT_NAME);
        verify(ossService, times(1)).completeMultipartUpload(OBJECT_NAME, "upload-merge", 6L);
        assertNull(WebOssService.getListPartsCache().getIfPresent("upload-merge"));
    }

    @Test
    void checkChunkAutoMergeClearsListPartsCache() {
        when(ossService.getUploadId(OBJECT_NAME)).thenReturn("upload-check");
        when(ossService.getListParts(OBJECT_NAME, "upload-check"))
                .thenReturn(new CopyOnWriteArrayList<>(List.of(1, 2)));

        UploadApiParamDTO upload = chunkParam(1, 2);
        UploadResponse response = webOssService.checkChunk(OSS_PATH, TARGET, upload);

        assertTrue(response.isUpload());
        assertEquals(List.of(1, 2), response.getResume());
        verify(ossService).completeMultipartUpload(OBJECT_NAME, "upload-check", 6L);
        assertNull(WebOssService.getListPartsCache().getIfPresent("upload-check"));
    }

    private static UploadApiParamDTO chunkParam(int chunkNumber, int totalChunks) {
        UploadApiParamDTO dto = new UploadApiParamDTO();
        dto.setUsername("alice");
        dto.setUserId("alice-id");
        dto.setIdentifier("id-1");
        dto.setFilename("file.bin");
        dto.setCurrentChunkSize(3);
        dto.setTotalSize(6L);
        dto.setChunkNumber(chunkNumber);
        dto.setTotalChunks(totalChunks);
        dto.setFile(new MockMultipartFile("file", "abc".getBytes(StandardCharsets.UTF_8)));
        return dto;
    }
}
