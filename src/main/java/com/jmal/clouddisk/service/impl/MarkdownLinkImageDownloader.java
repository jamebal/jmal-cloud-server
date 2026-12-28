package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnectionFactory;
import org.apache.hc.core5.http.impl.io.HttpRequestExecutor;
import org.apache.hc.core5.http.message.BasicClassicHttpRequest;
import org.apache.hc.core5.http.protocol.HttpCoreContext;
import org.springframework.stereotype.Component;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** HTTP(S) fetcher for Markdown link imports only. HttpCore handles framing, not DNS or routing. */
@Component
public class MarkdownLinkImageDownloader {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int MAX_REDIRECTS = 4;
    private static final int MAX_URL_LENGTH = 4096;
    private static final int DNS_TIMEOUT_MS = 3000;
    private static final int SOCKET_TIMEOUT_MS = 4000;
    private static final ThreadPoolExecutor DNS = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16), Thread.ofPlatform().name("markdown-image-dns-", 0).daemon().factory());
    static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("markdown-image-deadline-", 0).daemon().factory());
    private static final DefaultBHttpClientConnectionFactory HTTP = new DefaultBHttpClientConnectionFactory(
            Http1Config.custom().setMaxHeaderCount(64).setMaxLineLength(8192).build(), null);
    private static final HttpRequestExecutor HTTP_EXECUTOR = new HttpRequestExecutor();

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    private final Resolver resolver;
    private final SocketProvider socketProvider;
    private final SSLSocketFactory tlsFactory;
    private final Duration timeout;

    public MarkdownLinkImageDownloader() {
        this(InetAddress::getAllByName, () -> new Socket(Proxy.NO_PROXY), null, Duration.ofSeconds(12));
    }

    MarkdownLinkImageDownloader(Resolver resolver, SocketProvider socketProvider, SSLSocketFactory tlsFactory,
                                Duration timeout) {
        this.resolver = resolver;
        this.socketProvider = socketProvider;
        this.tlsFactory = tlsFactory;
        this.timeout = timeout;
    }

    public Download download(String value) throws IOException {
        URI current = target(value);
        String originalUrl = current.toASCIIString();
        long deadline = System.nanoTime() + timeout.toNanos();
        for (int redirects = 0; ; redirects++) {
            String host = current.getHost();
            // URI retains brackets on IPv6 literals. JSSE wants the address without them.
            if (host.startsWith("[")) {
                host = host.substring(1, host.length() - 1);
            }
            InetAddress[] addresses = resolve(host, deadline);
            if (addresses.length == 0) {
                throw forbidden();
            }
            for (InetAddress address : addresses) {
                if (!isPublic(address)) {
                    throw forbidden();
                }
            }
            Hop hop = fetch(current, host, addresses, deadline);
            if (hop.location() == null) {
                remainingMillis(deadline);
                return new Download(originalUrl, hop.bytes());
            }
            if (redirects == MAX_REDIRECTS) {
                throw new IOException("Too many image redirects");
            }
            URI next = redirect(current, hop.location());
            if (isHttps(current) && !isHttps(next)) {
                throw forbidden();
            }
            current = next;
        }
    }

    private InetAddress[] resolve(String host, long deadline) throws IOException {
        // Some native DNS lookups ignore interruption. Bound workers and queue as well as caller wait.
        FutureTask<InetAddress[]> lookup = new FutureTask<>(() -> resolver.resolve(host));
        try {
            DNS.execute(lookup);
            return lookup.get(Math.min(DNS_TIMEOUT_MS, remainingMillis(deadline)), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Image DNS lookup interrupted", e);
        } catch (ExecutionException | TimeoutException | RejectedExecutionException e) {
            throw new IOException("Image DNS lookup failed", e);
        } finally {
            lookup.cancel(true);
            DNS.remove(lookup);
        }
    }

    private Hop fetch(URI uri, String host, InetAddress[] addresses, long deadline) throws IOException {
        int port = uri.getPort() >= 0 ? uri.getPort() : isHttps(uri) ? 443 : 80;
        IOException connectFailure = null;
        for (InetAddress address : addresses) {
            try (Socket socket = socketProvider.open()) {
                var expiry = DEADLINES.schedule(() -> close(socket), remainingMillis(deadline), TimeUnit.MILLISECONDS);
                try {
                    try {
                        // The InetAddress overload is already resolved. Never reconnect using the hostname.
                        socket.connect(new InetSocketAddress(address, port),
                                Math.min(SOCKET_TIMEOUT_MS, remainingMillis(deadline)));
                    } catch (IOException e) {
                        connectFailure = e;
                        continue;
                    }
                    socket.setSoTimeout(Math.min(SOCKET_TIMEOUT_MS, remainingMillis(deadline)));
                    if (isHttps(uri)) {
                        try (SSLSocket tls = secure(socket, host, port)) {
                            return request(tls, uri);
                        }
                    }
                    return request(socket, uri);
                } finally {
                    expiry.cancel(false);
                }
            }
        }
        throw new IOException("Could not connect to image host", connectFailure);
    }

    private SSLSocket secure(Socket socket, String host, int port) throws IOException {
        SSLSocketFactory factory = tlsFactory != null ? tlsFactory : (SSLSocketFactory) SSLSocketFactory.getDefault();
        String tlsHost = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        SSLSocket tls = (SSLSocket) factory.createSocket(socket, tlsHost, port, true);
        var parameters = tls.getSSLParameters();
        // Use the original DNS name (not the pinned address) for SNI and HTTPS certificate checks.
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        if (!tlsHost.contains(":") && !tlsHost.matches("[0-9.]+")) {
            parameters.setServerNames(List.of(new SNIHostName(tlsHost)));
        }
        tls.setSSLParameters(parameters);
        tls.startHandshake();
        return tls;
    }

    private static Hop request(Socket socket, URI uri) throws IOException {
        String path = uri.getRawPath();
        String requestTarget = (path.isEmpty() ? "/" : path)
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        var request = new BasicClassicHttpRequest("GET", requestTarget);
        request.setHeader("Host", uri.getRawAuthority());
        request.setHeader("Connection", "close");
        request.setHeader("Accept-Encoding", "identity");

        // Close only the enclosing socket. Closing an unread/chunked response can drain an unbounded body.
        try {
            ClassicHttpResponse response = HTTP_EXECUTOR.execute(request, HTTP.createConnection(socket), HttpCoreContext.create());
            int status = response.getCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                Header[] locations = response.getHeaders("Location");
                if (locations.length != 1 || locations[0].getValue().isBlank()) {
                    throw new IOException("Missing or ambiguous image redirect location");
                }
                return new Hop(locations[0].getValue(), null);
            }
            HttpEntity entity = response.getEntity();
            if (status != 200 || entity == null || entity.getContentLength() > MAX_BYTES) {
                throw new IOException("Invalid image response status or length");
            }
            for (Header header : response.getHeaders("Content-Encoding")) {
                if (!"identity".equalsIgnoreCase(header.getValue())) {
                    throw new IOException("Unsupported image content encoding");
                }
            }
            byte[] bytes = entity.getContent().readNBytes(MAX_BYTES + 1);
            if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                throw new IOException("Invalid image response size");
            }
            return new Hop(null, bytes);
        } catch (HttpException e) {
            throw new IOException("Invalid HTTP response", e);
        }
    }

    private static URI redirect(URI current, String location) {
        try {
            // URI.resolve treats query-only references like empty relative paths. Preserve the full path.
            String resolved = location.startsWith("?")
                    ? current.toASCIIString().split("[?#]", 2)[0] + location
                    : current.resolve(location).toASCIIString();
            return target(resolved);
        } catch (IllegalArgumentException e) {
            throw forbidden();
        }
    }

    private static URI target(String value) {
        if (value == null || value.length() > MAX_URL_LENGTH) {
            throw forbidden();
        }
        try {
            String ascii = URI.create(value).toASCIIString();
            URI uri = URI.create(ascii);
            if (ascii.length() > MAX_URL_LENGTH || uri.getHost() == null || uri.getHost().contains("%")
                    || uri.getRawUserInfo() != null || uri.getPort() == 0 || uri.getPort() > 65535
                    || !(isHttps(uri) || "http".equalsIgnoreCase(uri.getScheme()))) {
                throw forbidden();
            }
            return uri;
        } catch (IllegalArgumentException e) {
            throw forbidden();
        }
    }

    private static boolean isHttps(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme());
    }

    static boolean isPublic(InetAddress address) {
        byte[] bytes = address.getAddress();
        int a = bytes[0] & 0xff;
        int b = bytes[1] & 0xff;
        int c = bytes[2] & 0xff;
        if (bytes.length == 4) {
            // Exclude special-purpose, documentation, private, shared, benchmark, multicast and reserved ranges.
            return a != 0 && a != 10 && a != 127 && a < 224
                    && !(a == 100 && (b & 0xc0) == 64) && !(a == 169 && b == 254)
                    && !(a == 172 && (b & 0xf0) == 16)
                    && !(a == 192 && ((b == 0 && (c == 0 || c == 2)) || (b == 31 && c == 196)
                    || (b == 52 && c == 193) || (b == 88 && c == 99) || b == 168 || (b == 175 && c == 48)))
                    && !(a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100)))
                    && !(a == 203 && b == 0 && c == 113)
                    // Azure uses this public-range virtual address for its host platform services.
                    && !(a == 168 && b == 63 && c == 129 && (bytes[3] & 0xff) == 16);
        }
        // Permit only currently allocated global unicast space; reject transition and special-use blocks within it.
        return address instanceof Inet6Address ipv6 && ipv6.getScopeId() == 0 && (a & 0xe0) == 0x20
                && !(a == 0x20 && ((b == 1 && (c <= 1 || (c == 0x0d && (bytes[3] & 0xff) == 0xb8))) || b == 2))
                && !(a == 0x26 && b == 0x20 && c == 0 && (bytes[3] & 0xff) == 0x4f && (bytes[4] & 0xff) == 0x80 && bytes[5] == 0)
                && !(a == 0x3f && b == 0xff && (c & 0xf0) == 0);
    }

    private static int remainingMillis(long deadline) throws SocketTimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new SocketTimeoutException("Image download deadline exceeded");
        }
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The caller also closes the socket on exit.
        }
    }

    private static CommonException forbidden() {
        return new CommonException(ExceptionType.ACCESS_FORBIDDEN);
    }

    @FunctionalInterface
    interface Resolver {
        InetAddress[] resolve(String host) throws IOException;
    }

    @FunctionalInterface
    interface SocketProvider {
        Socket open() throws IOException;
    }

    public record Download(String originalUrl, byte[] bytes) {}

    private record Hop(String location, byte[] bytes) {}
}
