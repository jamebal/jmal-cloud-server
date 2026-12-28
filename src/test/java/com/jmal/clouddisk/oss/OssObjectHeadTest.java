package com.jmal.clouddisk.oss;

import com.aliyun.oss.OSS;
import com.jmal.clouddisk.oss.aliyun.AliyunOssService;
import com.jmal.clouddisk.oss.s3.AwsS3Service;
import com.jmal.clouddisk.oss.tencent.TencentOssService;
import com.qcloud.cos.COSClient;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

import java.time.Instant;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class OssObjectHeadTest {

    private static final String BUCKET = "test-bucket";
    private static final String KEY = "folder/report %25.txt";
    private static final String ETAG = "900150983cd24fb0d6963f7d28e17f72";
    private static final Instant MODIFIED = Instant.parse("2026-01-01T12:00:00Z");
    private static final String TYPE = "text/plain";

    @Test
    void aliyunReturnsExactObjectMetadata() {
        OSS sdk = mock(OSS.class);
        AliyunOssService service = mock(AliyunOssService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "bucketName", BUCKET);
        ReflectionTestUtils.setField(service, "ossClient", sdk);

        var metadata = new com.aliyun.oss.model.ObjectMetadata();
        metadata.setContentLength(3);
        metadata.setContentType(TYPE);
        metadata.setHeader(com.aliyun.oss.common.utils.HttpHeaders.ETAG, ETAG);
        metadata.setLastModified(Date.from(MODIFIED));
        when(sdk.getObjectMetadata(BUCKET, KEY)).thenReturn(metadata);

        assertEquals(new IOssService.ObjectHead(KEY, 3, TYPE, ETAG, MODIFIED), service.headObject(KEY));
        verify(sdk).getObjectMetadata(BUCKET, KEY);
        verifyNoMoreInteractions(sdk);
    }

    @Test
    void tencentReturnsExactObjectMetadata() {
        COSClient sdk = mock(COSClient.class);
        TencentOssService service = mock(TencentOssService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "bucketName", BUCKET);
        ReflectionTestUtils.setField(service, "cosClient", sdk);

        var metadata = new com.qcloud.cos.model.ObjectMetadata();
        metadata.setContentLength(3);
        metadata.setContentType(TYPE);
        metadata.setHeader(com.qcloud.cos.Headers.ETAG, ETAG);
        metadata.setLastModified(Date.from(MODIFIED));
        when(sdk.getObjectMetadata(BUCKET, KEY)).thenReturn(metadata);

        assertEquals(new IOssService.ObjectHead(KEY, 3, TYPE, ETAG, MODIFIED), service.headObject(KEY));
        verify(sdk).getObjectMetadata(BUCKET, KEY);
        verifyNoMoreInteractions(sdk);
    }

    @Test
    void s3ReturnsExactObjectMetadata() {
        S3Client sdk = mock(S3Client.class);
        AwsS3Service service = mock(AwsS3Service.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "bucketName", BUCKET);
        ReflectionTestUtils.setField(service, "s3Client", sdk);

        HeadObjectRequest request = HeadObjectRequest.builder().bucket(BUCKET).key(KEY).build();
        String quoted = '"' + ETAG + '"';
        when(sdk.headObject(request)).thenReturn(HeadObjectResponse.builder()
                .contentLength(3L).contentType(TYPE).eTag(quoted).lastModified(MODIFIED).build());

        assertEquals(new IOssService.ObjectHead(KEY, 3, TYPE, quoted, MODIFIED), service.headObject(KEY));
        verify(sdk).headObject(request);
        verifyNoMoreInteractions(sdk);
    }
}
