package com.jmal.clouddisk.util;

import com.jmal.clouddisk.exception.CommonException;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CompressExtractionSafetyTest {

    @TempDir Path temp;

    @Test
    void extractsAndPreviewsOrdinaryZipEntries() throws Exception {
        require7z();
        Path root = temp.toRealPath();
        Path archive = root.resolve("ordinary.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("notes/example.txt"));
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
        }
        Path output = root.resolve("unpacked");
        CompressUtils.decompress(archive.toString(), output.toString(), true);
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(output.resolve("notes/example.txt")));
        Path preview = root.resolve("preview");
        CompressUtils.decompress(archive.toString(), preview.toString(), false);
        assertEquals(0, Files.size(preview.resolve("notes/example.txt")));
    }

    @Test
    void rejectsArchiveLinkEntriesInBothPreviewAndExtraction() throws Exception {
        require7z();
        Path root = temp.toRealPath();
        Path archive = root.resolve("links.tar");
        try (var tar = new TarArchiveOutputStream(Files.newOutputStream(archive))) {
            for (byte type : new byte[]{TarConstants.LF_SYMLINK, TarConstants.LF_LINK}) {
                var entry = new TarArchiveEntry("link-" + type, type);
                entry.setLinkName("entry.txt");
                tar.putArchiveEntry(entry);
                tar.closeArchiveEntry();
            }
        }
        for (boolean write : new boolean[]{false, true}) {
            Path output = root.resolve("directory-" + write);
            assertThrows(IOException.class, () -> CompressUtils.decompress(archive.toString(), output.toString(), write));
            assertFalse(Files.exists(output));
        }
    }

    private static void require7z() throws InterruptedException {
        try {
            CompressUtils.executeCommand(new ProcessBuilder("7z", "i"));
        } catch (IOException e) {
            assumeTrue(false, "7z is required for the archive integration check");
        }
    }

    @Test
    void nonzeroExitCannotPublishPartialFilesOrLinks() throws Exception {
        Path root = temp.toRealPath();
        Path original = Files.writeString(root.resolve("original"), "untouched");
        Path destination = Files.createDirectory(root.resolve("destination"));
        Files.writeString(destination.resolve("keep.txt"), "keep");
        AtomicReference<Path> stagingPath = new AtomicReference<>();

        assertThrows(IOException.class, () -> CompressUtils.stageExtraction(destination, stage -> {
            stagingPath.set(stage);
            Files.createSymbolicLink(stage.resolve("link"), original);
            Files.writeString(stage.resolve("partial.txt"), "partial");
            CompressUtils.executeCommand(new ProcessBuilder("/bin/sh", "-c", "exit 3"));
        }));
        assertFalse(Files.exists(stagingPath.get()));
        assertFalse(Files.exists(destination.resolve("link")));
        assertFalse(Files.exists(destination.resolve("partial.txt")));
        assertEquals("untouched", Files.readString(original));
        assertEquals("keep", Files.readString(destination.resolve("keep.txt")));
    }

    @Test
    void interruptedExtractionTerminatesBeforeStagingIsRemoved() throws Exception {
        Path root = temp.toRealPath();
        Path output = root.resolve("destination");
        AtomicReference<Path> stagingPath = new AtomicReference<>();
        try {
            assertThrows(InterruptedException.class, () -> CompressUtils.stageExtraction(output, stage -> {
                stagingPath.set(stage);
                Files.createSymbolicLink(stage.resolve("dangling"), root.resolve("missing"));
                Thread.currentThread().interrupt();
                CompressUtils.executeCommand(new ProcessBuilder("/bin/sleep", "30"));
            }));
        } finally {
            Thread.interrupted();
        }
        assertFalse(Files.exists(stagingPath.get()));
        assertFalse(Files.exists(output));
    }

    @Test
    void validationRejectsStagedLinksAndPreservesExistingDestinationLinks() throws Exception {
        Path root = temp.toRealPath();
        Path outside = Files.writeString(root.resolve("outside.txt"), "preserved");
        Path output = Files.createDirectory(root.resolve("destination"));
        Path existingLink = Files.createSymbolicLink(output.resolve("preexisting.txt"), outside);
        AtomicReference<Path> stagingPath = new AtomicReference<>();
        for (boolean hardLink : new boolean[]{false, true}) {
            assertThrows(IOException.class, () -> CompressUtils.stageExtraction(output, stage -> {
                stagingPath.set(stage);
                Files.writeString(stage.resolve("ordinary.txt"), "new");
                if (hardLink) {
                    Files.createLink(stage.resolve("link"), outside);
                } else {
                    Files.createSymbolicLink(stage.resolve("link"), outside);
                }
            }));
            assertFalse(Files.exists(stagingPath.get()));
            assertFalse(Files.exists(output.resolve("ordinary.txt")));
        }
        assertThrows(CommonException.class, () -> CompressUtils.stageExtraction(output,
                stage -> Files.writeString(stage.resolve("preexisting.txt"), "new")));

        assertTrue(Files.isSymbolicLink(existingLink));
        assertEquals("preserved", Files.readString(outside));
    }

    @Test
    void successfulPublicationSkipsExistingFiles() throws Exception {
        Path output = Files.createDirectory(temp.toRealPath().resolve("destination"));
        Path existing = Files.writeString(output.resolve("existing.txt"), "old");
        CompressUtils.stageExtraction(output, stage -> {
            Files.writeString(stage.resolve("existing.txt"), "new");
            Path folder = Files.createDirectory(stage.resolve("folder"));
            Files.writeString(folder.resolve("added.txt"), "added");
        });
        assertEquals("old", Files.readString(existing));
        assertEquals("added", Files.readString(output.resolve("folder/added.txt")));
    }
}
