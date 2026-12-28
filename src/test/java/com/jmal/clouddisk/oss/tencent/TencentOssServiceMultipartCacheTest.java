package com.jmal.clouddisk.oss.tencent;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.oss.BaseOssService;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.PartInfo;
import com.jmal.clouddisk.oss.PlatformOSS;
import com.jmal.clouddisk.oss.web.model.OssConfigDTO;
import com.qcloud.cos.COSClient;
import com.qcloud.cos.model.AbortMultipartUploadRequest;
import com.qcloud.cos.model.CompleteMultipartUploadRequest;
import com.qcloud.cos.model.ListPartsRequest;
import com.qcloud.cos.model.PartListing;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TencentOssServiceMultipartCacheTest {

    @Test
    void completeAndAbortRemoveUploadIdCacheEntries() {
        IOssService backingOss = mock(IOssService.class);
        when(backingOss.getPlatform()).thenReturn(PlatformOSS.TENCENT);
        when(backingOss.initiateMultipartUpload("a.bin")).thenReturn("fresh-a");
        when(backingOss.initiateMultipartUpload("b.bin")).thenReturn("fresh-b");
        when(backingOss.initiateMultipartUpload("c.bin")).thenReturn("fresh-c");

        OssConfigDTO config = new OssConfigDTO();
        config.setUsername("alice");
        BaseOssService baseOssService = new BaseOssService(
                backingOss, "bucket", new FileProperties(), mock(ScheduledThreadPoolExecutor.class), config);

        COSClient cosClient = mock(COSClient.class);
        PartListing emptyListing = new PartListing();
        emptyListing.setParts(List.of());
        emptyListing.setTruncated(false);
        when(cosClient.listParts(any(ListPartsRequest.class))).thenReturn(emptyListing);

        TencentOssService service = new TencentOssService("bucket", cosClient, baseOssService);
        baseOssService.setUpdateIdCache("a.bin", "upload-a");
        baseOssService.setUpdateIdCache("b.bin", "upload-b");
        baseOssService.setUpdateIdCache("c.bin", "upload-c");

        service.completeMultipartUpload("a.bin", "upload-a", 10L);
        PartInfo part = new PartInfo();
        part.setPartNumber(1);
        part.setEtag("etag-1");
        service.completeMultipartUploadWithParts("b.bin", "upload-b", List.of(part), 20L);
        service.abortMultipartUpload("c.bin", "upload-c");

        verify(cosClient, times(2)).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
        verify(cosClient).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        assertEquals("fresh-a", baseOssService.getUploadId("a.bin"));
        assertEquals("fresh-b", baseOssService.getUploadId("b.bin"));
        assertEquals("fresh-c", baseOssService.getUploadId("c.bin"));
    }
}
