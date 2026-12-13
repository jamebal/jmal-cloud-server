package com.jmal.clouddisk.util;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SsrfProtectionUtilTest {

    @ParameterizedTest
    @ValueSource(strings = {"https://8.8.8.8/image.png", "http://1.1.1.1/image.png", "http://100.63.0.1/image.png",
            "http://100.128.0.1/image.png", "https://[2606:4700::1111]/image.png", "https://image.example/image.png"})
    void allowsPublicHttpAndHttpsUrls(String url) {
        assertEquals(url, SsrfProtectionUtil.parseUrl(url).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///example.png", "ftp://8.8.8.8/image.png", "http://user:password@8.8.8.8/image.png",
            "http://%38.8.8.8/image.png", "http:///image.png", "http://8.8.8.8:65536/image.png", "http://1.2.3/image.png",
            "http://127.1/image.png", "http://2130706433/image.png", "http://0177.0.0.1/image.png", "http://0x7f000001/image.png",
            "http://[2606:4700::1111%25example]/image.png"})
    void rejectsMalformedSchemesCredentialsAndAmbiguousAddresses(String url) {
        assertForbidden(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.169.254",
            "100.64.0.1", "192.0.0.8", "192.0.2.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1",
            "240.0.0.1", "255.255.255.255", "[::]", "[::1]", "[fc00::1]", "[fe80::1]", "[fec0::1]", "[ff02::1]",
            "[::ffff:127.0.0.1]", "[::ffff:8.8.8.8]", "[::192.168.0.1]", "[64:ff9b::a00:1]", "[2001::1]",
            "[2001:db8::1]", "[2002:7f00:1::]", "[2620:4f:8000::1]", "[3fff::1]"})
    void rejectsNonPublicAndSpecialAddressRanges(String host) {
        assertForbidden("http://" + host + "/image.png");
    }

    private static void assertForbidden(String url) {
        var exception = assertThrows(ResponseStatusException.class, () -> SsrfProtectionUtil.parseUrl(url));
        assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
    }
}
