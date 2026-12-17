package com.jmal.clouddisk.webdav;

import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.webdav.resource.FileResourceSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class WebdavPathTest {

    static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/example/remote/dav" + path);
        request.setContextPath("/example");
        request.setServletPath("/remote/dav");
        request.setPathInfo(path);
        request.setScheme("https");
        request.setServerName("cloud.example");
        request.setServerPort(443);
        return request;
    }

    @Test
    void acceptsCanonicalSourceUsingMappedPathAndEncodedContext() {
        MockHttpServletRequest request = request("GET", "/alice/中文 + 100%.txt");
        request.setContextPath("/ex%20ample");
        request.setRequestURI("/ex%20ample/remote/dav/%61lice/%E4%B8%AD%E6%96%87%20%2B%20100%25.txt");
        assertTrue(WebdavPath.isCanonicalSource(request));
        assertEquals("alice", WebdavPath.owner(request.getPathInfo()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/alice//doc", "/alice/./doc", "/alice/%2e/doc", "/alice/a/../doc", "/alice/a/%2E%2e/doc",
            "/alice%2fdoc", "/alice/%5cdoc", "/alice/%00doc", "/alice/%C0%AFdoc", "/alice;param/doc",
            "/alice/%252Fdoc", "/alice/%ZZ", "/alice/a?b", "/alice/doc%20", "/Alice/doc"})
    void rejectsNonCanonicalSourceSpellingsInPureValidator(String sourceSuffix) {
        MockHttpServletRequest request = request("GET", "/alice/doc");
        request.setRequestURI("/example/remote/dav" + sourceSuffix);
        assertFalse(WebdavPath.isCanonicalSource(request));
    }

    @Test
    void rejectsPathWithoutTenantAndNonCanonicalMappedPath() {
        assertNull(WebdavPath.owner(null));
        assertNull(WebdavPath.owner("/"));
        assertNull(WebdavPath.owner("alice"));
        assertNull(WebdavPath.owner("/alice/../doc"));
        assertNull(WebdavPath.owner("//alice/doc"));
        assertEquals("alice", WebdavPath.owner("/alice/"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/example/remote/dav/alice/%E4%B8%AD%20%2B%20%25.txt",
            "https://cloud.example/example/remote/dav/alice/%E4%B8%AD%20%2B%20%25.txt",
            "HTTPS://CLOUD.EXAMPLE:443/example/remote/dav/alice/%E4%B8%AD%20%2B%20%25.txt"})
    void decodesLegitimateDestinationOnce(String header) throws IOException {
        MockHttpServletRequest request = request("MOVE", "/alice/source.txt");
        request.addHeader("Destination", header);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertEquals("/alice/中 + %.txt", WebdavPath.destination(request, response));
        assertEquals(200, response.getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "https:opaque", "https://cloud.example", "https://cloud.example:0/example/remote/dav/alice/doc",
            "/example/remote/dav/alice/a%ZZ", "/example/remote/dav/alice/a%2fb", "/example/remote/dav/alice/%252e",
            "/example/remote/dav/alice/%FF", "/example/remote/dav/alice/a%5cb", "/example/remote/dav/alice/../doc",
            "/example/remote/dav/alice//doc", "/example/remote/dav/alice/a;param", "/example/remote/dav/alice/a#b",
            "/example/remote/dav/alice/a?b", "//cloud.example/example/remote/dav/alice/doc",
            "///example/remote/dav/alice/doc", "example/remote/dav/alice/doc", "/example/remote/dav/alice/a,b"})
    void rejectsInvalidDestinationInPureParser(String header) throws IOException {
        MockHttpServletRequest request = request("COPY", "/alice/source.txt");
        request.addHeader("Destination", header);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertNull(WebdavPath.destination(request, response));
        assertEquals(400, response.getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/example/remote/dav-extra/alice/doc", "/example/other/alice/doc", "/example-e/remote/dav/alice/doc",
            "http://cloud.example/example/remote/dav/alice/doc", "https://other.example/example/remote/dav/alice/doc",
            "https://cloud.example:8443/example/remote/dav/alice/doc"})
    void rejectsDestinationOutsideEffectiveMappingOrOrigin(String header) throws IOException {
        MockHttpServletRequest request = request("COPY", "/alice/source.txt");
        request.addHeader("Destination", header);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertNull(WebdavPath.destination(request, response));
        assertEquals(403, response.getStatus());
    }

    @Test
    void requiresOneDestinationAndAcceptsEffectiveNonDefaultPort() throws IOException {
        MockHttpServletRequest request = request("COPY", "/alice/source.txt");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertNull(WebdavPath.destination(request, response));
        assertEquals(400, response.getStatus());
        request.setServerPort(8443);
        String header = "https://cloud.example:8443/example/remote/dav/alice/doc";
        request.addHeader("Destination", header);
        assertEquals("/alice/doc", WebdavPath.destination(request, new MockHttpServletResponse()));
        request.addHeader("Destination", header);
        response = new MockHttpServletResponse();
        assertNull(WebdavPath.destination(request, response));
        assertEquals(400, response.getStatus());
    }

    @Test
    void ossMountLookupDoesNotDecodeAnAlreadyMappedResourcePath() {
        String mount = "/webdav-mount-test/OSS folder";
        CaffeineUtil.setOssDiameterPrefixCache(mount, new BucketInfo());
        try {
            assertEquals(mount, FileResourceSet.getOssMount(Path.of(mount, "file.txt")));
            assertNull(FileResourceSet.getOssMount(Path.of("/webdav-mount-test/OSS%20folder/file.txt")));
        } finally {
            CaffeineUtil.removeOssDiameterPrefixCache(mount);
        }
    }

    @Test
    void checksCollectionBoundariesAndStorageChildNames() {
        assertTrue(WebdavPath.isSameOrDescendant("/alice/dir/file", "/alice/dir/"));
        assertTrue(WebdavPath.isSameOrDescendant("/alice/dir", "/alice/dir/"));
        assertFalse(WebdavPath.isSameOrDescendant("/alice-other/file", "/alice"));
        assertFalse(WebdavPath.isSameOrDescendant("/alice/directory", "/alice/dir"));
        assertEquals("/alice/dir/中文 file", WebdavPath.childPath("/alice/dir/", "中文 file"));
        assertNull(WebdavPath.childPath("/alice", ".."));
        assertNull(WebdavPath.childPath("/alice", "dir/file"));
        assertNull(WebdavPath.childPath("/alice", "dir\\file"));
    }
}
