package com.jmal.clouddisk.service.impl;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Reuses the application's ImageMagick runtime, but never gives it an auto-detected coder or a remote filename. */
final class MarkdownLinkImageRaster {
    private static final int MAX_OUTPUT_BYTES = 16 * 1024 * 1024;
    private static final int DECODE_SECONDS = 8;
    private static final Semaphore DECODERS = new Semaphore(4);
    private static final String POLICY = """
            <policymap>
              <policy domain="delegate" rights="none" pattern="*"/>
              <policy domain="filter" rights="none" pattern="*"/>
              <policy domain="path" rights="none" pattern="@*"/>
            </policymap>
            """;

    private MarkdownLinkImageRaster() {}

    static byte[] reencode(byte[] source) throws IOException {
        String coder = inputCoder(source);
        if (source.length > MarkdownLinkImageDownloader.MAX_BYTES || coder == null) {
            throw new IOException("Unsupported image format");
        }
        if (!DECODERS.tryAcquire()) {
            throw new IOException("Image decoder busy");
        }
        try {
            // Some ImageMagick coders spool non-seekable stdin to a temporary file. Keep that
            // scratch space private, outside user storage, and clean it even on decoder errors.
            Path scratch = Files.createTempDirectory("markdown-image-");
            try {
                Files.writeString(scratch.resolve("policy.xml"), POLICY);
                return decode(source, coder, scratch);
            } finally {
                try (var entries = Files.newDirectoryStream(scratch)) {
                    for (Path entry : entries) {
                        Files.deleteIfExists(entry);
                    }
                }
                Files.deleteIfExists(scratch);
            }
        } finally {
            DECODERS.release();
        }
    }

    private static byte[] decode(byte[] source, String coder, Path scratch) throws IOException {
        ProcessBuilder builder = new ProcessBuilder("magick", "-regard-warnings",
                "-limit", "memory", "96MiB", "-limit", "map", "0", "-limit", "disk", "0",
                "-limit", "width", "4096", "-limit", "height", "4096", "-limit", "area", "16MP",
                "-limit", "list-length", "4", "-limit", "thread", "1",
                coder + ":-", "-delete", "1--1", "-strip", "webp:-")
                .directory(scratch.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("MAGICK_TEMPORARY_PATH", scratch.toString());
        builder.environment().merge("MAGICK_CONFIGURE_PATH", scratch.toString(),
                (existing, isolated) -> existing + File.pathSeparator + isolated);
        Process process = builder.start();
        var expiry = MarkdownLinkImageDownloader.DEADLINES.schedule(() -> process.destroyForcibly(),
                DECODE_SECONDS, TimeUnit.SECONDS);
        try (var output = process.getInputStream()) {
            // Feed stdin concurrently with reading stdout so that neither pipe can deadlock the other.
            var writer = new FutureTask<Void>(() -> {
                try (var input = process.getOutputStream()) {
                    input.write(source);
                }
                return null;
            });
            Thread.ofVirtual().start(writer);
            byte[] encoded = output.readNBytes(MAX_OUTPUT_BYTES + 1);
            if (encoded.length > MAX_OUTPUT_BYTES || !isWebp(encoded)
                    || !process.waitFor(DECODE_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Invalid or oversized raster image");
            }
            writer.get(1, TimeUnit.SECONDS);
            return encoded;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Image decoder interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("Image decoder input failed", e);
        } finally {
            expiry.cancel(false);
            process.destroyForcibly();
            // Do not remove the private directory while the process can still create scratch files.
            try {
                process.waitFor(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String inputCoder(byte[] bytes) {
        if (startsWith(bytes, 0, 0x89, 'P', 'N', 'G', 13, 10, 26, 10)) {
            return "png";
        }
        if (startsWith(bytes, 0, 0xff, 0xd8, 0xff)) {
            return "jpeg";
        }
        if (startsWith(bytes, 0, 'G', 'I', 'F', '8', '7', 'a') || startsWith(bytes, 0, 'G', 'I', 'F', '8', '9', 'a')) {
            return "gif";
        }
        return isWebp(bytes) ? "webp" : null;
    }

    private static boolean isWebp(byte[] bytes) {
        return startsWith(bytes, 0, 'R', 'I', 'F', 'F') && startsWith(bytes, 8, 'W', 'E', 'B', 'P');
    }

    private static boolean startsWith(byte[] bytes, int offset, int... signature) {
        if (bytes.length < offset + signature.length) {
            return false;
        }
        for (int i = 0; i < signature.length; i++) {
            if ((bytes[offset + i] & 0xff) != signature[i]) {
                return false;
            }
        }
        return true;
    }
}
