package com.jmal.clouddisk.webdav;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.oss.AbstractOssObject;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.FileInfo;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.impl.LogService;
import com.jmal.clouddisk.service.impl.RoleService;
import com.jmal.clouddisk.service.impl.UserServiceImpl;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.HashUtil;
import com.jmal.clouddisk.util.PasswordHash;
import com.jmal.clouddisk.webdav.resource.LocalFileResource;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.valves.RemoteIpValve;
import org.apache.catalina.webresources.CachedResource;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebdavTomcatTest {

    @TempDir
    Path temp;

    @Test
    void normalSameOwnerDavWorksThroughTomcatWithCustomMapping() throws Exception {
        String owner = "webdav-local-test";
        String password = "local-test-password";
        Path root = Files.createDirectory(temp.resolve("storage"));
        Path tenantRoot = Files.createDirectory(root.resolve(owner));
        Path docBase = Files.createDirectory(temp.resolve("docBase"));
        FileProperties properties = new FileProperties();
        properties.setRootDir(root.toString());
        properties.setWebDavPrefix("remote/dav");

        UserServiceImpl users = mock(UserServiceImpl.class);
        when(users.getHashPasswordUserName(owner)).thenReturn(PasswordHash.createHash(password));
        RoleService roles = mock(RoleService.class);
        when(roles.getAuthorities(owner)).thenReturn(List.of("cloud:file:delete"));
        IFileService index = mock(IFileService.class);
        MyWebdavServlet servlet = new MyWebdavServlet(properties, provider(index));
        WebdavAuthenticator authenticator = new WebdavAuthenticator(provider(mock(LogService.class)));
        MyRealm realm = new MyRealm(provider(users), provider(roles));
        String auth = "Basic " + Base64.getEncoder().encodeToString((owner + ':' + password).getBytes(StandardCharsets.UTF_8));

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(temp.resolve("tomcat").toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        RemoteIpValve proxy = new RemoteIpValve();
        proxy.setProtocolHeader("X-Forwarded-Proto");
        proxy.setPortHeader("X-Forwarded-Port");
        tomcat.getEngine().getPipeline().addValve(proxy);
        Context context = tomcat.addContext("/example", docBase.toString());
        new MyTomcatContextCustomizer(properties, authenticator, realm).customize(context);
        Wrapper wrapper = Tomcat.addServlet(context, "dav-test", servlet);
        wrapper.addInitParameter("readonly", "false");
        wrapper.addInitParameter("listings", "true");
        context.addServletMappingDecoded(properties.getWebDavPrefixPath() + "/*", "dav-test");
        Tomcat.addServlet(context, "other-route", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                response.getWriter().write("OK");
            }
        });
        context.addServletMappingDecoded("/live", "other-route");

        try {
            tomcat.start();
            String origin = "http://127.0.0.1:" + tomcat.getConnector().getLocalPort();
            String prefix = "/example/remote/dav/" + owner + '/';
            String initial = prefix + "%E4%B8%AD%E6%96%87%20100%25.txt";
            String target = prefix + "copy%20target.txt";
            String renamed = prefix + "renamed%20target.txt";
            try (HttpClient client = HttpClient.newHttpClient()) {
                assertEquals("OK", send(client, origin + "/example/live", "GET", null, null, null).body());
                HttpResponse<String> challenge = send(client, origin + initial, "GET", null, null, null);
                assertEquals(401, challenge.statusCode());
                assertTrue(challenge.headers().firstValue("WWW-Authenticate").orElseThrow().startsWith("Basic realm="));

                assertEquals(201, send(client, origin + initial, "PUT", auth, "same tenant", null).statusCode());
                assertEquals("same tenant", send(client, origin + initial, "GET", auth, null, null).body());
                assertEquals(201, send(client, origin + initial, "COPY", auth, null, target).statusCode());
                assertEquals("same tenant", Files.readString(tenantRoot.resolve("copy target.txt")));
                assertEquals(201, send(client, origin + target, "MOVE", auth, null, origin + renamed).statusCode());
                assertFalse(Files.exists(tenantRoot.resolve("copy target.txt")));
                assertEquals("same tenant", Files.readString(tenantRoot.resolve("renamed target.txt")));
                verify(index).deleteFile(owner, tenantRoot.resolve("copy target.txt").toFile());
                verify(index).createFile(owner, tenantRoot.resolve("renamed target.txt").toFile());

                // An ordinary same-owner MOVE via a TLS-terminating trusted proxy: compare the
                // absolute Destination against the public scheme and port, not the connector socket.
                HttpRequest forwardedMove = HttpRequest.newBuilder(URI.create(origin + renamed))
                        .method("MOVE", HttpRequest.BodyPublishers.noBody())
                        .header("Authorization", auth)
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Port", "8443")
                        .header("Destination", "https://127.0.0.1:8443" + initial)
                        .build();
                assertEquals(204, client.send(forwardedMove, HttpResponse.BodyHandlers.discarding()).statusCode());
                assertFalse(Files.exists(tenantRoot.resolve("renamed target.txt")));
                assertEquals("same tenant", send(client, origin + initial, "GET", auth, null, null).body());
                verify(index).deleteFile(owner, tenantRoot.resolve("renamed target.txt").toFile());
                verify(index, times(2)).createFile(owner, tenantRoot.resolve("中文 100%.txt").toFile());
                assertEquals(204, send(client, origin + initial, "DELETE", auth, null, null).statusCode());
            }
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    @Test
    void ossDigestIsSharedByDavPropertiesAndHttpConditions() throws Exception {
        String owner = "webdav-etag-test";
        String mount = "/" + owner + "/oss";
        String key = "object.txt";
        String digest = "900150983cd24fb0d6963f7d28e17f72";
        String strong = '"' + digest + '"';
        Date modified = new Date(1_700_000_000_000L);
        String weak = "W/\"3-" + modified.getTime() + '"';
        FileInfo original = new FileInfo(key, strong, 3, modified);
        FileInfo changed = new FileInfo(key, "4ed9407630eb1000c0f6b63842defa7d", 3, modified);
        AtomicReference<FileInfo> cached = new AtomicReference<>(original);
        IOssService.ObjectHead originalHead = new IOssService.ObjectHead(key, 3, null, strong, modified.toInstant());
        IOssService.ObjectHead changedHead = new IOssService.ObjectHead(key, 3, null, changed.getETag(), modified.toInstant());
        AtomicReference<IOssService.ObjectHead> currentHead = new AtomicReference<>(originalHead);
        IOssService oss = mock(IOssService.class);
        when(oss.getFileInfo(key)).thenAnswer(invocation -> cached.get());
        when(oss.headObject(key)).thenAnswer(invocation -> currentHead.get());
        AbstractOssObject object = mock(AbstractOssObject.class);
        when(object.getFileInfo()).thenReturn(original);
        when(object.getInputStream()).thenAnswer(invocation -> new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)));
        when(oss.getObjectCache(key)).thenReturn(object);
        when(oss.write(any(), eq(mount), eq(key))).thenReturn(true);
        AbstractOssObject range = mock(AbstractOssObject.class);
        when(range.getFileInfo()).thenReturn(original);
        when(range.getInputStream()).thenAnswer(invocation -> new ByteArrayInputStream(new byte[]{'b'}));
        when(oss.getAbstractOssObject(key, 1L, 1L)).thenReturn(range);

        BucketInfo bucket = new BucketInfo();
        bucket.setUsername(owner);
        bucket.setFolderName("oss");
        new OssConfigService(null, null, null, null, null, null, null).setOssServiceMap(mount, oss);
        CaffeineUtil.setOssDiameterPrefixCache(mount, bucket);
        Path root = Files.createDirectory(temp.resolve("storage"));
        Path staging = Files.createDirectories(root.resolve(owner).resolve("oss")).resolve(key);
        Path local = Files.writeString(root.resolve(owner).resolve("local.bin"), "abc");
        FileProperties properties = new FileProperties();
        properties.setRootDir(root.toString());
        properties.setWebDavPrefix("remote/dav");
        String password = "test-password";
        UserServiceImpl users = mock(UserServiceImpl.class);
        when(users.getHashPasswordUserName(owner)).thenReturn(PasswordHash.createHash(password));
        RoleService roles = mock(RoleService.class);
        when(roles.getAuthorities(owner)).thenReturn(List.of("cloud:file:delete"));
        String auth = "Basic " + Base64.getEncoder().encodeToString((owner + ':' + password).getBytes(StandardCharsets.UTF_8));
        WebdavAuthenticator authenticator = new WebdavAuthenticator(provider(mock(LogService.class)));
        MyRealm realm = new MyRealm(provider(users), provider(roles));

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(temp.resolve("tomcat").toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        tomcat.getConnector().setProperty("compression", "1");
        Context context = tomcat.addContext("", Files.createDirectory(temp.resolve("docBase")).toString());
        context.addMimeMapping("txt", "text/plain");
        addEncodingTestFilter(context);
        new MyTomcatContextCustomizer(properties, authenticator, realm).customize(context);
        MyWebdavServlet servlet = new MyWebdavServlet(properties, provider(mock(IFileService.class)));
        Wrapper wrapper = Tomcat.addServlet(context, "dav-test", servlet);
        wrapper.addInitParameter("readonly", "false");
        wrapper.addInitParameter("listings", "true");
        wrapper.addInitParameter("sendfileSize", "1");
        context.addServletMappingDecoded(properties.getWebDavPrefixPath() + "/*", "dav-test");

        try {
            tomcat.start();
            String base = "http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + properties.getWebDavPrefixPath();
            String url = base + mount + '/' + key;
            try (HttpClient client = HttpClient.newHttpClient()) {
                String propfind = """
                        <D:propfind xmlns:D="DAV:"><D:prop><D:getetag/></D:prop></D:propfind>
                        """;
                HttpResponse<String> head = dav(client, url, "HEAD", auth, null, Map.of());
                assertEquals(200, head.statusCode());
                assertEquals(strong, etag(head));
                HttpResponse<String> props = dav(client, url, "PROPFIND", auth, propfind, Map.of("Depth", "0"));
                assertEquals(207, props.statusCode());
                assertTrue(props.body().contains("<D:getetag>" + strong + "</D:getetag>"), props::body);
                assertEquals(412, dav(client, url, "PROPFIND", auth, propfind,
                        Map.of("Depth", "0", "If-Match", "W/" + strong)).statusCode());
                HttpResponse<String> notModified = dav(client, url, "GET", auth, null, Map.of("If-None-Match", "W/" + strong));
                assertEquals(304, notModified.statusCode());
                assertEquals(strong, etag(notModified));
                verify(oss, never()).getObjectCache(anyString());

                HttpResponse<String> get = dav(client, url, "GET", auth, null, Map.of("If-Match", strong, "Accept-Encoding", "gzip"));
                assertEquals(200, get.statusCode());
                assertEquals(strong, etag(get));
                assertEquals("abc", get.body());
                assertTrue(get.headers().firstValue("Content-Encoding").isEmpty());
                HttpResponse<String> converted = dav(client, url, "GET", auth, null, Map.of("X-Test-Change-Encoding", "true"));
                assertEquals(200, converted.statusCode());
                assertEquals(weak, etag(converted));
                assertEquals("abc", converted.body());
                assertEquals(412, dav(client, url, "GET", auth, null,
                        Map.of("X-Test-Change-Encoding", "true", "If-Match", strong)).statusCode());
                assertEquals(412, dav(client, url, "PUT", auth, "abc", Map.of("If-Match", "W/" + strong)).statusCode());
                verify(oss, never()).write(any(), anyString(), anyString());
                assertEquals(204, dav(client, url, "PUT", auth, "abc", Map.of("If-Match", strong)).statusCode());
                HttpResponse<String> partial = dav(client, url, "GET", auth, null,
                        Map.of("If-Range", strong, "Range", "bytes=1-1"));
                assertEquals(206, partial.statusCode());
                assertEquals(strong, etag(partial));
                assertEquals("b", partial.body());

                currentHead.set(changedHead);
                assertEquals(weak, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                assertEquals(412, dav(client, url, "PUT", auth, "abc", Map.of("If-Match", strong)).statusCode());
                cached.set(changed);
                assertEquals('"' + changed.getETag() + '"', etag(dav(client, url, "HEAD", auth, null, Map.of())));
                cached.set(original);
                currentHead.set(new IOssService.ObjectHead(key + ".bak", 3, null, strong, modified.toInstant()));
                assertEquals(weak, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                currentHead.set(new IOssService.ObjectHead(key, 3, null, strong, modified.toInstant().plusSeconds(1)));
                assertEquals(weak, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                currentHead.set(new IOssService.ObjectHead(key, 3, null));
                assertEquals(weak, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                currentHead.set(null);
                assertEquals(weak, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                currentHead.set(originalHead);
                Files.writeString(staging, "xyz");
                assertEquals(weak, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                Files.delete(staging);
                cached.set(new FileInfo(key, null, 3, modified));
                assertEquals(weak, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                cached.set(new FileInfo(key, digest + "-2", 3, modified));
                assertEquals(weak, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                cached.set(original);
                // S3's separately fetched HEAD may still describe the old object.
                when(object.getInputStream()).thenAnswer(invocation -> new ResponseInputStream<>(
                        GetObjectResponse.builder().eTag(changed.getETag()).build(),
                        new ByteArrayInputStream("def".getBytes(StandardCharsets.UTF_8)), Duration.ZERO));
                HttpResponse<String> changedDuringGet = dav(client, url, "GET", auth, null, Map.of());
                assertEquals(503, changedDuringGet.statusCode());
                assertTrue(changedDuringGet.headers().firstValue("ETag").isEmpty());

                String localUrl = base + '/' + owner + "/local.bin";
                String localWeak = "W/\"3-" + local.toFile().lastModified() + '"';
                assertEquals(localWeak, etag(dav(client, localUrl, "GET", auth, null, Map.of())));
                assertEquals(localWeak, etag(dav(client, localUrl, "HEAD", auth, null, Map.of())));
                assertTrue(dav(client, localUrl, "PROPFIND", auth, propfind, Map.of("Depth", "0")).body().contains(localWeak));
                assertEquals(412, dav(client, localUrl, "DELETE", auth, null, Map.of("If-Match", localWeak)).statusCode());
                assertTrue(Files.exists(local));
                verify(oss, atLeastOnce()).headObject(key);
                verify(oss, never()).getAllObjectsWithPrefix(anyString());
            }
        } finally {
            tomcat.stop();
            tomcat.destroy();
            CaffeineUtil.removeOssDiameterPrefixCache(mount);
            ((Map<?, ?>) ReflectionTestUtils.getField(OssConfigService.class, "OSS_SERVICE_MAP")).remove(mount);
        }
    }

    @Test
    void localCompatibilityETagsRequireAllowlistedTextSmallerThanOneMebibyte() throws Exception {
        String owner = "webdav-local-etag-test";
        String password = "test-password";
        Path root = Files.createDirectory(temp.resolve("storage"));
        Path tenant = Files.createDirectory(root.resolve(owner));
        Path module = Files.writeString(tenant.resolve("proxy.SgMoDuLe"), "abc");
        int limit = 1024 * 1024;
        Path below = Files.writeString(tenant.resolve("below.txt"), "x".repeat(limit - 1));
        Path boundary = Files.writeString(tenant.resolve("at.txt"), "x".repeat(limit));
        Path larger = Files.writeString(tenant.resolve("above.txt"), "x".repeat(limit + 1));
        Path html = Files.writeString(tenant.resolve("index.html"), "<p>abc</p>");
        Path image = Files.write(tenant.resolve("image.png"), new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        FileProperties properties = new FileProperties();
        properties.setRootDir(root.toString());
        properties.setWebDavPrefix("remote/dav");
        UserServiceImpl users = mock(UserServiceImpl.class);
        when(users.getHashPasswordUserName(owner)).thenReturn(PasswordHash.createHash(password));
        RoleService roles = mock(RoleService.class);
        when(roles.getAuthorities(owner)).thenReturn(List.of("cloud:file:delete"));
        String auth = "Basic " + Base64.getEncoder().encodeToString((owner + ':' + password).getBytes(StandardCharsets.UTF_8));

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(temp.resolve("tomcat").toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        Context context = tomcat.addContext("", Files.createDirectory(temp.resolve("docBase")).toString());
        context.addMimeMapping("sgmodule", "text/plain");
        addEncodingTestFilter(context);
        new MyTomcatContextCustomizer(properties, new WebdavAuthenticator(provider(mock(LogService.class))),
                new MyRealm(provider(users), provider(roles))).customize(context);
        MyWebdavServlet servlet = new MyWebdavServlet(properties, provider(mock(IFileService.class)));
        Wrapper wrapper = Tomcat.addServlet(context, "dav-test", servlet);
        wrapper.addInitParameter("readonly", "false");
        wrapper.addInitParameter("listings", "true");
        context.addServletMappingDecoded(properties.getWebDavPrefixPath() + "/*", "dav-test");

        try {
            tomcat.start();
            String base = "http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + properties.getWebDavPrefixPath()
                    + '/' + owner + '/';
            String url = base + module.getFileName();
            assertInstanceOf(LocalFileResource.class, context.getResources().getResource('/' + owner + '/' + module.getFileName()));
            assertInstanceOf(CachedResource.class, context.getResources().getResource('/' + owner + '/' + larger.getFileName()));
            try (HttpClient client = HttpClient.newHttpClient()) {
                String tag = '"' + HashUtil.fileEtag(module.toFile()) + '"';
                assertEquals(tag, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                HttpResponse<String> get = dav(client, url, "GET", auth, null, Map.of("If-Match", tag));
                assertEquals(200, get.statusCode());
                assertEquals(tag, etag(get));
                assertEquals("abc", get.body());
                HttpResponse<String> props = dav(client, url, "PROPFIND", auth, null, Map.of("Depth", "0", "If-Match", tag));
                assertEquals(207, props.statusCode());
                assertTrue(props.body().contains("<D:getetag>" + tag + "</D:getetag>"), props::body);
                assertEquals(412, dav(client, url, "HEAD", auth, null, Map.of("If-Match", "W/" + tag)).statusCode());
                HttpResponse<String> notModified = dav(client, url, "GET", auth, null, Map.of("If-None-Match", "W/" + tag));
                assertEquals(304, notModified.statusCode());
                assertEquals(tag, etag(notModified));
                HttpResponse<String> partial = dav(client, url, "GET", auth, null, Map.of("If-Range", tag, "Range", "bytes=1-1"));
                assertEquals(206, partial.statusCode());
                assertEquals(tag, etag(partial));
                assertEquals("b", partial.body());
                HttpResponse<String> converted = dav(client, url, "GET", auth, null, Map.of("X-Test-Change-Encoding", "true"));
                assertEquals(weakTag(module), etag(converted));
                assertEquals("abc", converted.body());

                assertEquals('"' + HashUtil.fileEtag(below.toFile()) + '"',
                        etag(dav(client, base + below.getFileName(), "HEAD", auth, null, Map.of())));
                for (Path file : List.of(boundary, larger, html, image)) {
                    String fallbackUrl = base + file.getFileName();
                    String weak = weakTag(file);
                    assertEquals(weak, etag(dav(client, fallbackUrl, "HEAD", auth, null, Map.of())));
                    assertTrue(dav(client, fallbackUrl, "PROPFIND", auth, null, Map.of("Depth", "0"))
                            .body().contains("<D:getetag>" + weak + "</D:getetag>"));
                }

                FileTime nextTime = FileTime.fromMillis(module.toFile().lastModified() + 5_000);
                Files.writeString(module, "def");
                Files.setLastModifiedTime(module, nextTime);
                assertEquals(412, dav(client, url, "PUT", auth, "ghi", Map.of("If-Match", tag)).statusCode());
                assertEquals("def", Files.readString(module));
                String current = '"' + HashUtil.fileEtag(module.toFile()) + '"';
                assertNotEquals(tag, current);
                assertEquals(current, etag(dav(client, url, "HEAD", auth, null, Map.of())));
                assertEquals(204, dav(client, url, "PUT", auth, "ghi", Map.of("If-Match", current)).statusCode());
            }
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    private static String weakTag(Path file) throws IOException {
        return "W/\"" + Files.size(file) + '-' + file.toFile().lastModified() + '"';
    }

    private static void addEncodingTestFilter(Context context) {
        FilterDef filter = new FilterDef();
        filter.setFilterName("encoding-test");
        filter.setFilter((request, response, chain) -> {
            if (((HttpServletRequest) request).getHeader("X-Test-Change-Encoding") != null) {
                response.setCharacterEncoding("UTF-16LE");
            }
            chain.doFilter(request, response);
        });
        context.addFilterDef(filter);
        FilterMap filterMap = new FilterMap();
        filterMap.setFilterName(filter.getFilterName());
        filterMap.addURLPattern("/*");
        context.addFilterMap(filterMap);
    }

    private static String etag(HttpResponse<?> response) {
        return response.headers().firstValue("ETag").orElseThrow();
    }

    private static HttpResponse<String> dav(HttpClient client, String address, String method, String auth,
                                          String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(address))
                .header("Authorization", auth)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }

    private static HttpResponse<String> send(HttpClient client, String address, String method, String auth,
                                             String body, String destination) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(address))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (auth != null) {
            request.header("Authorization", auth);
        }
        if (destination != null) {
            request.header("Destination", destination);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
