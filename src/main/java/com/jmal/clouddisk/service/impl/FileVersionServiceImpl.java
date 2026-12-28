package com.jmal.clouddisk.service.impl;

import cn.hutool.core.convert.Convert;
import cn.hutool.core.date.DatePattern;
import cn.hutool.core.date.LocalDateTimeUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.CharsetUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IFileHistoryDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.lucene.LuceneIndexQueueEvent;
import com.jmal.clouddisk.model.GridFSBO;
import com.jmal.clouddisk.model.Metadata;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.FileHistoryDTO;
import com.jmal.clouddisk.office.OfficeHistory;
import com.jmal.clouddisk.oss.AbstractOssObject;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.oss.web.WebOssCommonService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IFileVersionService;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.util.FileResponsePolicy;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.MyFileUtils;
import com.jmal.clouddisk.util.Pair;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.UploadPaths;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.apache.commons.io.IOUtils;
import org.mozilla.universalchardet.UniversalDetector;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationListener;
import org.springframework.core.io.InputStreamResource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * @author jmal
 * @Description 文件版本管理
 * @date 2023/5/9 17:53
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class FileVersionServiceImpl implements IFileVersionService, ApplicationListener<FileVersionEvent> {

    private final CommonUserFileService commonUserFileService;

    private final FileService fileService;

    private final IFileHistoryDAO fileHistoryDAO;

    private final IFileDAO fileDAO;

    private final FileProperties fileProperties;

    private final UserLoginHolder userLoginHolder;

    private final ApplicationEventPublisher eventPublisher;

    private final Cache<String, Object> fileLocks = Caffeine.newBuilder()
            .expireAfterAccess(10, TimeUnit.MINUTES)
            .maximumSize(10_0000)
            .build();

    @Override
    public void onApplicationEvent(FileVersionEvent event) {
        saveFileVersion(event.getFileUsername(), event.getPath(), event.getUserId(), event.getOperator());
    }

    private void saveFileVersion(String fileUsername, String relativePath, String userId, String operator) {
        File file = new File(Paths.get(fileProperties.getRootDir(), fileUsername, relativePath).toString());
        if (!file.exists() || !file.isFile()) {
            return;
        }
        String filepath = Paths.get(fileUsername, relativePath).toString();
        Object lock = fileLocks.get(filepath, _ -> new Object());
        if (lock != null) {
            synchronized (lock) {
                if (CaffeineUtil.hasFileHistoryCache(filepath)) {
                    return;
                }
                FileDocument fileDocument = commonUserFileService.getFileDocumentByPath(filepath, userId);
                long size = file.length();
                String updateDate = CommonUserFileService.getFileLastModifiedTime(file).format(DateTimeFormatter.ofPattern(DatePattern.NORM_DATETIME_PATTERN));
                Metadata metadata = setMetadata(size, filepath, file.getName(), updateDate, operator, getCharset(file));
                if (metadata == null) return;
                try (InputStream inputStream = new FileInputStream(file);
                     InputStream gzipInputStream = MyFileUtils.gzipCompress(inputStream, metadata.getCompression())) {
                    fileHistoryDAO.store(gzipInputStream, fileDocument.getId(), metadata);
                    CaffeineUtil.setFileHistoryCache(filepath);
                } catch (IOException e) {
                    log.error(e.getMessage(), e);
                }
            }
        }
    }

    private static String getCharset(File file) {
        String charset;
        try {
            charset = UniversalDetector.detectCharset(file);
        } catch (IOException e) {
            charset = CharsetUtil.UTF_8;
        }
        return charset;
    }

    private static String getCharset(InputStream inputStream) {
        String charset;
        try (inputStream) {
            charset = UniversalDetector.detectCharset(inputStream);
        } catch (Exception e) {
            charset = CharsetUtil.UTF_8;
        }
        return charset;
    }

    /**
     * 设置历史文件自定义元数据
     *
     * @param size       文件大小
     * @param filepath   filepath(以username开头)
     * @param filename   filename
     * @param updateDate 文件最后修改时间
     */
    private static Metadata setMetadata(long size, String filepath, String filename, String updateDate, String username, String charset) {
        Metadata metadata = new Metadata();
        metadata.setFilepath(filepath);
        metadata.setFilename(filename);
        metadata.setTime(updateDate);
        metadata.setSize(size);
        metadata.setOperator(username);
        metadata.setCharset(charset);
        if (size == 0) {
            // 无内容，不用存历史版本
            return null;
        }
        if (size >= 1024) {
            metadata.setCompression("gzip");
        }
        return metadata;
    }

    private Pair<InputStream, String> getInputStream(FileHistoryDTO version) {
        String charset = version.getCharset();
        if (CharSequenceUtil.isBlank(charset)) {
            try {
                charset = getCharset(fileHistoryDAO.getInputStream(version.getFileId(), version.getId()));
            } catch (IOException e) {
                throw new CommonException(ExceptionType.FILE_NOT_FIND);
            }
        }
        InputStream stream = null;
        try {
            stream = fileHistoryDAO.getInputStream(version.getFileId(), version.getId());
            if (stream == null) {
                throw new CommonException(ExceptionType.FILE_NOT_FIND);
            }
            return MyFileUtils.gzipDecompress(stream, "gzip".equals(version.getCompression()), charset);
        } catch (IOException e) {
            IOUtils.closeQuietly(stream);
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
    }

    @Override
    public ResponseResult<List<GridFSBO>> listFileVersion(String fileId, Integer pageSize, Integer pageIndex) {
        Sort sort = Sort.by(Sort.Direction.DESC, Constants.UPLOAD_DATE);
        Page<GridFSBO> page = listOwnedVersions(fileId, pageSize, pageIndex, sort);
        return ResultUtil.success(page.getContent()).setCount(page.getTotalElements());
    }

    private Page<GridFSBO> listOwnedVersions(String fileId, Integer pageSize, Integer pageIndex, Sort sort) {
        OssHistory oss = resolveOssHistory(fileId);
        if (oss != null) {
            return oss.service().listObjectVersions(oss.objectName(), pageSize, pageIndex);
        }
        requireOwnedFile(fileId);
        return listFileVersionBySort(fileId, pageSize, pageIndex, sort);
    }

    private FileDocument requireOwnedFile(String fileId) {
        if (CharSequenceUtil.isBlank(fileId)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        FileDocument file = fileService.getFileDocumentById(fileId, true);
        if (file == null || !fileId.equals(file.getId()) || file.getMountFileId() != null || file.getOssFolder() != null) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        ShareAccess.requireOwner(userLoginHolder.getUserId(), file.getUserId());
        return file;
    }

    private OwnedVersion requireOwnedVersion(String versionId, String expectedFileId) {
        FileHistoryDTO version = CharSequenceUtil.isBlank(versionId) ? null : fileHistoryDAO.getFileHistoryDTO(versionId);
        if (version == null || !versionId.equals(version.getId())
                || (expectedFileId != null && !expectedFileId.equals(version.getFileId()))) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return new OwnedVersion(version, requireOwnedFile(version.getFileId()));
    }

    private record OwnedVersion(FileHistoryDTO version, FileDocument file) {
    }

    private OssHistory resolveOssHistory(String fileId) {
        if (CharSequenceUtil.isBlank(fileId)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        Path path = UploadPaths.directory(fileId);
        String ossPath = UploadPaths.ossPath(path);
        if (ossPath == null) {
            return null;
        }
        if (CharSequenceUtil.isBlank(userLoginHolder.getUserId())
                || !WebOssCommonService.getUsernameByOssPath(ossPath).equals(userLoginHolder.getUsername())
                || path.getNameCount() <= 2) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return new OssHistory(OssConfigService.getOssStorageService(ossPath),
                WebOssService.getObjectName(path, ossPath, false));
    }

    private record OssHistory(IOssService service, String objectName) {
        AbstractOssObject open(String versionId) {
            return service.getAbstractOssObject(objectName, requireVersionId(versionId));
        }
    }

    private static String requireVersionId(String versionId) {
        if (CharSequenceUtil.isBlank(versionId)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return versionId;
    }

    private Page<GridFSBO> listFileVersionBySort(String fileId, Integer pageSize, Integer pageIndex, Sort sort) {
        Pageable pageable = PageRequest.of(pageIndex - 1, pageSize, sort);
        return fileHistoryDAO.findPageByFileId(fileId, pageable);
    }

    @Override
    public ResponseResult<List<OfficeHistory>> officeListFileVersion(String path, Integer pageSize, Integer pageIndex) {
        Sort sort = Sort.by(Sort.Direction.ASC, Constants.UPLOAD_DATE);
        Page<GridFSBO> page = listOwnedVersions(path, pageSize, pageIndex, sort);
        List<GridFSBO> gridFSBOList = page.getContent();
        final long versionOffset = (long)(pageIndex - 1) * pageSize;
        List<OfficeHistory> officeHistoryList = IntStream.range(0, gridFSBOList.size())
                .mapToObj(i -> {
                    GridFSBO gridFSBO = gridFSBOList.get(i);
            OfficeHistory officeHistory = new OfficeHistory();
            officeHistory.setCreated(gridFSBO.getMetadata().getTime());
            officeHistory.setKey(gridFSBO.getId());
            // 用顺序设置版本号
            officeHistory.setVersion(Convert.toStr(versionOffset + i + 1));
            OfficeHistory.User user = new OfficeHistory.User();
            String username = gridFSBO.getMetadata().getOperator();
            if (CharSequenceUtil.isBlank(username)) {
                username = "Unknown";
            }
            user.setId(username);
            user.setName(username);
            officeHistory.setUser(user);
            return officeHistory;
        }).toList();
        return ResultUtil.success(officeHistoryList).setCount(page.getTotalElements());
    }

    @Override
    public ResponseResult<List<GridFSBO>> listFileVersionByPath(String path, Integer pageSize, Integer pageIndex) {
        String userId = userLoginHolder.getUserId();
        String username = userLoginHolder.getUsername();
        if (CharSequenceUtil.isBlank(userId) || CharSequenceUtil.isBlank(username)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        Path filePath = UploadPaths.directory(FileNameUtils.decodeAndCheckPath(path));
        Path userPath = UploadPaths.userPath(username, filePath);
        if (UploadPaths.ossPath(userPath) != null) {
            return listFileVersion(userPath.toString(), pageSize, pageIndex);
        }
        if (filePath.toString().isEmpty()) {
            return ResultUtil.success(List.of());
        }
        String relativePath = filePath.getParent() == null ? File.separator
                : File.separator + filePath.getParent() + File.separator;
        FileDocument file = commonUserFileService.getFileDocumentByPath(relativePath, filePath.getFileName().toString(), userId);
        if (file == null) {
            return ResultUtil.success(List.of());
        }
        ShareAccess.requireOwner(userId, file.getUserId());
        return listFileVersion(file.getId(), pageSize, pageIndex);
    }

    @Override
    public FileDocument getFileById(String gridFSId, String fileId) {
        OssHistory oss = resolveOssHistory(fileId);
        if (oss != null) {
            try (AbstractOssObject object = oss.open(gridFSId)) {
                if (object == null) {
                    return null;
                }
                FileDocument document = new FileDocument();
                document.setName(object.getFileInfo().getName());
                document.setSize(object.getFileInfo().getSize());
                document.setContentText(IOUtils.toString(object.getInputStream(), StandardCharsets.UTF_8));
                return document;
            } catch (IOException e) {
                log.error(e.getMessage(), e);
                return null;
            }
        }
        OwnedVersion owned = requireOwnedVersion(gridFSId, fileId);
        FileHistoryDTO fileHistoryDTO = owned.version();
        FileDocument fileDocument = new FileDocument();
        fileDocument.setSize(fileHistoryDTO.getSize());
        fileDocument.setName(fileHistoryDTO.getFilename());
        Pair<InputStream, String> pair = getInputStream(fileHistoryDTO);
        try (InputStream inputStream = pair.getLeft()) {
            String content = IOUtils.toString(inputStream, pair.getRight());
            fileDocument.setContentText(content);
        } catch (IOException e) {
            log.error(e.getMessage(), e);
        }
        return fileDocument;
    }

    @Override
    public StreamingResponseBody getStreamFileById(String gridFSId) {
        FileHistoryDTO fileHistoryDTO = requireOwnedVersion(gridFSId, null).version();
        return outputStream -> {
            Pair<InputStream, String> pair = getInputStream(fileHistoryDTO);
            try (InputStream inputStream = pair.getLeft()) {
                byte[] buffer = new byte[8192];
                int len;
                while ((len = inputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, len);
                }
                outputStream.flush();
            } catch (ClientAbortException ignored) {
                // ignored
            } catch (IOException e) {
                log.error(e.getMessage(), e);
            }
        };
    }

    @Override
    public void deleteAll(List<String> fileIds) {
        fileHistoryDAO.deleteAllByFileIdIn(fileIds);
    }

    @Override
    public void deleteAll(String fileId) {
        fileHistoryDAO.deleteAllByFileIdIn(List.of(fileId));
    }

    @Override
    public void deleteOne(String id, String fileId) {
        OssHistory oss = resolveOssHistory(fileId);
        if (oss != null) {
            if (!oss.service().deleteObject(oss.objectName(), requireVersionId(id))) {
                throw new CommonException(ExceptionType.SYSTEM_ERROR.getCode(), "删除版本失败");
            }
            return;
        }
        FileHistoryDTO version = requireOwnedVersion(id, fileId).version();
        fileHistoryDAO.deleteByIdIn(List.of(version.getId()));
    }

    @Override
    public void rename(String sourceFileId, String destinationFileId) {
        fileHistoryDAO.updateFileId(sourceFileId, destinationFileId);
    }

    @Override
    public Long recovery(String gridFSId, String fileId) {
        OssHistory oss = resolveOssHistory(fileId);
        if (oss != null) {
            oss.service().restoreVersion(oss.objectName(), requireVersionId(gridFSId));
            return Instant.now().toEpochMilli();
        }
        OwnedVersion owned = requireOwnedVersion(gridFSId, fileId);
        FileHistoryDTO fileHistoryDTO = owned.version();
        String username = userLoginHolder.getUsername();
        File file;
        try {
            Path root = Path.of(fileProperties.getRootDir()).toRealPath();
            Path relative = UploadPaths.userPath(username, UploadPaths.documentFolder(owned.file()));
            Path path = UploadPaths.local(root, relative, false);
            if (!Files.isRegularFile(path)) {
                throw new CommonException(ExceptionType.FILE_NOT_FIND);
            }
            file = path.toFile();
        } catch (IOException e) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        if (CommonFileService.isLock(file, fileProperties.getRootDir(), username)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }
        LocalDateTime time = LocalDateTimeUtil.now();
        Pair<InputStream, String> pair = getInputStream(fileHistoryDTO);
        try (InputStream inputStream = pair.getLeft()) {
            FileUtil.writeFromStream(inputStream, file);
            fileDAO.setUpdateDateById(fileId, time);
            eventPublisher.publishEvent(new LuceneIndexQueueEvent(this, fileId));
        } catch (IOException e) {
            log.error(e.getMessage(), e);
        }
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    @Override
    public ResponseEntity<InputStreamResource> readHistoryFile(String gridFSId, String fileId) {
        OssHistory oss = resolveOssHistory(fileId);
        if (oss != null) {
            return getInputStreamResourceResponseEntity(oss.open(gridFSId));
        }
        FileHistoryDTO fileHistoryDTO = requireOwnedVersion(gridFSId, fileId).version();
        Pair<InputStream, String> pair = getInputStream(fileHistoryDTO);
        InputStream inputStream = pair.getLeft();
        try {
            return ResponseEntity.ok()
                    .headers(FileResponsePolicy.attachment(fileHistoryDTO.getFilename()).headers())
                    .body(new InputStreamResource(inputStream));
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            try {
                inputStream.close();
            } catch (Exception ignore) {
            }
        }
        return ResponseEntity.notFound().build();
    }

    private static ResponseEntity<InputStreamResource> getInputStreamResourceResponseEntity(AbstractOssObject abstractOssObject) {
        if (abstractOssObject == null) {
            return ResponseEntity.notFound().build();
        }
        try {
            InputStream inputStream = abstractOssObject.getInputStream();
            return ResponseEntity.ok()
                    .headers(FileResponsePolicy.attachment(abstractOssObject.getFileInfo().getName()).headers())
                    .body(new InputStreamResource(inputStream));
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            return ResponseEntity.notFound().build();
        }
    }

}
