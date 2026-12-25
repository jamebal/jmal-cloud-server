package com.jmal.clouddisk.oss.aliyun;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.AbortMultipartUploadRequest;
import com.aliyun.oss.model.CompleteMultipartUploadRequest;
import com.aliyun.oss.model.ListPartsRequest;
import com.aliyun.oss.model.PartListing;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.oss.BaseOssService;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.PartInfo;
import com.jmal.clouddisk.oss.PlatformOSS;
import com.jmal.clouddisk.oss.web.model.OssConfigDTO;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AliyunOssServiceMultipartCacheTest {

    @Test
    void completeAndAbortRemoveUploadIdCacheEntries() {
        IOssService backingOss = mock(IOssService.class);
        when(backingOss.getPlatform()).thenReturn(PlatformOSS.ALIYUN);
        when(backingOss.initiateMultipartUpload("a.bin")).thenReturn("fresh-a");
        when(backingOss.initiateMultipartUpload("b.bin")).thenReturn("fresh-b");
        when(backingOss.initiateMultipartUpload("c.bin")).thenReturn("fresh-c");

        OssConfigDTO config = new OssConfigDTO();
        config.setUsername("alice");
        BaseOssService baseOssService = new BaseOssService(
                backingOss, "bucket", new FileProperties(), mock(ScheduledThreadPoolExecutor.class), config);

        OSS ossClient = mock(OSS.class);
        PartListing emptyListing = new PartListing();
        emptyListing.setParts(List.of());
        emptyListing.setTruncated(false);
        when(ossClient.listParts(any(ListPartsRequest.class))).thenReturn(emptyListing);

        AliyunOssService service = new AliyunOssService("bucket", ossClient, baseOssService);
        baseOssService.setUpdateIdCache("a.bin", "upload-a");
        baseOssService.setUpdateIdCache("b.bin", "upload-b");
        baseOssService.setUpdateIdCache("c.bin", "upload-c");

        service.completeMultipartUpload("a.bin", "upload-a", 10L);
        PartInfo part = new PartInfo();
        part.setPartNumber(1);
        part.setEtag("etag-1");
        service.completeMultipartUploadWithParts("b.bin", "upload-b", List.of(part), 20L);
        service.abortMultipartUpload("c.bin", "upload-c");

        verify(ossClient, times(2)).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
        verify(ossClient).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        assertEquals("fresh-a", baseOssService.getUploadId("a.bin"));
        assertEquals("fresh-b", baseOssService.getUploadId("b.bin"));
        assertEquals("fresh-c", baseOssService.getUploadId("c.bin"));
    }
}
