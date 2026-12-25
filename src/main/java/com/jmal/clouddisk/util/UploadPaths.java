package com.jmal.clouddisk.util;

import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.file.FileDocument;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

/** Path rules shared by chunk, single-file and share uploads. Paths passed here are already decoded. */
public final class UploadPaths {

    public static final int MAX_SEGMENT_BYTES = 255;
    public static final int MAX_PATH_BYTES = 1024;
    public static final int MAX_PATH_DEPTH = 32;

    private UploadPaths() {
    }

    public static String segment(String name) {
        if (name == null || name.isBlank() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.length() > MAX_SEGMENT_BYTES || utf8Length(name) > MAX_SEGMENT_BYTES
                || name.chars().anyMatch(Character::isISOControl)) {
            throw invalidPath();
        }
        return name;
    }

    public static Path file(UploadApiParamDTO upload) {
        String name = upload.getFilename();
        String relativePath = upload.getRelativePath();
        Path relative = relativePath == null || relativePath.isEmpty()
                ? Path.of(segment(name)) : relative(relativePath);
        if (name != null && !relative.getFileName().toString().equals(segment(name))) {
            throw invalidPath();
        }
        return validatePathLimits(directory(upload.getCurrentDirectory()).resolve(relative));
    }

    public static Path folder(UploadApiParamDTO upload) {
        String folderPath = upload.getFolderPath();
        Path base = directory(upload.getCurrentDirectory());
        return validatePathLimits((folderPath.isEmpty() ? base : base.resolve(relative(folderPath)))
                .resolve(segment(upload.getFilename())));
    }

    public static Path relative(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_PATH_BYTES + 1) {
            throw invalidPath();
        }
        String path = value.replace(File.separatorChar, '/');
        if (path.startsWith("/")) {
            throw invalidPath();
        }
        if (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
            if (path.isEmpty() || path.endsWith("/")) {
                throw invalidPath();
            }
        }
        if (utf8Length(path) > MAX_PATH_BYTES) {
            throw invalidPath();
        }
        String[] segments = path.split("/", -1);
        if (segments.length > MAX_PATH_DEPTH) {
            throw invalidPath();
        }
        for (String name : segments) {
            segment(name);
        }
        return Path.of(path);
    }

    public static Path directory(String value) {
        if (value == null || value.length() > MAX_PATH_BYTES + 2) {
            throw invalidPath();
        }
        String path = value.replace(File.separatorChar, '/');
        if (path.startsWith("/")) {
            path = path.substring(1);
        }
        return path.isEmpty() ? Path.of("") : relative(path);
    }

    public static Path documentFolder(FileDocument document) {
        return directory(document.getPath()).resolve(segment(document.getName()));
    }

    public static boolean isWithin(FileDocument root, FileDocument folder) {
        return Boolean.TRUE.equals(root.getIsFolder()) && Boolean.TRUE.equals(folder.getIsFolder())
                && root.getUserId() != null && Objects.equals(root.getUserId(), folder.getUserId())
                && root.getMountFileId() == null && folder.getMountFileId() == null
                && documentFolder(folder).startsWith(documentFolder(root));
    }

    public static Path under(Path parent, Path relative) {
        Path path = parent.resolve(relative).normalize();
        if (relative.isAbsolute() || path.equals(parent) || !path.startsWith(parent)) {
            throw invalidPath();
        }
        return path;
    }

    /** Verify every existing component below the trusted, canonical storage root, without following links. */
    public static Path local(Path root, Path relative, boolean directory) throws IOException {
        Path target = under(root, relative);
        Path entry = root;
        for (Path name : root.relativize(target)) {
            entry = entry.resolve(name);
            BasicFileAttributes attrs = attributes(entry);
            if (attrs != null && ((!entry.equals(target) || directory)
                    ? !attrs.isDirectory() : !attrs.isRegularFile())) {
                throw invalidPath();
            }
        }
        return target;
    }

    public static BasicFileAttributes attributes(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    public static Path userPath(String username, Path target) {
        return Path.of(segment(username)).resolve(target);
    }

    public static String ossPath(Path path) {
        if (path.getNameCount() >= 2) {
            String prefix = "/" + path.subpath(0, 2);
            if (CaffeineUtil.getOssDiameterPrefixCache(prefix) != null) {
                // OSS helpers decode again; do not let that change the authorized destination.
                if (!path.toString().equals(FileNameUtils.safeDecode(path.toString()))) {
                    throw invalidPath();
                }
                return prefix;
            }
        }
        return null;
    }

    private static Path validatePathLimits(Path path) {
        String normalized = path.toString().replace(File.separatorChar, '/');
        if (normalized.isEmpty()) {
            return path;
        }
        if (path.getNameCount() > MAX_PATH_DEPTH || utf8Length(normalized) > MAX_PATH_BYTES) {
            throw invalidPath();
        }
        return path;
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static CommonException invalidPath() {
        return new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "非法上传路径");
    }
}
