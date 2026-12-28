package com.jmal.clouddisk.util;

import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.zip.AsiExtraField;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.compressors.bzip2.BZip2Utils;
import org.apache.commons.compress.compressors.gzip.GzipUtils;
import org.apache.commons.compress.compressors.xz.XZUtils;
import org.apache.tools.zip.ZipEntry;
import org.apache.tools.zip.ZipOutputStream;
import org.jetbrains.annotations.NotNull;

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 压缩解压工具类（基于 7z 命令）
 * 安全特性:
 * - 防止路径遍历攻击 (Path Traversal)
 * - 防止符号链接攻击 (Symlink Attack)
 * - 防止 ZIP 炸弹攻击 (Zip Bomb)
 * - 防止命令注入
 * - 解压后安全验证
 *
 * @author jmal
 * @date 2025-10-29
 */
@Slf4j
public class CompressUtils {
    private static final Pattern LISTING_FIELD = Pattern.compile("([A-Za-z0-9 _-]+) =(?: (.*))?", Pattern.DOTALL);
    private static final Pattern LINK_ATTRIBUTES = Pattern.compile("(?:^|\\s)l[rwxstST-]{9}(?:$|\\s)");
    private static final Pattern LISTING_SIZE = Pattern.compile("[0-9]+");
    private static final Pattern LISTING_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}(?: .*)?");
    private static final Pattern DIRECTORY_MODE = Pattern.compile("d[rwxstST-]{9}");

    // ==================== 安全配置常量 ====================

    /** 命令执行超时时间（分钟） */
    private static final long COMMAND_TIMEOUT_MINUTES = 30;

    /** 读取缓冲区大小 */
    private static final int BUFFER_SIZE = 8192;

    /** 最大文件数量（防止 ZIP 炸弹） */
    private static final int MAX_FILE_COUNT = 50000;

    /** 解压总大小限制: 50GB */
    private static final long MAX_TOTAL_SIZE = 50L * 1024 * 1024 * 1024;

    // ==================== 压缩方法 ====================

    /**
     * 压缩文件/文件夹到输出流
     *
     * @param paths 要压缩的路径列表
     * @param outputStream 输出流
     */
    public static void compress(List<Path> paths, OutputStream outputStream) {
        if (paths == null || paths.isEmpty()) {
            throw new CommonException(ExceptionType.SYSTEM_ERROR.getCode(), "压缩路径列表不能为空");
        }

        try (ZipOutputStream zipOut = new ZipOutputStream(outputStream)) {
            zipOut.setEncoding(StandardCharsets.UTF_8.name());

            for (Path path : paths) {
                if (!Files.exists(path)) {
                    log.warn("路径不存在，跳过: {}", path);
                    continue;
                }

                // 检查符号链接
                if (Files.isSymbolicLink(path)) {
                    log.warn("跳过符号链接: {}", path);
                    continue;
                }

                if (Files.isDirectory(path)) {
                    addDirectoryToZip(path.getParent(), path, zipOut);
                } else {
                    addFileToZip(path.getParent(), path, zipOut);
                }
            }

            zipOut.finish();

        } catch (IOException e) {
            log.error("压缩文件失败", e);
            throw new CommonException(ExceptionType.SYSTEM_ERROR.getCode(), "压缩文件失败: " + e.getMessage());
        }
    }

    /**
     * 添加目录到 ZIP
     */
    private static void addDirectoryToZip(Path rootDir, Path sourceDir, ZipOutputStream zipOut) throws IOException {

        Files.walkFileTree(sourceDir, new SimpleFileVisitor<>() {
            @NotNull
            @Override
            public FileVisitResult visitFile(@NotNull Path file, @NotNull BasicFileAttributes attrs) throws IOException {
                // 跳过符号链接
                if (Files.isSymbolicLink(file)) {
                    log.warn("跳过符号链接文件: {}", file);
                    return FileVisitResult.CONTINUE;
                }

                addFileToZip(rootDir, file, zipOut);
                return FileVisitResult.CONTINUE;
            }

            @NotNull
            @Override
            public FileVisitResult preVisitDirectory(@NotNull Path dir, @NotNull BasicFileAttributes attrs) throws IOException {
                // 跳过符号链接目录
                if (Files.isSymbolicLink(dir)) {
                    log.warn("跳过符号链接目录: {}", dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }

                if (!dir.equals(sourceDir)) {
                    addDirectoryEntryToZip(rootDir, dir, zipOut);
                }
                return FileVisitResult.CONTINUE;
            }

            @NotNull
            @Override
            public FileVisitResult visitFileFailed(@NotNull Path file, @NotNull IOException exc) {
                log.warn("访问文件失败: {}, 原因: {}", file, exc.getMessage());
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 添加文件到 ZIP
     */
    private static void addFileToZip(Path rootDir, Path file, ZipOutputStream zipOut) throws IOException {
        String zipEntryName = rootDir.relativize(file).toString().replace("\\", "/");
        ZipEntry zipEntry = new ZipEntry(zipEntryName);
        zipOut.putNextEntry(zipEntry);

        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int len;
            while ((len = in.read(buffer)) > 0) {
                zipOut.write(buffer, 0, len);
            }
        }

        zipOut.closeEntry();
    }

    /**
     * 添加目录条目到 ZIP
     */
    private static void addDirectoryEntryToZip(Path rootDir, Path dir, ZipOutputStream zipOut) throws IOException {
        String zipEntryName = rootDir.relativize(dir).toString().replace("\\", "/") + "/";
        ZipEntry zipEntry = new ZipEntry(zipEntryName);
        zipOut.putNextEntry(zipEntry);
        zipOut.closeEntry();
    }

    // ==================== 解压方法 ====================

    /**
     * 解压文件
     *
     * @param filePath 压缩文件路径
     * @param outputDir 输出目录
     * @param isWrite 是否实际写入文件（false 仅创建空文件结构）
     */
    public static void decompress(String filePath, String outputDir, boolean isWrite)
            throws IOException, InterruptedException {

        File archive = new File(filePath);
        if (!Files.isRegularFile(archive.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        String archiveType = DetectArchiveType.detectType(filePath);
        if (isWrite && !isSupportedType(archiveType)) {
            throw new CommonException(ExceptionType.UNRECOGNIZED_FILE);
        }
        Path output = Path.of(outputDir).toAbsolutePath().normalize();
        stageExtraction(output, stage -> {
            inspectArchive(archive, archiveType, stage, !isWrite);
            if (isWrite) {
                decompress7z(archive, archiveType, stage);
            }
        });
    }

    @FunctionalInterface
    interface Extraction {
        void run(Path stage) throws IOException, InterruptedException;
    }

    static void stageExtraction(Path output, Extraction extraction) throws IOException, InterruptedException {
        Path filesystemRoot = output.getRoot();
        Path relative = filesystemRoot.relativize(output);
        UploadPaths.local(filesystemRoot, relative, true);
        // Keep all unverified output outside the user storage tree.
        Path stage = Files.createTempDirectory("jmal-extract-");
        try {
            extraction.run(stage);
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            validateExtractedTree(stage);
            mergeExtractedTree(stage, output);
        } finally {
            deleteStagedTree(stage);
        }
    }

    /**
     * 检查是否是支持的压缩类型
     */
    private static boolean isSupportedType(String type) {
        return switch (type) {
            case "jar", "7z", "zip", "rar5", "rar", "tar", "gzip", "bzip2", "xz", "iso" -> true;
            default -> false;
        };
    }

    /**
     * 使用 7z 命令解压
     */
    private static void decompress7z(File archiveFile, String archiveType, Path outputPath) throws IOException, InterruptedException {
        String outputDir = outputPath.toString();

        List<String> command = new ArrayList<>();
        command.add("7z");
        command.add("x");
        command.add(archiveFile.getAbsolutePath());
        switch (archiveType) {
            case "zip", "jar" -> command.add("-tzip");
            case "tar" -> command.add("-ttar");
            default -> {
            }
        }
        command.add("-o" + outputDir);
        command.add("-y");
        // 跳过已存在的文件
        command.add("-aos");
        // 最小日志级别
        command.add("-bb0");
        // 禁用进度指示器
        command.add("-bd");

        // 添加排除参数
        command.addAll(get7zExcludeParams());
        ProcessBuilder pb = new ProcessBuilder(command);

        // 设置工作目录
        pb.directory(outputPath.toFile());

        // 执行命令
        executeCommand(pb);
    }

    public static void extractEmptyFiles(File archiveFile, File outputDir) throws IOException, InterruptedException {
        decompress(archiveFile.getPath(), outputDir.getPath(), false);
    }

    private static void inspectArchive(File archive, String archiveType, Path stage, boolean createPreview)
            throws IOException, InterruptedException {
        if ("zip".equals(archiveType) || "jar".equals(archiveType)) {
            inspectZip(archive, stage, createPreview);
            return;
        }
        boolean tar = "tar".equals(archiveType);
        if (tar) {
            inspectTar(archive, stage, createPreview);
        }
        Path listing = Files.createTempFile("jmal-archive-", ".list");
        try {
            List<String> arguments = new ArrayList<>(List.of("7z", "l", "-slt", "-ba", archive.getAbsolutePath()));
            if (tar) {
                // 同时核对 7z 实际读取的 TAR 路径，包括扩展头中的路径。
                arguments.add("-ttar");
            }
            ProcessBuilder command = new ProcessBuilder(arguments);
            command.redirectOutput(listing.toFile());
            command.redirectError(ProcessBuilder.Redirect.DISCARD);
            executeCommand(command);
            try (BufferedReader reader = Files.newBufferedReader(listing, StandardCharsets.UTF_8)) {
                inspectListing(reader, stage, createPreview && !tar, anonymousStreamName(archiveType, archive.getName()));
            }
        } finally {
            Files.deleteIfExists(listing);
        }
    }

    private static void inspectZip(File archive, Path stage, boolean createPreview) throws IOException {
        try (ZipFile zip = ZipFile.builder().setPath(archive.toPath()).setCharset(Charset.forName("IBM437")).get()) {
            int count = 0;
            for (var entries = zip.getEntries(); entries.hasMoreElements(); ) {
                var entry = entries.nextElement();
                checkEntryCount(++count);
                int type = entry.getUnixMode() & UnixStat.FILE_TYPE_FLAG;
                if (entry.isUnixSymlink() || (type != 0 && type != UnixStat.FILE_FLAG && type != UnixStat.DIR_FLAG)) {
                    throw new IOException("压缩文件包含链接或特殊文件");
                }
                for (var extra : entry.getExtraFields()) {
                    if (extra instanceof AsiExtraField unix && unix.isLink()) {
                        throw new IOException("压缩文件包含链接");
                    }
                }
                // Unicode 扩展字段可能会替换中央目录里的原始名称。
                var rawName = new String(entry.getRawName(), StandardCharsets.US_ASCII);
                if (!rawName.equals(entry.getName())) {
                    inspectEntry(stage, rawName, entry.isDirectory(), null, false);
                }
                inspectEntry(stage, entry.getName(), entry.isDirectory(), null, createPreview);
            }
        }
    }

    private static void inspectTar(File archive, Path stage, boolean createPreview) throws IOException {
        try (var input = new TarArchiveInputStream(Files.newInputStream(archive.toPath()))) {
            int count = 0;
            for (TarArchiveEntry entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
                checkEntryCount(++count);
                if (!entry.isCheckSumOK()) {
                    throw new IOException("压缩文件目录格式无效");
                }
                if (entry.isSymbolicLink() || entry.isLink() || entry.isBlockDevice() || entry.isCharacterDevice() || entry.isFIFO()) {
                    throw new IOException("压缩文件包含链接或特殊文件");
                }
                inspectEntry(stage, entry.getName(), entry.isDirectory(), null, createPreview);
            }
        }
    }

    private static String anonymousStreamName(String archiveType, String archiveName) {
        String name = switch (archiveType) {
            case "bzip2" -> BZip2Utils.getUncompressedFileName(archiveName);
            case "xz" -> XZUtils.getUncompressedFileName(archiveName);
            case "gzip" -> GzipUtils.getUncompressedFileName(archiveName);
            default -> null;
        };
        return archiveName.equals(name) ? name + "~" : name;
    }

    static void inspectListing(BufferedReader reader, Path stage, boolean createPreview, String anonymousStreamName)
            throws IOException {
        Set<String> seenKeys = new HashSet<>();
        String entry = null;
        boolean hasNumericSize = false;
        boolean hasDirectoryMetadata = false;
        boolean folder = false;
        String attributes = null;
        int count = 0;
        for (String line = reader.readLine(); ; line = reader.readLine()) {
            if (line == null || line.isEmpty()) {
                if (!seenKeys.isEmpty()) {
                    boolean anonymous = entry == null;
                    if (!seenKeys.contains("Size")
                            || (anonymous && (!seenKeys.contains("Packed Size") || folder
                                    || (attributes != null && attributes.startsWith("D"))))
                            || (!anonymous && !hasNumericSize && !(folder && hasDirectoryMetadata))) {
                        throw new IOException("压缩文件目录格式无效");
                    }
                    if (++count > 1 && anonymousStreamName != null) {
                        throw new IOException("压缩文件目录格式无效");
                    }
                    checkEntryCount(count);
                    inspectEntry(stage, anonymous ? anonymousStreamName : entry, folder, attributes, createPreview);
                    seenKeys.clear();
                    entry = null;
                    hasNumericSize = false;
                    hasDirectoryMetadata = false;
                    folder = false;
                    attributes = null;
                }
                if (line == null) {
                    return;
                }
                continue;
            }
            var field = LISTING_FIELD.matcher(line);
            if (!field.matches()) {
                throw new IOException("压缩文件目录格式无效");
            }
            String key = field.group(1);
            String value = field.group(2) == null ? "" : field.group(2);
            if ((seenKeys.isEmpty() && !key.equals("Path") && (anonymousStreamName == null || !key.equals("Size")))
                    || (key.equals("Path") && !seenKeys.isEmpty())
                    || !seenKeys.add(key)) {
                throw new IOException("压缩文件目录格式无效");
            }
            switch (key) {
                case "Path" -> {
                    if (value.isEmpty()) {
                        throw new IOException("压缩文件目录格式无效");
                    }
                    entry = value;
                }
                case "Size", "Packed Size" -> {
                    boolean numeric = LISTING_SIZE.matcher(value).matches();
                    if (!numeric && !value.isEmpty()) {
                        throw new IOException("压缩文件目录格式无效");
                    }
                    if (key.equals("Size")) {
                        hasNumericSize = numeric;
                    } else {
                        hasDirectoryMetadata |= numeric;
                    }
                }
                case "Folder" -> {
                    if (!value.equals("+") && !value.equals("-")) {
                        throw new IOException("压缩文件目录格式无效");
                    }
                    folder = value.equals("+");
                }
                case "Modified" -> hasDirectoryMetadata |= LISTING_DATE.matcher(value).matches();
                case "Attributes", "Mode" -> {
                    if (LINK_ATTRIBUTES.matcher(value).find()) {
                        throw new IOException("压缩文件包含符号链接");
                    }
                    if (key.equals("Attributes")) {
                        attributes = value;
                        hasDirectoryMetadata |= value.startsWith("D");
                    } else {
                        hasDirectoryMetadata |= DIRECTORY_MODE.matcher(value).matches();
                    }
                }
                case "Symbolic Link", "Hard Link" -> {
                    if (!value.isEmpty()) {
                        throw new IOException("压缩文件包含链接");
                    }
                }
                default -> {
                }
            }
        }
    }

    private static void checkEntryCount(int count) throws IOException {
        if (count > MAX_FILE_COUNT) {
            throw new IOException("压缩文件包含过多条目");
        }
    }

    private static void inspectEntry(Path stage, String name, boolean folder, String attributes, boolean createPreview)
            throws IOException {
        boolean isDirectory = determineFolderType(name, folder, attributes);
        String relative = name.replace('\\', '/');
        while (relative.startsWith("./")) {
            relative = relative.substring(2);
        }
        if (isDirectory && (relative.isEmpty() || relative.equals("."))) {
            return;
        }
        Path entry = UploadPaths.relative(relative);
        if (!createPreview || !isValidFilePath(relative)) {
            return;
        }
        Path target = UploadPaths.local(stage, entry, isDirectory);
        if (isDirectory) {
            Files.createDirectories(target);
        } else {
            Files.createDirectories(target.getParent());
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Files.createFile(target);
            }
        }
    }

    /**
     * 综合判断是否为文件夹
     */
    private static boolean determineFolderType(String path, boolean folderFlag, String attributes) {
        // 1. 检查路径是否以 / 或 \ 结尾（Unix/Windows 风格）
        if (path.endsWith("/") || path.endsWith("\\")) {
            return true;
        }

        // 2. 检查 Attributes 字段（D 表示 Directory）
        if (attributes != null && attributes.startsWith("D")) {
            return true;
        }

        // 3. 最后才使用 Folder 字段
        return folderFlag;
    }


    /**
     * 获取 7z 排除参数列表
     */
    private static List<String> get7zExcludeParams() {
        return List.of(
                // 符号链接和硬链接
                "-snl",                    // 不存储符号链接
                "-snh",                    // 不存储硬链接
                "-sni",                    // 不存储 ADS

                // tar 元数据
                "-xr!PaxHeader",           // PAX 扩展头
                "-xr!@LongLink",           // GNU tar 长文件名头

                // macOS 系统文件
                "-x!._*",                  // 资源分叉（根目录）
                "-xr!._*",                 // 资源分叉（所有目录）
                "-xr!__MACOSX",            // 元数据目录
                "-xr!.DS_Store",           // Finder 信息
                "-xr!.AppleDouble",        // AppleDouble 文件
                "-xr!.LSOverride",         // Launch Services
                "-xr!.Spotlight-V100",     // Spotlight 索引
                "-xr!.Trashes",            // 废纸篓
                "-xr!.fseventsd",          // 文件系统事件

                // Windows 系统文件
                "-xr!Thumbs.db",           // 缩略图缓存
                "-xr!desktop.ini",         // 文件夹配置
                "-xr!$RECYCLE.BIN",        // 回收站
                "-xr!System Volume Information",  // 系统卷信息

                // 版本控制系统
                "-xr!.git",                // Git
                "-xr!.svn",                // SVN
                "-xr!.hg",                 // Mercurial

                // IDE 配置
                "-xr!.idea",               // IntelliJ IDEA
                "-xr!.vscode",             // VS Code
                "-xr!.eclipse"             // Eclipse
        );
    }

    /**
     * 验证文件路径的安全性
     */
    private static boolean isValidFilePath(String path) {
        if (path == null || path.trim().isEmpty()) {
            return false;
        }

        // 获取文件名
        String fileName = path;
        int lastSlash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (lastSlash >= 0) {
            fileName = path.substring(lastSlash + 1);
        }

        // ⭐ 过滤规则

        // 1. 过滤 PaxHeader
        if (fileName.equals("PaxHeader") || path.contains("/PaxHeader/") || path.contains("\\PaxHeader\\")) {
            log.debug("过滤 PaxHeader: {}", path);
            return false;
        }

        // 2. 过滤 @LongLink (GNU tar 长文件名)
        if (fileName.equals("@LongLink")) {
            log.debug("过滤 @LongLink: {}", path);
            return false;
        }

        // 3. 过滤 ._ 开头的文件（macOS 资源分叉）
        if (fileName.startsWith("._")) {
            log.debug("过滤 macOS 资源分叉: {}", path);
            return false;
        }

        // 4. 过滤 __MACOSX 目录
        if (path.contains("__MACOSX")) {
            log.debug("过滤 __MACOSX: {}", path);
            return false;
        }

        // 5. 过滤 .DS_Store
        if (fileName.equals(".DS_Store")) {
            log.debug("过滤 .DS_Store: {}", path);
            return false;
        }

        // 6. 过滤 Thumbs.db
        if (fileName.equalsIgnoreCase("Thumbs.db")) {
            log.debug("过滤 Thumbs.db: {}", path);
            return false;
        }

        // 7. 过滤 desktop.ini
        if (fileName.equalsIgnoreCase("desktop.ini")) {
            log.debug("过滤 desktop.ini: {}", path);
            return false;
        }

        // 拒绝包含 .. 的路径
        if (path.contains("..")) {
            log.warn("拒绝包含 '..' 的路径: {}", path);
            return false;
        }

        // 拒绝绝对路径
        if (path.startsWith("/") || path.startsWith("\\") ||
                (path.length() > 1 && path.charAt(1) == ':')) {
            log.debug("拒绝绝对路径: {}", path);
            return false;
        }

        return true;
    }

    private static void validateExtractedTree(Path stage) throws IOException {
        boolean unix = stage.getFileSystem().supportedFileAttributeViews().contains("unix");
        Files.walkFileTree(stage, new SimpleFileVisitor<>() {
            private long bytes;
            private int count;

            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) {
                if (!directory.equals(stage)) {
                    UploadPaths.segment(directory.getFileName().toString());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                UploadPaths.segment(file.getFileName().toString());
                if (!attrs.isRegularFile() || (unix && ((Number) Files.getAttribute(file,
                        "unix:nlink", LinkOption.NOFOLLOW_LINKS)).longValue() != 1)) {
                    throw new IOException("压缩文件包含链接或特殊文件");
                }
                if (++count > MAX_FILE_COUNT || attrs.size() > MAX_TOTAL_SIZE - bytes) {
                    throw new IOException("解压文件数量或大小超过限制");
                }
                bytes += attrs.size();
                setSecurePermissions(file);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void mergeExtractedTree(Path stage, Path output) throws IOException {
        Path root = output.getRoot();
        // Verify destination conflicts before creating any directories or files.
        Files.walkFileTree(stage, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                UploadPaths.local(root, root.relativize(output.resolve(stage.relativize(directory))), true);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                UploadPaths.local(root, root.relativize(output.resolve(stage.relativize(file))), false);
                return FileVisitResult.CONTINUE;
            }
        });
        Files.walkFileTree(stage, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                Path target = output.resolve(stage.relativize(directory));
                Files.createDirectories(UploadPaths.local(root, root.relativize(target), true));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path target = output.resolve(stage.relativize(file));
                UploadPaths.local(root, root.relativize(target), false);
                try {
                    Files.copy(file, target, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
                } catch (FileAlreadyExistsException e) {
                    // Match 7z -aos. Existing user files are left in place.
                    UploadPaths.local(root, root.relativize(target), false);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteStagedTree(Path stage) throws IOException {
        Files.walkFileTree(stage, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 设置安全的文件权限（不保留原文件权限）
     */
    private static void setSecurePermissions(Path path) {
        try {
            File file = path.toFile();

            boolean success = file.setExecutable(false, false)
                    && file.setWritable(false, false)
                    && file.setReadable(false, false)
                    && file.setWritable(true, true)
                    && file.setReadable(true, true);

            if (!success) {
                log.warn("无法为文件设置标准安全权限: {}", path);
            }
            // 如果是 POSIX 系统，使用更严格的权限
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                try {
                    Files.setPosixFilePermissions(path,
                            Set.of(PosixFilePermission.OWNER_READ,
                                    PosixFilePermission.OWNER_WRITE));
                } catch (UnsupportedOperationException e) {
                    // Windows 系统会抛出异常，忽略
                }
            }
        } catch (Exception e) {
            log.debug("设置文件权限失败: {}", path, e);
        }
    }

    /**
     * 执行命令行工具
     */
    static void executeCommand(ProcessBuilder command) throws IOException, InterruptedException {
        if (command.redirectOutput() == ProcessBuilder.Redirect.PIPE) {
            command.redirectErrorStream(true);
            command.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        }
        Process process = command.start();
        try {
            if (!process.waitFor(COMMAND_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                throw new IOException("7z 命令执行超时");
            }
            if (process.exitValue() != 0) {
                throw new IOException("7z 命令失败，退出码: " + process.exitValue());
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.onExit().join();
            }
        }
    }

}
