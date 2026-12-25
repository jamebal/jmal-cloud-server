package com.jmal.clouddisk.util;

import com.jmal.clouddisk.exception.CommonException;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CompressExtractionSafetyTest {

    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"zip", "jar"})
    void extractsAndPreviewsZipEntriesWithMultilineComments(String extension) throws Exception {
        require7z();
        Path root = temp.toRealPath();
        Path archive = root.resolve("ordinary." + extension);
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.setComment("archive comment\nsecond line");
            ZipEntry entry = new ZipEntry("notes/example.txt");
            entry.setComment("entry comment\r\nsecond line\n\nlast line");
            zip.putNextEntry(entry);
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

    @ParameterizedTest
    @ValueSource(strings = {"bzip2", "xz", "gzip"})
    void extractsAndPreviewsSingleStreamArchives(String type) throws Exception {
        require7z();
        Path root = temp.toRealPath();
        Path input = Files.writeString(root.resolve("example.txt"), "single stream");
        String extension = switch (type) {
            case "bzip2" -> ".bz2";
            case "gzip" -> ".gz";
            default -> ".xz";
        };
        Path archive = root.resolve(input.getFileName() + extension);
        CompressUtils.executeCommand(new ProcessBuilder("7z", "a", "-t" + type, archive.toString(), input.toString()));

        Path output = root.resolve("unpacked");
        CompressUtils.decompress(archive.toString(), output.toString(), true);
        assertEquals("single stream", Files.readString(output.resolve("example.txt")));
        Path preview = root.resolve("preview");
        CompressUtils.decompress(archive.toString(), preview.toString(), false);
        assertEquals(0, Files.size(preview.resolve("example.txt")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tar", "7z"})
    void extractsAndPreviewsOrdinaryArchives(String format) throws Exception {
        require7z();
        Path root = temp.toRealPath();
        Path source = Files.createDirectories(root.resolve("source/notes"));
        Files.writeString(source.resolve("example.txt"), "ordinary");
        Path archive = root.resolve("ordinary." + format);
        CompressUtils.executeCommand(new ProcessBuilder("7z", "a", "-t" + format, archive.toString(), "notes")
                .directory(source.getParent().toFile()));

        Path output = root.resolve("unpacked");
        CompressUtils.decompress(archive.toString(), output.toString(), true);
        assertEquals("ordinary", Files.readString(output.resolve("notes/example.txt")));
        Path preview = root.resolve("preview");
        CompressUtils.decompress(archive.toString(), preview.toString(), false);
        assertEquals(0, Files.size(preview.resolve("notes/example.txt")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Path = first\n\njunk\nAttributes = A_ -rw-r--r--\n",
            "Path = first\nSize = 1\n\nAttributes = A_ -rw-r--r--\n",
            "Size = 1\n",
            "Path = first\njunk\nSize = 1\n",
            "Path = first\nBad.Key = value\nSize = 1\n",
            "Path = first\nSize = 1\nPath = second\nSize = 1\n",
            "Path = first\nSize = 1\nSize = 1\n",
            "Path = first\nSize = 1\nFolder = +\nFolder = -\n",
            "Path = first\nSize = 1\nAttributes = A\nAttributes = D\n",
            "Path = first\nSize = 1\nComment = one\nComment = two\n",
            "Path = first\nComment =\n",
            "Path = first\nSize = \n",
            "Path = first\nFolder = +\nSize = \nPacked Size = \n",
            "Path = first\nFolder = +\nSize = \nModified = invalid\n",
            "Path = \nSize = 1\n"
    })
    void rejectsIncompleteAndMalformedListingRecords(String listing) {
        IOException exception = assertThrows(IOException.class, () -> inspectListing(listing));
        assertEquals("压缩文件目录格式无效", exception.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Attributes = A_ lrwxrwxrwx", "Mode = lrwxrwxrwx", "Symbolic Link = target", "Hard Link = target"})
    void rejectsALinkEvenWhenLaterAttributesLookRegular(String linkField) {
        IOException exception = assertThrows(IOException.class, () -> inspectListing(
                "Path = example.txt\nSize = 0\n" + linkField + "\nAttributes = A_ -rw-r--r--\n"));
        assertTrue(exception.getMessage().contains("链接"));
    }

    @Test
    void acceptsEmptyValuesAndACompleteRecordAtEndOfFile() throws IOException {
        inspectListing("Path = notes/example.txt\nSize = 0\nComment =\nCRC = \nHard Link =");
        assertEquals(0, Files.size(temp.resolve("notes/example.txt")));
    }

    @Test
    void acceptsAnIsoDirectoryWithoutASize() throws IOException {
        inspectListing("""
                Path = dir
                Folder = +
                Size =
                Packed Size =
                Modified = 2026-12-25 14:02:42
                Mode = drwxr-xr-x
                Symbolic Link =

                Path = dir/hello.txt
                Folder = -
                Size = 11
                Packed Size = 11
                Mode = -rw-r--r--
                Symbolic Link =
                """);
        assertTrue(Files.isDirectory(temp.resolve("dir")));
        assertTrue(Files.isRegularFile(temp.resolve("dir/hello.txt")));
    }

    @Test
    void detectsIso9660ByItsVolumeDescriptor() throws IOException {
        byte[] image = new byte[17 * 2048];
        byte[] signature = "CD001".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(signature, 0, image, 16 * 2048 + 1, signature.length);
        Path archive = Files.write(temp.resolve("disk.iso"), image);

        assertEquals("iso", DetectArchiveType.detectType(archive.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Size = 1\nPacked Size = 64\n\nSize = 1\nPacked Size = 64\n",
            "Size = 1\nPacked Size = 64\n\nPath = second\nSize = 1\n",
            "Size = 1\nPacked Size = 64\nAttributes = lrwxrwxrwx\n",
            "Size = 1\nPacked Size = 64\nMode = lrwxrwxrwx\n",
            "Size = 1\nPacked Size = 64\nSymbolic Link = target\n",
            "Size = 1\nPacked Size = 64\nHard Link = target\n"
    })
    void rejectsAdditionalRecordsAndLinksInSingleStreamListings(String listing) throws IOException {
        try (var reader = new BufferedReader(new StringReader(listing))) {
            assertThrows(IOException.class, () -> CompressUtils.inspectListing(reader, temp, false, "stream.txt"));
        }
    }

    private void inspectListing(String listing) throws IOException {
        try (var reader = new BufferedReader(new StringReader(listing))) {
            CompressUtils.inspectListing(reader, temp, true, null);
        }
    }

    @ParameterizedTest
    @MethodSource("invalidArchiveNames")
    void rejectsUnsafeBinaryArchiveNamesInBothPreviewAndExtraction(String format, String name) throws Exception {
        Path root = temp.toRealPath();
        Path archive = root.resolve("invalid." + format);
        if (format.equals("zip")) {
            try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
                zip.putNextEntry(new ZipEntry(name));
                zip.closeEntry();
            }
        } else {
            try (var tar = new TarArchiveOutputStream(Files.newOutputStream(archive))) {
                tar.putArchiveEntry(new TarArchiveEntry(name, true));
                tar.closeArchiveEntry();
            }
        }
        for (boolean write : new boolean[]{false, true}) {
            Path output = root.resolve("output-" + write);
            assertThrows(CommonException.class, () -> CompressUtils.decompress(archive.toString(), output.toString(), write));
            assertFalse(Files.exists(output));
        }
    }

    private static Stream<Arguments> invalidArchiveNames() {
        return Stream.of("zip", "tar").flatMap(format -> List.of(
                "report\ncontinued.txt", "report\n\ncontinued.txt", "report\rcontinued.txt",
                "report.txt\nComment = continuation", "report.txt\nSize = 0\n\nPath = placeholder.txt",
                "../outside.txt", "/outside.txt").stream().map(name -> Arguments.of(format, name)));
    }

    @ParameterizedTest
    @ValueSource(bytes = {TarConstants.LF_SYMLINK, TarConstants.LF_LINK})
    void rejectsTarLinkEntriesInBothPreviewAndExtraction(byte type) throws Exception {
        Path root = temp.toRealPath();
        Path archive = root.resolve("links.tar");
        try (var tar = new TarArchiveOutputStream(Files.newOutputStream(archive))) {
            var entry = new TarArchiveEntry("link-" + type, type);
            entry.setLinkName("entry.txt");
            tar.putArchiveEntry(entry);
            tar.closeArchiveEntry();
        }
        assertArchiveRejected(archive);
    }

    @Test
    void rejectsZipSymlinksInBothPreviewAndExtraction() throws Exception {
        Path archive = temp.toRealPath().resolve("links.zip");
        try (var zip = new ZipArchiveOutputStream(archive)) {
            var entry = new ZipArchiveEntry("link");
            entry.setUnixMode(UnixStat.LINK_FLAG | 0777);
            zip.putArchiveEntry(entry);
            zip.write("entry.txt".getBytes(StandardCharsets.UTF_8));
            zip.closeArchiveEntry();
        }
        assertArchiveRejected(archive);
    }

    private void assertArchiveRejected(Path archive) {
        for (boolean write : new boolean[]{false, true}) {
            Path output = archive.getParent().resolve("directory-" + write);
            assertThrows(IOException.class, () -> CompressUtils.decompress(archive.toString(), output.toString(), write));
            assertFalse(Files.exists(output));
        }
    }

    @Test
    void rejectsNewlinesInTheStagedTreeBeforePublication() throws Exception {
        Path output = temp.toRealPath().resolve("output");
        assertThrows(CommonException.class, () -> CompressUtils.stageExtraction(output, stage -> {
            Files.writeString(stage.resolve("report\n\ncontinued.txt"), "discard this");
        }));
        assertFalse(Files.exists(output));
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
