package com.jmal.clouddisk.oss.s3;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ContentDisposition;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AwsS3ServiceTest {

    @Test
    void shouldKeepEndpointWithExplicitScheme() {
        URI endpoint = AwsS3Service.normalizeEndpoint(" https://s3.example.com ");

        assertEquals("https://s3.example.com", endpoint.toString());
    }

    @Test
    void shouldAcceptEndpointWithoutScheme() {
        URI endpoint = AwsS3Service.normalizeEndpoint("localhost:9000");

        assertEquals("http://localhost:9000", endpoint.toString());
    }

    @Test
    void shouldRejectBlankOrInvalidEndpoint() {
        assertThrows(IllegalArgumentException.class, () -> AwsS3Service.normalizeEndpoint(" "));
        assertThrows(IllegalArgumentException.class, () -> AwsS3Service.normalizeEndpoint("http:///missing-host"));
    }
    @Test
    void realSdkSignsBothFixedResponseOverridesWithoutRawControlCharacters() {
        try (var presigner = presigner("https://s3.us-east-1.amazonaws.com")) {
            URI signed = AwsS3Service.presignBrowserAttachment(presigner, "fixture-bucket", "folder/fixture.svg", "报告\r\n副本.svg");
            assertNotNull(signed);
            assertEquals("fixture-bucket.s3.us-east-1.amazonaws.com", signed.getHost());
            Map<String, String> query = new HashMap<>();
            for (String pair : signed.getRawQuery().split("&")) {
                var pieces = pair.split("=", 2);
                assertNull(query.put(pieces[0], URLDecoder.decode(pieces[1], StandardCharsets.UTF_8)));
            }
            assertEquals("application/octet-stream", query.get("response-content-type"));
            var disposition = query.get("response-content-disposition");
            assertFalse(disposition.contains("\r") || disposition.contains("\n"));
            assertEquals("attachment", ContentDisposition.parse(disposition).getType());
            assertEquals("报告__副本.svg", ContentDisposition.parse(disposition).getFilename());
            assertEquals("300", query.get("X-Amz-Expires"));
            assertTrue(query.get("X-Amz-Signature").matches("[0-9a-f]{64}"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://objects.example.test", "https://s3.us-east-1.amazonaws.com.example.test",
            "http://s3.us-east-1.amazonaws.com", "https://s3.us-east-1.amazonaws.com:8443",
            "https://s3-website.us-east-1.amazonaws.com"})
    void customInsecureAndWebsiteEndpointsCannotOffload(String endpoint) {
        try (var presigner = presigner(endpoint)) {
            assertNull(AwsS3Service.presignBrowserAttachment(presigner, "fixture-bucket", "fixture.svg", "fixture.svg"));
        }
    }

    private static S3Presigner presigner(String endpoint) {
        return S3Presigner.builder().region(Region.US_EAST_1).endpointOverride(URI.create(endpoint))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("fixture-access", "fixture-secret")))
                .build();
    }
}
