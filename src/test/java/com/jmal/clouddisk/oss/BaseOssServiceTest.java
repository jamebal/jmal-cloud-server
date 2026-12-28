package com.jmal.clouddisk.oss;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.oss.web.model.OssConfigDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class BaseOssServiceTest {

    private IOssService ossService;
    private BaseOssService baseOssService;

    @BeforeEach
    void setUp() {
        ossService = mock(IOssService.class);
        when(ossService.getPlatform()).thenReturn(PlatformOSS.MINIO);
        OssConfigDTO config = new OssConfigDTO();
        config.setUsername("alice");
        ScheduledThreadPoolExecutor executor = mock(ScheduledThreadPoolExecutor.class);
        baseOssService = new BaseOssService(ossService, "test-bucket", new FileProperties(), executor, config);
    }

    @Test
    void updateIdCacheIsBounded() {
        int entries = (int) BaseOssService.UPDATE_ID_CACHE_MAX_SIZE + 512;
        for (int i = 0; i < entries; i++) {
            baseOssService.setUpdateIdCache("obj-" + i, "upload-" + i);
        }
        baseOssService.getUpdateIdCache().cleanUp();
        assertTrue(baseOssService.getUpdateIdCache().estimatedSize() <= BaseOssService.UPDATE_ID_CACHE_MAX_SIZE,
                "Expected cache size <= " + BaseOssService.UPDATE_ID_CACHE_MAX_SIZE
                        + " but was " + baseOssService.getUpdateIdCache().estimatedSize());
    }

    @Test
    void getUploadIdDoesNotCacheNullBlankOrFailures() {
        when(ossService.initiateMultipartUpload("null-obj")).thenReturn(null, "upload-after-null");
        assertNull(baseOssService.getUploadId("null-obj"));
        assertNull(baseOssService.getUpdateIdCache().getIfPresent("null-obj"));
        assertEquals("upload-after-null", baseOssService.getUploadId("null-obj"));
        assertEquals("upload-after-null", baseOssService.getUploadId("null-obj"));
        verify(ossService, times(2)).initiateMultipartUpload("null-obj");

        when(ossService.initiateMultipartUpload("blank-obj")).thenReturn("   ", "upload-after-blank");
        assertNull(baseOssService.getUploadId("blank-obj"));
        assertEquals("upload-after-blank", baseOssService.getUploadId("blank-obj"));

        when(ossService.initiateMultipartUpload("err-obj"))
                .thenThrow(new RuntimeException("transient"))
                .thenReturn("upload-after-err");
        assertThrows(RuntimeException.class, () -> baseOssService.getUploadId("err-obj"));
        assertNull(baseOssService.getUpdateIdCache().getIfPresent("err-obj"));
        assertEquals("upload-after-err", baseOssService.getUploadId("err-obj"));
    }

    @Test
    void removeUploadIdCacheOnlyRemovesMatchingSessionAndLeavesOthersIntact() {
        AtomicInteger seq = new AtomicInteger(0);
        when(ossService.initiateMultipartUpload(anyString())).thenAnswer(inv -> "id-" + seq.incrementAndGet());

        baseOssService.setUpdateIdCache("file-a", "upload-1");
        baseOssService.setUpdateIdCache("file-b", "upload-b");

        // Mismatched uploadId does not remove newer session.
        baseOssService.removeUploadIdCache("file-a", "stale-upload");
        assertEquals("upload-1", baseOssService.getUploadId("file-a"));

        // Matching uploadId removes only file-a and preserves file-b.
        baseOssService.removeUploadIdCache("file-a", "upload-1");
        assertNull(baseOssService.getUpdateIdCache().getIfPresent("file-a"));
        assertEquals("upload-b", baseOssService.getUpdateIdCache().getIfPresent("file-b"));

        // Single-argument overload removes by objectName.
        baseOssService.removeUploadIdCache("file-b");
        assertNull(baseOssService.getUpdateIdCache().getIfPresent("file-b"));
    }
}
