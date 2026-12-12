package com.jmal.clouddisk.util;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static java.util.Map.entry;

/** Browser policy for bytes from user storage, not for application assets. */
public final class FileResponsePolicy {
    public static final String DECLARED_TYPE_ATTRIBUTE = FileResponsePolicy.class.getName() + ".declaredType";
    // These are explicit decoders, not broad image/*, audio/*, video/* or text/* rules.
    private static final Map<String, String> INLINE = Map.ofEntries(
            entry("avif", "image/avif"), entry("bmp", "image/bmp"), entry("gif", "image/gif"),
            entry("ico", "image/x-icon"), entry("jpeg", "image/jpeg"), entry("jpg", "image/jpeg"),
            entry("png", "image/png"), entry("webp", "image/webp"),
            entry("aac", "audio/aac"), entry("flac", "audio/flac"), entry("m4a", "audio/mp4"),
            entry("mp3", "audio/mpeg"), entry("oga", "audio/ogg"), entry("ogg", "audio/ogg"),
            entry("opus", "audio/ogg"), entry("wav", "audio/wav"),
            entry("m4v", "video/mp4"), entry("mov", "video/quicktime"), entry("mp4", "video/mp4"),
            entry("mpeg", "video/mpeg"), entry("mpg", "video/mpeg"), entry("ogv", "video/ogg"),
            entry("webm", "video/webm"), entry("pdf", "application/pdf"),
            entry("txt", "text/plain"), entry("log", "text/plain"), entry("csv", "text/plain"),
            entry("md", "text/plain"), entry("markdown", "text/plain"), entry("vtt", "text/vtt"));
    private static final Map<String, Set<String>> TYPE_ALIASES = Map.ofEntries(
            entry("image/bmp", Set.of("image/x-ms-bmp")), entry("image/x-icon", Set.of("image/vnd.microsoft.icon")),
            entry("image/jpeg", Set.of("image/pjpeg")), entry("audio/aac", Set.of("audio/mp4", "audio/x-aac")),
            entry("audio/flac", Set.of("audio/x-flac")), entry("audio/mp4", Set.of("audio/x-m4a")),
            entry("audio/ogg", Set.of("application/ogg", "audio/opus")),
            entry("audio/wav", Set.of("audio/x-wav", "audio/wave", "audio/vnd.wave")),
            entry("video/mp4", Set.of("video/x-m4v")), entry("video/ogg", Set.of("application/ogg")),
            entry("video/webm", Set.of("audio/webm")), entry("text/plain", Set.of("text/markdown", "text/csv")));

    private FileResponsePolicy() {
    }

    public static Representation stored(String filename, boolean download, String... declarations) {
        String type = INLINE.getOrDefault(extension(filename), "");
        if (type.isEmpty()) {
            return attachment(filename);
        }
        for (String declaration : declarations) {
            if (declaration != null && !declaration.isBlank()) {
                try {
                    MediaType parsed = MediaType.parseMediaType(declaration.toLowerCase(Locale.ROOT));
                    String mime = parsed.getType() + "/" + parsed.getSubtype();
                    // An untyped object is common in OSS. A substantive declaration must agree with the storage name.
                    if (!mime.equals(type) && !mime.equals(MediaType.APPLICATION_OCTET_STREAM_VALUE)
                            && !TYPE_ALIASES.getOrDefault(type, Set.of()).contains(mime)) {
                        return attachment(filename);
                    }
                } catch (IllegalArgumentException invalidType) {
                    return attachment(filename);
                }
            }
        }
        return new Representation(MediaType.parseMediaType(type), download ? filename : null, false);
    }

    public static String extension(String filename) {
        int dot = filename == null ? -1 : filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static Representation attachment(String filename) {
        return new Representation(MediaType.APPLICATION_OCTET_STREAM, filename == null ? "download" : filename, true);
    }

    public static Representation generatedRaster(MediaType mediaType) {
        return new Representation(mediaType, null, false);
    }

    /** Mark a stream that came from a preview/cover generator, not an original-file fallback. */
    public static InputStream generatedImageStream(InputStream stream) {
        return stream == null ? null : new GeneratedImageStream(stream);
    }

    public static Representation imageOrOriginal(InputStream stream, String filename, String declaration) throws IOException {
        if (!(stream instanceof GeneratedImageStream generated)) {
            return stored(filename, false, declaration);
        }
        generated.mark(12);
        byte[] signature = generated.readNBytes(12);
        generated.reset();
        // The actual raster format can differ from both the source name and the stored declaration.
        if (startsWith(signature, 0, 0x89, 'P', 'N', 'G', 13, 10, 26, 10)) {
            return generatedRaster(MediaType.IMAGE_PNG);
        }
        if (startsWith(signature, 0, 0xff, 0xd8, 0xff)) {
            return generatedRaster(MediaType.IMAGE_JPEG);
        }
        if (startsWith(signature, 0, 'G', 'I', 'F', '8')) {
            return generatedRaster(MediaType.IMAGE_GIF);
        }
        if (startsWith(signature, 0, 'R', 'I', 'F', 'F') && startsWith(signature, 8, 'W', 'E', 'B', 'P')) {
            return generatedRaster(MediaType.parseMediaType("image/webp"));
        }
        if (startsWith(signature, 4, 'f', 't', 'y', 'p', 'a', 'v', 'i', 'f')
                || startsWith(signature, 4, 'f', 't', 'y', 'p', 'a', 'v', 'i', 's')) {
            return generatedRaster(MediaType.parseMediaType("image/avif"));
        }
        if (startsWith(signature, 0, 'B', 'M')) {
            return generatedRaster(MediaType.parseMediaType("image/bmp"));
        }
        return attachment(filename);
    }

    private static boolean startsWith(byte[] bytes, int offset, int... signature) {
        if (bytes.length < offset + signature.length) {
            return false;
        }
        for (int i = 0; i < signature.length; i++) {
            if ((bytes[i + offset] & 0xff) != signature[i]) {
                return false;
            }
        }
        return true;
    }

    private static final class GeneratedImageStream extends BufferedInputStream {
        private GeneratedImageStream(InputStream stream) {
            super(stream);
        }
    }

    public static ResponseEntity<StreamingResponseBody> textStream(StreamingResponseBody body) {
        Representation text = new Representation(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8), null, false);
        return ResponseEntity.ok().headers(text.headers()).body(body);
    }

    public record Representation(MediaType type, String downloadName, boolean forcedDownload) {
        public HttpHeaders headers() {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(type);
            // Never allow scripts or same-origin privileges. Keep browser-initiated saving usable.
            headers.set("Content-Security-Policy", "sandbox allow-downloads");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.setCacheControl("no-store");
            if (downloadName != null) {
                String safeName = downloadName.replaceAll("[\\p{Cntrl}/\\\\]", "_");
                headers.setContentDisposition(ContentDisposition.attachment().filename(safeName, StandardCharsets.UTF_8).build());
            }
            return headers;
        }

        public void apply(HttpServletResponse response) {
            headers().forEach((key, values) -> response.setHeader(key, values.getFirst()));
        }
    }
}
