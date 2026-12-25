package com.jmal.clouddisk.service.impl;

import cn.hutool.crypto.digest.DigestUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadResponse;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.UploadPaths;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class MultipartUpload {

    static final String PARTS_DIRECTORY = ".multipart-v2";
    static final int MAX_IDENTIFIER_LENGTH = 128;
    static final int MAX_LOCAL_CHUNKS = 100_000;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final String PART_COUNT_FILE = ".total";
    private static final Object[] LOCKS = new Object[64];
    private final Cache<Path, Integer> partCounts = Caffeine.newBuilder()
            .maximumSize(2048).expireAfterAccess(Duration.ofHours(1)).build();

    static {
        for (int i = 0; i < LOCKS.length; i++) {
            LOCKS[i] = new Object();
        }
    }

    private final FileProperties fileProperties;
    private final CommonFileService commonFileService;
    private final CommonUserFileService commonUserFileService;
    private final WebOssService webOssService;
    private final LogService logService;
    private final IFileDAO fileDAO;

    static String identifier(UploadApiParamDTO upload) {
        String raw = upload.getIdentifier();
        if (raw == null || raw.isEmpty() || raw.length() > MAX_IDENTIFIER_LENGTH) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "非法分片标识");
        }
        String identifier = UploadPaths.segment(raw);
        if (!IDENTIFIER.matcher(identifier).matches()) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "非法分片标识");
        }
        return identifier;
    }

    public void uploadChunkFile(UploadApiParamDTO upload, UploadResponse response, MultipartFile file) throws IOException {
        String identifier = identifier(upload);
        int total = totalChunks(upload);
        Integer number = upload.getChunkNumber();
        if (number == null || number < 1 || number > total || file == null) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE);
        }
        Path target = target(upload);
        Path root = storageRoot();
        localTarget(root, target, upload.getUsername());
        Path session = sessionPath(root, target, identifier);
        synchronized (lock(session)) {
            Path directory = sessionDirectory(root, session);
            Integer expected = expectedParts(directory, total);
            Path chunk = partFile(directory, number);
            boolean exists = UploadPaths.attributes(chunk) != null;
            Integer count = partCounts.getIfPresent(directory);
            if (count == null || expected == null) {
                count = readParts(directory, total).size();
            }
            Files.createDirectories(directory);
            Path staging = Files.createTempFile(directory, ".chunk-", ".tmp");
            try {
                try (InputStream input = file.getInputStream();
                     OutputStream out = Files.newOutputStream(staging, LinkOption.NOFOLLOW_LINKS)) {
                    input.transferTo(out);
                }
                if (expected == null) {
                    Files.writeString(directory.resolve(PART_COUNT_FILE), Integer.toString(total),
                            StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
                }
                Files.move(staging, chunk, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staging);
            }
            int saved = count + (exists ? 0 : 1);
            partCounts.put(directory, saved);
            response.setUpload(true);
            response.setMerge(saved == total);
        }
    }

    public UploadResponse mergeFile(UploadApiParamDTO upload) throws IOException {
        String identifier = identifier(upload);
        Path target = target(upload);
        String ossPath = UploadPaths.ossPath(target);
        if (ossPath != null) {
            return webOssService.mergeFile(ossPath, target, upload);
        }
        Path root = storageRoot();
        Path session = sessionPath(root, target, identifier);
        synchronized (lock(session)) {
            Path directory = sessionDirectory(root, session);
            Path output = localTarget(root, target, upload.getUsername());
            Integer total = expectedParts(directory, upload.getTotalChunks());
            if (total == null) {
                throw new CommonException(ExceptionType.FAIL_MERGE_FILE);
            }
            List<Integer> parts = readParts(directory, total);
            if (parts.size() != total) {
                throw new CommonException(ExceptionType.FAIL_MERGE_FILE);
            }
            return mergeLocal(upload, root, target, output, directory, parts);
        }
    }

    public UploadResponse checkChunk(UploadApiParamDTO upload) throws IOException {
        UploadResponse response = new UploadResponse();
        List<String> names = upload.getFilenames();
        if (names != null && !names.isEmpty()) {
            Path directory = UploadPaths.directory(upload.getCurrentDirectory());
            List<String> validatedNames = names.stream()
                    .map(name -> UploadPaths.relative(FileNameUtils.safeDecode(name)).toString()).toList();
            for (String name : validatedNames) {
                Path target = UploadPaths.userPath(upload.getUsername(), directory.resolve(name));
                String ossPath = UploadPaths.ossPath(target);
                if (ossPath != null) {
                    return webOssService.checkExist(ossPath, target);
                }
            }
            String path = commonFileService.getUserDirectory(upload.getCurrentDirectory());
            if (fileDAO.existsByUserIdAndPathAndNameIn(path, upload.getUserId(), validatedNames)) {
                response.setPass(true);
                response.setExist(true);
                return response;
            }
        } else {
            String identifier = identifier(upload);
            int total = totalChunks(upload);
            Path target = target(upload);
            String ossPath = UploadPaths.ossPath(target);
            if (ossPath != null) {
                return webOssService.checkChunk(ossPath, target, upload);
            }
            Path root = storageRoot();
            Path session = sessionPath(root, target, identifier);
            synchronized (lock(session)) {
                Path directory = sessionDirectory(root, session);
                Path output = localTarget(root, target, upload.getUsername());
                String parent = commonFileService.getUserDirectory(userRelativePath(target.getParent()));
                if (fileDAO.existsByUserIdAndPathAndMd5(upload.getUserId(), parent, identifier)) {
                    response.setPass(true);
                } else {
                    Integer expected = expectedParts(directory, total);
                    List<Integer> parts = expected == null ? List.of() : readParts(directory, total);
                    partCounts.put(directory, parts.size());
                    response.setResume(parts);
                    if (parts.size() == total) {
                        mergeLocal(upload, root, target, output, directory, parts);
                    }
                }
            }
        }
        response.setUpload(true);
        return response;
    }

    private UploadResponse mergeLocal(UploadApiParamDTO upload, Path root, Path target, Path output,
                                      Path directory, List<Integer> parts) throws IOException {
        Path staged = Files.createTempFile(directory, ".assembled-", ".tmp");
        try {
            long size = 0;
            try (OutputStream out = Files.newOutputStream(staged, LinkOption.NOFOLLOW_LINKS)) {
                for (int part : parts) {
                    Path chunk = partFile(directory, part);
                    try (InputStream input = Files.newInputStream(chunk, LinkOption.NOFOLLOW_LINKS)) {
                        size += input.transferTo(out);
                    }
                }
            }
            if (upload.getTotalSize() != null && size != upload.getTotalSize()) {
                throw new CommonException(ExceptionType.FAIL_MERGE_FILE);
            }
            CommonUserFileService.setLastModifiedTime(staged, upload.getLastModified());
            publish(staged, output);
        } finally {
            Files.deleteIfExists(staged);
        }

        var registered = Path.of(fileProperties.getRootDir()).resolve(target).toFile();
        CaffeineUtil.setUploadFileCache(registered.getAbsolutePath());
        commonUserFileService.createFile(upload.getUsername(), registered, null, null);
        logService.syncAddLogFileOperation(upload.getUsername(), userRelativePath(target), "上传文件");

        cleanSession(root, directory, parts);
        UploadResponse response = new UploadResponse();
        response.setUpload(true);
        return response;
    }

    private void cleanSession(Path root, Path directory, List<Integer> parts) throws IOException {
        // Recheck the session after registration before deleting only the known entries.
        partCounts.invalidate(directory);
        sessionDirectory(root, directory);
        List<Path> entries = new ArrayList<>(parts.size() + 1);
        for (int part : parts) {
            entries.add(partFile(directory, part));
        }
        entries.add(partCountFile(directory));
        for (Path entry : entries) {
            Files.delete(entry);
        }
        try {
            Files.delete(directory);
        } catch (DirectoryNotEmptyException ignored) {
            // Never recursively delete unrecognized entries, even in the dedicated namespace.
        }
    }

    private static void publish(Path staged, Path output) throws IOException {
        try {
            Files.move(staged, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            // The user's destination may be on another volume. Stage on that volume before replacing it.
            Path sibling = Files.createTempFile(output.getParent(), ".multipart-", ".tmp");
            try {
                Files.copy(staged, sibling, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                Files.move(sibling, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(sibling);
            }
        }
    }

    private static List<Integer> readParts(Path directory, int total) throws IOException {
        List<Integer> parts = new ArrayList<>();
        if (UploadPaths.attributes(directory) == null) {
            return parts;
        }
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path path : entries) {
                BasicFileAttributes attributes = UploadPaths.attributes(path);
                if (attributes == null) {
                    continue;
                }
                String name = path.getFileName().toString();
                if (attributes.isSymbolicLink() || (name.matches("[0-9]+") && !attributes.isRegularFile())) {
                    throw new CommonException(ExceptionType.PARAMETERS_VALUE);
                }
                try {
                    int part = Integer.parseInt(name);
                    if (part >= 1 && part <= total && Integer.toString(part).equals(name)) {
                        parts.add(part);
                    }
                } catch (NumberFormatException ignored) {
                    // Staging or otherwise unrecognized entries do not count as uploaded parts.
                }
            }
        }
        parts.sort(Integer::compareTo);
        return parts;
    }

    private static Integer expectedParts(Path directory, Integer requested) throws IOException {
        Path metadata = partCountFile(directory);
        if (UploadPaths.attributes(metadata) == null) {
            return null;
        }
        try (InputStream input = Files.newInputStream(metadata, LinkOption.NOFOLLOW_LINKS)) {
            int total = Integer.parseInt(new String(input.readNBytes(11), StandardCharsets.US_ASCII));
            if (total < 1 || total > MAX_LOCAL_CHUNKS || (requested != null && requested != total)) {
                throw new CommonException(ExceptionType.PARAMETERS_VALUE);
            }
            return total;
        } catch (NumberFormatException e) {
            throw new CommonException(ExceptionType.FAIL_MERGE_FILE);
        }
    }

    private static int totalChunks(UploadApiParamDTO upload) {
        Integer total = upload.getTotalChunks();
        if (total == null || total < 1 || total > MAX_LOCAL_CHUNKS) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE);
        }
        return total;
    }

    private Path storageRoot() throws IOException {
        return Path.of(fileProperties.getRootDir()).toRealPath();
    }

    private static Path target(UploadApiParamDTO upload) {
        return UploadPaths.userPath(upload.getUsername(), UploadPaths.file(upload));
    }

    private Path localTarget(Path root, Path target, String username) throws IOException {
        Path path = UploadPaths.local(root, target, false);
        if (CommonFileService.isLock(path.toFile(), root.toString(), username)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }
        return path;
    }

    private Path sessionPath(Path root, Path target, String identifier) {
        Path chunkRoot = UploadPaths.under(root, Path.of(fileProperties.getChunkFileDir()));
        Path userChunkRoot = UploadPaths.under(chunkRoot, target.getName(0));
        Path multipartRoot = UploadPaths.under(userChunkRoot, Path.of(PARTS_DIRECTORY));
        // Keep the existing on-disk key as one direct child of the user's multipart root.
        return UploadPaths.under(multipartRoot, Path.of(DigestUtil.sha256Hex(target + "\0" + identifier)));
    }

    private static Path sessionDirectory(Path root, Path session) throws IOException {
        return UploadPaths.local(root, root.relativize(session), true);
    }

    private static Path partFile(Path directory, int number) throws IOException {
        return UploadPaths.local(directory, Path.of(Integer.toString(number)), false);
    }

    private static Path partCountFile(Path directory) throws IOException {
        return UploadPaths.local(directory, Path.of(PART_COUNT_FILE), false);
    }

    private static Object lock(Path session) {
        return LOCKS[Math.floorMod(session.hashCode(), LOCKS.length)];
    }

    private String userRelativePath(Path path) {
        String separator = fileProperties.getSeparator();
        return path.getNameCount() == 1 ? separator : separator + path.subpath(1, path.getNameCount());
    }
}
