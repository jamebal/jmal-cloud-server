package com.jmal.clouddisk.ocr;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OcrImageDownloaderTest {

    private static final String HOST = "image.example";
    private static final InetAddress PUBLIC = InetAddress.ofLiteral("93.184.216.34");
    private static final InetAddress LOOPBACK = InetAddress.ofLiteral("127.0.0.1");

    @TempDir
    private Path directory;
    private final List<InetSocketAddress> connections = new ArrayList<>();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"png", "jpeg", "gif", "bmp"})
    void connectsToTheValidatedAddressAndNormalizesContentByBytes(String format) throws Exception {
        byte[] image = image(format);
        byte[] trailing = "trailing data".getBytes(StandardCharsets.UTF_8);
        var hostHeader = new AtomicReference<String>();
        startServer(exchange -> {
            hostHeader.set(exchange.getRequestHeaders().getFirst("Host"));
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, image.length + trailing.length);
            try (exchange) {
                exchange.getResponseBody().write(image);
                exchange.getResponseBody().write(trailing);
            }
        });
        var lookups = new ArrayList<String>();
        var downloader = new OcrImageDownloader(host -> {
            lookups.add(host);
            return lookups.size() == 1 ? List.of(PUBLIC) : List.of(LOOPBACK);
        }, this::loopbackTransport);

        Path destination = directory.resolve("result.png");
        downloader.download(url("http", "/image"), destination);

        assertEquals(List.of(HOST), lookups);
        assertEquals(List.of(new InetSocketAddress(PUBLIC, port())), connections);
        assertEquals(HOST + ":" + port(), hostHeader.get());
        byte[] normalized = Files.readAllBytes(destination);
        assertArrayEquals(new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10},
                Arrays.copyOf(normalized, 8));
        assertFalse(new String(normalized, StandardCharsets.ISO_8859_1).contains("trailing data"));
        assertEquals(3, ImageIO.read(destination.toFile()).getWidth());

        assertStatus(HttpStatus.FORBIDDEN, () -> downloader.download(url("http", "/image"), destination));
        assertEquals(List.of(HOST, HOST), lookups);
        assertEquals(1, connections.size());
        try (var files = Files.list(directory)) {
            assertEquals(List.of(destination), files.toList());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mixedPublicAndPrivateDnsAnswersFailBeforeOpeningAnySocket(boolean privateFirst) {
        var downloader = new OcrImageDownloader(host -> privateFirst ? List.of(LOOPBACK, PUBLIC)
                : List.of(PUBLIC, InetAddress.ofLiteral("fd00::1")),
                () -> fail("A mixed DNS answer must not open a socket"));

        assertStatus(HttpStatus.FORBIDDEN,
                () -> downloader.download("http://" + HOST + "/image", directory.resolve("result.png")));
        assertEmptyDirectory();
    }

    @Test
    void fallsBackToAnotherAddressFromTheSameValidatedDnsAnswer() throws Exception {
        byte[] image = image("png");
        startServer(exchange -> {
            exchange.sendResponseHeaders(200, image.length);
            try (exchange) {
                exchange.getResponseBody().write(image);
            }
        });
        InetAddress ipv6 = InetAddress.ofLiteral("2606:4700::1111");
        var lookups = new AtomicInteger();
        var downloader = new OcrImageDownloader(host -> {
            assertEquals(1, lookups.incrementAndGet());
            return List.of(ipv6, PUBLIC);
        }, this::loopbackTransport);

        Path destination = directory.resolve("result.png");
        downloader.download(url("http", "/image"), destination);

        assertEquals(List.of(new InetSocketAddress(ipv6, port()), new InetSocketAddress(PUBLIC, port())), connections);
        assertEquals(3, ImageIO.read(destination.toFile()).getWidth());
    }

    @Test
    void connectsToAPublicLiteralWithoutResolvingIt() throws Exception {
        byte[] image = image("png");
        startServer(exchange -> {
            exchange.sendResponseHeaders(200, image.length);
            try (exchange) {
                exchange.getResponseBody().write(image);
            }
        });
        var downloader = new OcrImageDownloader(host -> fail("IP literals use no DNS lookup"), this::loopbackTransport);

        downloader.download("http://" + PUBLIC.getHostAddress() + ":" + port() + "/image", directory.resolve("result.png"));

        assertEquals(List.of(new InetSocketAddress(PUBLIC, port())), connections);
    }

    @Test
    @ResourceLock("java.net.ProxySelector")
    void ignoresTheGlobalProxyAndDoesNotFollowRedirects() throws Exception {
        var unexpectedTarget = new AtomicInteger();
        startServer(exchange -> {
            if ("/redirect".equals(exchange.getRequestURI().getPath())) {
                exchange.getResponseHeaders().set("Location", "/target");
                exchange.sendResponseHeaders(302, -1);
            } else {
                unexpectedTarget.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });
        ProxySelector previous = ProxySelector.getDefault();
        try {
            ProxySelector.setDefault(new ProxySelector() {
                @Override
                public List<Proxy> select(URI uri) {
                    return fail("The HTTP client must not consult the global proxy");
                }

                @Override
                public void connectFailed(URI uri, SocketAddress address, IOException error) {
                    fail("The HTTP client must not connect to a proxy");
                }
            });
            assertStatus(HttpStatus.FORBIDDEN, () -> downloader().download(url("http", "/redirect"),
                    directory.resolve("result.png")));
        } finally {
            ProxySelector.setDefault(previous);
        }
        assertEquals(0, unexpectedTarget.get());
        assertEquals(List.of(new InetSocketAddress(PUBLIC, port())), connections);
        assertEmptyDirectory();
    }

    @Test
    void rejectsUntrustedTlsCertificateOnTheValidatedAddress() throws Exception {
        Path storePath = directory.resolve("server.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-keyalg", "RSA", "-alias", "test", "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST,
                "-keystore", storePath.toString(), "-storepass", "not-a-secret", "-noprompt")
                .redirectErrorStream(true).start();
        try {
            assertTrue(keytool.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, keytool.exitValue(), new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            keytool.destroyForcibly();
        }
        char[] password = "not-a-secret".toCharArray();
        KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManager.init(KeyStore.getInstance(storePath.toFile(), password), password);
        Files.delete(storePath);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keyManager.getKeyManagers(), null, null);
        HttpsServer https = HttpsServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
        server = https;
        https.setHttpsConfigurator(new HttpsConfigurator(tls));
        https.start();

        assertThrows(SSLHandshakeException.class, () -> downloader().download(url("https", "/image"),
                directory.resolve("result.png")));
        assertEquals(List.of(new InetSocketAddress(PUBLIC, port())), connections);
        assertEmptyDirectory();
    }

    @Test
    void rejectsPlaylistsAndCorruptImagesDespiteImageContentType() throws Exception {
        byte[] playlist = "#EXTM3U\n#EXT-X-VERSION:3\nsample.ts\n".getBytes(StandardCharsets.UTF_8);
        byte[] pngSignature = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
        startServer(exchange -> {
            byte[] content = "/playlist".equals(exchange.getRequestURI().getPath()) ? playlist : pngSignature;
            exchange.getResponseHeaders().set("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, content.length);
            try (exchange) {
                exchange.getResponseBody().write(content);
            }
        });
        var downloader = downloader();
        for (String path : List.of("/playlist", "/truncated")) {
            assertStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    () -> downloader.download(url("http", path), directory.resolve("result.png")));
        }
        assertEmptyDirectory();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void enforcesDownloadSizeWithAndWithoutDeclaredLength(boolean declaredLength) throws Exception {
        int length = OcrImageDownloader.MAX_DOWNLOAD_BYTES + 1;
        startServer(exchange -> {
            exchange.sendResponseHeaders(200, declaredLength ? length : 0);
            try (exchange) {
                byte[] buffer = new byte[8192];
                for (int remaining = length; remaining > 0; remaining -= buffer.length) {
                    exchange.getResponseBody().write(buffer, 0, Math.min(remaining, buffer.length));
                }
            } catch (IOException clientClosedAfterRejection) {
                // The client may close its side as soon as the size limit is exceeded.
            }
        });

        assertStatus(HttpStatus.PAYLOAD_TOO_LARGE,
                () -> downloader().download(url("http", "/image"), directory.resolve("result.png")));
        assertEmptyDirectory();
    }

    @Test
    void rejectsRasterDimensionsBeyondTheLimit() throws Exception {
        var pixels = new BufferedImage(8193, 1, BufferedImage.TYPE_INT_RGB);
        var encoded = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(pixels, "png", encoded));
        startServer(exchange -> {
            exchange.sendResponseHeaders(200, encoded.size());
            try (exchange) {
                encoded.writeTo(exchange.getResponseBody());
            }
        });

        assertStatus(HttpStatus.PAYLOAD_TOO_LARGE,
                () -> downloader().download(url("http", "/image"), directory.resolve("result.png")));
        assertEmptyDirectory();
    }

    private OcrImageDownloader downloader() {
        return new OcrImageDownloader(host -> List.of(PUBLIC), this::loopbackTransport);
    }

    private Socket loopbackTransport() {
        return new Socket(Proxy.NO_PROXY) {
            @Override
            public void connect(SocketAddress endpoint, int timeout) throws IOException {
                var remote = (InetSocketAddress) endpoint;
                connections.add(remote);
                if (!PUBLIC.equals(remote.getAddress())) {
                    throw new ConnectException("Address unavailable on the test transport");
                }
                super.connect(new InetSocketAddress(LOOPBACK, port()), timeout);
            }
        };
    }

    private void startServer(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
        server.createContext("/", handler);
        server.start();
    }

    private int port() {
        return server.getAddress().getPort();
    }

    private String url(String scheme, String path) {
        return scheme + "://" + HOST + ":" + port() + path;
    }

    private byte[] image(String format) throws IOException {
        var pixels = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
        var image = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(pixels, format, image));
        return image.toByteArray();
    }

    private void assertStatus(HttpStatus status, Executable action) {
        assertEquals(status, assertThrows(ResponseStatusException.class, action).getStatusCode());
    }

    private void assertEmptyDirectory() {
        assertDoesNotThrow(() -> {
            try (var files = Files.list(directory)) {
                assertEquals(0, files.count());
            }
        });
    }
}
