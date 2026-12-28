package com.jmal.clouddisk.ocr;

import com.jmal.clouddisk.util.SsrfProtectionUtil;
import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.ResponseBody;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.stream.FileImageInputStream;
import javax.net.SocketFactory;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Component
public class OcrImageDownloader {

    static final int MAX_DOWNLOAD_BYTES = 16 * 1024 * 1024;
    private static final int MAX_IMAGE_PIXELS = 16_000_000;
    private static final int MAX_IMAGE_SIDE = 8192;
    private static final Set<String> RASTER_FORMATS = Set.of("png", "jpeg", "gif", "bmp");

    private final OkHttpClient client;

    public OcrImageDownloader() {
        this(Dns.SYSTEM, () -> new Socket(Proxy.NO_PROXY));
    }

    OcrImageDownloader(Dns resolver, Supplier<Socket> sockets) {
        client = new OkHttpClient.Builder()
                .dns(host -> {
                    // OkHttp connects directly to these resolved addresses with the original Host/SNI.
                    List<InetAddress> addresses = List.copyOf(resolver.lookup(host));
                    if (addresses.isEmpty()) {
                        throw new UnknownHostException();
                    }
                    addresses.forEach(SsrfProtectionUtil::requirePublicAddress);
                    return addresses;
                })
                .proxy(Proxy.NO_PROXY)
                .socketFactory(new DirectSocketFactory(sockets))
                .followRedirects(false)
                .followSslRedirects(false)
                .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                .connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(5))
                .callTimeout(Duration.ofSeconds(20))
                .build();
    }

    public void download(String fileUrl, Path destination) throws IOException {
        Request request = new Request.Builder()
                .url(SsrfProtectionUtil.parseUrl(fileUrl))
                .header("Accept-Encoding", "identity")
                .build();

        Path downloaded = Files.createTempFile(destination.getParent(), "ocr-", ".download");
        try {
            try (var response = client.newCall(request).execute()) {
                if (response.isRedirect()) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                }
                ResponseBody body = response.body();
                if (!response.isSuccessful() || body == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
                }
                String contentEncoding = response.header("Content-Encoding", "identity");
                if (!"identity".equalsIgnoreCase(contentEncoding)) {
                    throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
                }
                copyImage(body, downloaded);
            }
            writePng(downloaded, destination);
        } finally {
            Files.deleteIfExists(downloaded);
        }
    }

    private static void copyImage(ResponseBody body, Path downloaded) throws IOException {
        if (body.contentLength() > MAX_DOWNLOAD_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        try (var input = body.byteStream(); var output = Files.newOutputStream(downloaded)) {
            byte[] buffer = new byte[8192];
            int remaining = MAX_DOWNLOAD_BYTES;
            int count;
            while ((count = input.read(buffer, 0, Math.min(remaining + 1, buffer.length))) != -1) {
                remaining -= count;
                if (remaining < 0) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
                }
                output.write(buffer, 0, count);
            }
        }
    }

    private static void writePng(Path downloaded, Path destination) throws IOException {
        BufferedImage image;
        try (var input = new FileImageInputStream(downloaded.toFile())) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
            }
            var reader = readers.next();
            try {
                if (!RASTER_FORMATS.contains(reader.getFormatName().toLowerCase(Locale.ROOT))) {
                    throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
                }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_IMAGE_SIDE || height > MAX_IMAGE_SIDE
                        || (long) width * height > MAX_IMAGE_PIXELS) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
                }
                image = reader.read(0);
            } catch (IOException | IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
            } finally {
                reader.dispose();
            }
        }
        // Give OCR a raster encoded by our writer, with no untrusted trailing data or metadata.
        try (var output = Files.newOutputStream(destination)) {
            if (!ImageIO.write(image, "png", output)) {
                throw new IOException("PNG writer is unavailable");
            }
        } finally {
            image.flush();
        }
    }

    private static final class DirectSocketFactory extends SocketFactory {

        private final Supplier<Socket> sockets;

        private DirectSocketFactory(Supplier<Socket> sockets) {
            this.sockets = sockets;
        }

        @Override
        public Socket createSocket() {
            return sockets.get();
        }

        // Only OkHttp opens the connection, using a resolved socket address.
        @Override
        public Socket createSocket(String host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress localHost, int localPort) {
            throw new UnsupportedOperationException();
        }
    }
}
