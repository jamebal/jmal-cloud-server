package com.jmal.clouddisk.webdav;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.impl.LogService;
import com.jmal.clouddisk.service.impl.RoleService;
import com.jmal.clouddisk.service.impl.UserServiceImpl;
import com.jmal.clouddisk.util.PasswordHash;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.valves.RemoteIpValve;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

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
