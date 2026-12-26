package com.jmal.clouddisk.office.callbacks.implementations;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.office.OfficeDocuments;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.oss.web.WebOssCommonService;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.impl.FileVersionEvent;
import com.jmal.clouddisk.service.impl.LogService;
import com.jmal.clouddisk.service.impl.MessageService;
import com.jmal.clouddisk.util.TimeUntils;
import com.jmal.clouddisk.util.UploadPaths;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;

@Component
@Slf4j
@RequiredArgsConstructor
public class SaveCallback {

    private final FileProperties fileProperties;
    private final MessageService messageService;
    private final LogService logService;
    private final WebOssCommonService webOssCommonService;
    private final ApplicationEventPublisher eventPublisher;

    public record LocalVersion(Object fileKey, FileTime created, FileTime modified, long size) {}

    public LocalVersion localVersion(OfficeDocuments.Target target) throws IOException {
        Path root = Path.of(fileProperties.getRootDir()).toRealPath();
        Path relative = UploadPaths.userPath(target.username(), target.relative());
        return localVersion(UploadPaths.local(root, relative, false));
    }

    private static LocalVersion localVersion(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            throw new IOException("OnlyOffice target is missing or invalid");
        }
        return new LocalVersion(attributes.fileKey(), attributes.creationTime(), attributes.lastModifiedTime(), attributes.size());
    }

    // Called with the target authorized at editor signing and the verified same-origin URL.
    public int save(OfficeDocuments.Target target, String operator, LocalVersion localVersion, URI url) {
        Path relative = UploadPaths.userPath(target.username(), target.relative());
        long size;
        try {
            if (target.ossPath() == null) {
                size = replaceLocal(relative, localVersion, url);
            } else {
                size = replaceObject(target.ossPath(), relative, url);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("OnlyOffice save failed for file {} ({})", target.id(), e.getClass().getSimpleName());
            return 1;
        }
        try {
            logService.asyncAddLogFileOperation(target.username(), target.relative().toString(), "修改文件");
            if (target.ossPath() == null) {
                FileDocument update = new FileDocument();
                update.setId(target.id());
                update.setName(target.relative().getFileName().toString());
                Path parent = target.relative().getParent();
                update.setPath(parent == null ? File.separator : File.separator + parent + File.separator);
                update.setUserId(target.ownerId());
                update.setIsFolder(false);
                update.setSize(size);
                update.setMd5(size + "/" + update.getName());
                update.setUpdateDate(LocalDateTime.now(TimeUntils.ZONE_ID));
                messageService.pushMessage(operator, update, Constants.UPDATE_FILE);
                eventPublisher.publishEvent(new FileVersionEvent(this, target.username(), target.relative().toString(), target.ownerId(), operator));
            }
        } catch (RuntimeException e) {
            log.warn("OnlyOffice save notification failed for file {}", target.id(), e);
        }
        return 0;
    }

    private long replaceLocal(Path relative, LocalVersion previous, URI url) throws IOException {
        Path root = Path.of(fileProperties.getRootDir()).toRealPath();
        Path output = UploadPaths.local(root, relative, false);
        if (!localVersion(output).equals(previous)) {
            throw new IOException("OnlyOffice target changed since editing started");
        }

        Path stagingDirectory = UploadPaths.local(root, Path.of(UploadPaths.segment(fileProperties.getChunkFileDir())), true);
        Files.createDirectories(stagingDirectory);
        Path staged = Files.createTempFile(stagingDirectory, ".onlyoffice-", ".tmp");
        try {
            long size = download(url, staged);
            UploadPaths.local(root, relative, false);
            if (!localVersion(output).equals(previous)) {
                throw new IOException("OnlyOffice target changed during download");
            }
            Files.move(staged, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return size;
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private long replaceObject(String ossPath, Path relative, URI url) throws IOException {
        Path staged = Files.createTempFile("jmal-onlyoffice-", ".tmp");
        try {
            IOssService storage = OssConfigService.getOssStorageService(ossPath);
            String name = WebOssService.getObjectName(relative, ossPath, false);
            if (storage.headObject(name) == null) {
                throw new IOException("OnlyOffice target is missing");
            }
            long size = download(url, staged);
            try (InputStream body = Files.newInputStream(staged, LinkOption.NOFOLLOW_LINKS)) {
                if (!storage.write(body, ossPath, name, size)) {
                    throw new IOException("OnlyOffice object write failed");
                }
            }
            try {
                webOssCommonService.notifyUpdateFile(ossPath, name, storage.getFileInfo(name));
            } catch (RuntimeException e) {
                log.warn("OnlyOffice object update notification failed", e);
            }
            return size;
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static long download(URI url, Path output) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("OnlyOffice download failed with HTTP " + connection.getResponseCode());
            }
            long declaredSize = connection.getContentLengthLong();
            try (var body = connection.getInputStream();
                 var file = Files.newOutputStream(output, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                long size = body.transferTo(file);
                if (size == 0 || (declaredSize >= 0 && declaredSize != size)) {
                    throw new IOException("OnlyOffice download was empty or incomplete");
                }
                return size;
            }
        } finally {
            connection.disconnect();
        }
    }
}
