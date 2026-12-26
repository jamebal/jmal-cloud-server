package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class MarkdownLinkImageDownloaderTest {
    private static final InetAddress PUBLIC = address("93.184.216.34");
    private static final InetAddress LOOPBACK = address("127.0.0.1");
    private static final byte[] BODY = "image bytes".getBytes(StandardCharsets.US_ASCII);
    private final List<InetAddress> dialed = new ArrayList<>();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "127.1", "10.0.0.1", "172.31.0.1", "192.168.0.1", "169.254.169.254",
            "168.63.129.16", "100.100.100.200", "192.0.0.9", "192.0.2.2", "192.88.99.2", "198.19.0.1", "198.51.100.2",
            "203.0.113.2", "224.0.0.1", "240.0.0.1", "255.255.255.255", "::", "::1", "::ffff:127.0.0.1",
            "::192.168.0.1", "fe80::1", "fc00::1", "fd00:ec2::254", "ff00::1", "64:ff9b::a9fe:a9fe",
            "2001::1", "2001:2::1", "2001:db8::1", "2002:7f00:1::1", "3fff::1"})
    void rejectsNonPublicAddresses(String value) {
        assertFalse(MarkdownLinkImageDownloader.isPublic(address(value)));
    }

    @Test
    void acceptsOrdinaryPublicIpv4AndIpv6() {
        assertTrue(MarkdownLinkImageDownloader.isPublic(PUBLIC));
        assertTrue(MarkdownLinkImageDownloader.isPublic(address("2606:4700::1111")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///image.png", "ftp://image.test/p", "//image.test/png", "http://local@image.test/",
            "http://[fe80::1%25eth0]/", "http://image.test:0/png", "http://image.test:65536/png"})
    void rejectsInvalidTargetsBeforeDns(String value) {
        var client = client(host -> fail("Unexpected lookup: " + host));
        assertForbidden(() -> client.download(value));
        assertTrue(dialed.isEmpty());
    }

    @Test
    void rejectsMixedIpv4AndIpv6AnswersBeforeConnecting() {
        var client = client(host -> new InetAddress[]{PUBLIC, address("fd00::1")});
        assertForbidden(() -> client.download("http://image.test/p"));
        assertTrue(dialed.isEmpty());
    }

    @Test
    void actualSocketUsesTheCheckedAddressAndKeepsHostAndRawTarget() throws Exception {
        var received = new AtomicReference<String>();
        start(exchange -> {
            received.set(exchange.getRequestHeaders().getFirst("Host") + " " + exchange.getRequestURI());
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=ignored.svg");
            respond(exchange, BODY);
        });
        var lookups = new AtomicInteger();
        var client = client(host -> lookups.getAndIncrement() == 0 ? publicAnswers() : new InetAddress[]{LOOPBACK});
        String url = url("http", "image.test", "/a%2Fb?path=%3F");
        var result = client.download(url);
        assertEquals(url, result.originalUrl());
        assertArrayEquals(BODY, result.bytes());
        assertEquals(1, lookups.get());
        assertEquals(List.of(PUBLIC), dialed);
        assertEquals("image.test:" + port() + " /a%2Fb?path=%3F", received.get());
    }

    @Test
    void redirectRechecksEvenTheSameHostAndRejectsRebinding() throws Exception {
        start(exchange -> redirect(exchange, "/second"));
        var lookups = new AtomicInteger();
        var client = client(host -> lookups.getAndIncrement() == 0 ? publicAnswers() : new InetAddress[]{LOOPBACK});
        assertForbidden(() -> client.download(url("http", "image.test", "/first")));
        assertEquals(2, lookups.get());
        assertEquals(List.of(PUBLIC), dialed);
    }

    @Test
    void redirectChecksEntireNewAnswerSetAndBlocksSchemeChanges() throws Exception {
        start(exchange -> redirect(exchange, exchange.getRequestURI().getPath().equals("/private")
                ? url("http", "other.test", "/image") : "file:///image.png"));
        var client = client(host -> host.equals("other.test") ? new InetAddress[]{PUBLIC, LOOPBACK} : publicAnswers());
        assertForbidden(() -> client.download(url("http", "image.test", "/private")));
        assertForbidden(() -> client.download(url("http", "image.test", "/bad-scheme")));
        assertEquals(List.of(PUBLIC, PUBLIC), dialed);
    }

    @Test
    void allowedRedirectsPreserveOriginalUrlAndResolveEachNewHost() throws Exception {
        start(exchange -> {
            switch (exchange.getRequestURI().toString()) {
                case "/start" -> redirect(exchange, "//other.test:" + port() + "/dir/image");
                case "/dir/image" -> redirect(exchange, "?size=small");
                case "/dir/image?size=small" -> respond(exchange, BODY);
                default -> throw new AssertionError(exchange.getRequestURI());
            }
        });
        var resolved = new ArrayList<String>();
        var client = client(host -> {
            resolved.add(host);
            return publicAnswers();
        });
        String original = url("http", "image.test", "/start");
        var result = client.download(original);
        assertEquals(original, result.originalUrl());
        assertArrayEquals(BODY, result.bytes());
        assertEquals(List.of("image.test", "other.test", "other.test"), resolved);
        assertEquals(List.of(PUBLIC, PUBLIC, PUBLIC), dialed);
    }

    @Test
    void stopsAtRedirectLimit() throws Exception {
        start(exchange -> redirect(exchange, "/loop"));
        assertThrows(IOException.class, () -> client(host -> publicAnswers()).download(url("http", "image.test", "/loop")));
        assertEquals(MarkdownLinkImageDownloader.MAX_REDIRECTS + 1, dialed.size());
    }

    @Test
    void capsAdvertisedAndStreamedSizesAndRejectsCompression() throws Exception {
        start(exchange -> {
            try (exchange) {
                switch (exchange.getRequestURI().getPath()) {
                    case "/advertised" -> exchange.sendResponseHeaders(200, MarkdownLinkImageDownloader.MAX_BYTES + 1L);
                    case "/encoded" -> {
                        exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                        respond(exchange, BODY);
                    }
                    case "/streamed" -> {
                        exchange.sendResponseHeaders(200, 0);
                        byte[] chunk = new byte[65536];
                        for (int i = 0; i <= MarkdownLinkImageDownloader.MAX_BYTES / chunk.length; i++) {
                            exchange.getResponseBody().write(chunk);
                        }
                    }
                    default -> fail();
                }
            }
        });
        var client = client(host -> publicAnswers());
        for (String path : List.of("/advertised", "/streamed", "/encoded")) {
            assertThrows(IOException.class, () -> client.download(url("http", "image.test", path)), path);
        }
    }

    @Test
    void totalDeadlineBoundsSlowDripResponsesAndDns() throws Exception {
        var dripStarted = new AtomicInteger();
        start(exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                for (int i = 0; i < 80; i++) {
                    exchange.getResponseBody().write('x');
                    exchange.getResponseBody().flush();
                    dripStarted.incrementAndGet();
                    try {
                        Thread.sleep(40);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        });
        Duration deadline = Duration.ofMillis(500);
        var bodyClient = new MarkdownLinkImageDownloader(host -> publicAnswers(), this::socket, null, deadline);
        assertThrows(IOException.class, () -> bodyClient.download(url("http", "image.test", "/slow")));
        assertTrue(dripStarted.get() > 0);
        var dnsClient = new MarkdownLinkImageDownloader(host -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return publicAnswers();
        }, () -> fail("DNS timeout must not open a socket"), null, deadline);
        assertThrows(IOException.class, () -> dnsClient.download("http://image.test/"));
    }

    @Test
    void httpsUsesOriginalHostnameForSniAndCertificateChecks(@TempDir Path temp) throws Exception {
        Path keystore = temp.resolve("local.p12");
        char[] password = "test-only".toCharArray();
        var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-storetype", "PKCS12", "-keystore", keystore.toString(),
                "-storepass", new String(password), "-alias", "local", "-keyalg", "EC", "-dname", "CN=image.test",
                "-ext", "SAN=dns:image.test", "-validity", "2", "-noprompt").redirectErrorStream(true).start();
        assertTrue(keytool.waitFor(8, TimeUnit.SECONDS));
        assertEquals(0, keytool.exitValue(), new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(keystore)) {
            keys.load(in, password);
        }
        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(keys, password);
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(keys);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(km.getKeyManagers(), tm.getTrustManagers(), null);
        var https = HttpsServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
        https.setHttpsConfigurator(new HttpsConfigurator(tls));
        server = https;
        var sni = new AtomicReference<SNIHostName>();
        https.createContext("/", exchange -> {
            var session = (ExtendedSSLSession) ((HttpsExchange) exchange).getSSLSession();
            sni.set((SNIHostName) session.getRequestedServerNames().getFirst());
            if (exchange.getRequestURI().getPath().equals("/downgrade")) {
                redirect(exchange, url("http", "image.test", "/image"));
            } else {
                respond(exchange, BODY);
            }
        });
        https.start();

        SSLSocketFactory factory = tls.getSocketFactory();
        var client = new MarkdownLinkImageDownloader(host -> publicAnswers(), this::socket, factory, Duration.ofSeconds(5));
        String valid = url("https", "image.test", "/image");
        assertArrayEquals(BODY, client.download(valid).bytes());
        assertEquals("image.test", sni.get().getAsciiName());
        assertThrows(SSLException.class, () -> client.download(url("https", "other.test", "/image")));
        assertThrows(SSLException.class, () -> client(host -> publicAnswers()).download(valid));
        assertForbidden(() -> client.download(url("https", "image.test", "/downgrade")));
        assertEquals(List.of(PUBLIC, PUBLIC, PUBLIC, PUBLIC), dialed);
    }

    private void start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
        server.createContext("/", handler);
        server.start();
    }

    private void redirect(HttpExchange exchange, String location) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Location", location);
            exchange.sendResponseHeaders(302, -1);
        }
    }

    private static void respond(HttpExchange exchange, byte[] body) throws IOException {
        try (exchange) {
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private int port() {
        return server.getAddress().getPort();
    }

    private String url(String scheme, String host, String path) {
        return scheme + "://" + host + ":" + port() + path;
    }

    private Socket socket() {
        // Only this test adapter maps a validated public address to the offline loopback fixture.
        return new Socket(Proxy.NO_PROXY) {
            @Override
            public void connect(SocketAddress endpoint, int timeout) throws IOException {
                var resolved = (InetSocketAddress) endpoint;
                assertFalse(resolved.isUnresolved());
                dialed.add(resolved.getAddress());
                super.connect(new InetSocketAddress(LOOPBACK, resolved.getPort()), timeout);
            }
        };
    }

    private MarkdownLinkImageDownloader client(MarkdownLinkImageDownloader.Resolver resolver) {
        return new MarkdownLinkImageDownloader(resolver, this::socket, null, Duration.ofSeconds(5));
    }

    private static InetAddress[] publicAnswers() {
        return new InetAddress[]{PUBLIC};
    }

    private static InetAddress address(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void assertForbidden(org.junit.jupiter.api.function.Executable action) {
        assertEquals(ExceptionType.ACCESS_FORBIDDEN.getCode(), assertThrows(CommonException.class, action).getCode());
    }
}
