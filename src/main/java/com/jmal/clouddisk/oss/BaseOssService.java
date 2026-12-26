package com.jmal.clouddisk.oss;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.file.PathUtil;
import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.BooleanUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.oss.web.model.OssConfigDTO;
import com.jmal.clouddisk.util.FileContentTypeUtils;
import com.jmal.clouddisk.webdav.MyWebdavServlet;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * @author jmal
 * @Description OssStorageBase
 * @date 2023/4/3 16:33
 */
@Slf4j
public class BaseOssService {

    static final long UPDATE_ID_CACHE_MAX_SIZE = 2048;
    private static final Duration UPDATE_ID_CACHE_EXPIRE_AFTER_ACCESS = Duration.ofHours(6);

    private final FileProperties fileProperties;
    /**
     * 目录下文件名列表缓存 </br>
     * key: objectName </br>
     * value: object下的文件名列表 </br>
     */
    private final Cache<String, List<FileInfo>> fileInfoListCache;
    /**
     * object缓存 </br>
     * key: objectName </br>
     * value: FileInfo </br>
     */
    private final Cache<String, FileInfo> fileInfoCache;
    /**
     * 临时文件缓存 </br>
     * key: objectName </br>
     * value: 临时文件绝对路径 </br>
     */
    private final Cache<String, Path> tempFileCache;
    /**
     * 临时文件列表缓存 </br>
     * key: objectName </br>
     * value: object下的文件名列表 </br>
     */
    private final Cache<String, Set<String>> tempFileListCache;

    /**
     * 等待上传文件的缓存 </br>
     * key: objectName </br>
     * value: 临时文件绝对路径 </br>
     */
    private final Cache<String, Path> waitingUploadCache;

    private final Cache<String, String> updateIdCache;

    private final Set<String> objectNameLock = new CopyOnWriteArraySet<>();

    private final String bucketName;

    private final IOssService ossService;

    @Getter
    private final Boolean proxyEnabled;

    public BaseOssService(IOssService ossService, String bucketName, FileProperties fileProperties, ScheduledThreadPoolExecutor scheduledThreadPoolExecutor, OssConfigDTO ossConfigDTO) {
        this.ossService = ossService;
        this.bucketName = bucketName;
        this.proxyEnabled = BooleanUtil.isTrue(ossConfigDTO.getProxyEnabled());
        this.fileProperties = fileProperties;
        scheduledThreadPoolExecutor.scheduleWithFixedDelay(this::checkUpload, 1, 1, TimeUnit.SECONDS);
        this.fileInfoListCache = Caffeine.newBuilder().initialCapacity(128).maximumSize(1024).expireAfterWrite(5, TimeUnit.SECONDS).build();
        this.fileInfoCache = Caffeine.newBuilder().initialCapacity(128).maximumSize(1024).expireAfterWrite(5, TimeUnit.SECONDS).build();
        this.tempFileCache = Caffeine.newBuilder().build();
        this.tempFileListCache = Caffeine.newBuilder().build();
        this.waitingUploadCache = Caffeine.newBuilder().build();
        this.updateIdCache = Caffeine.newBuilder()
                .maximumSize(UPDATE_ID_CACHE_MAX_SIZE)
                .expireAfterAccess(UPDATE_ID_CACHE_EXPIRE_AFTER_ACCESS)
                .build();
        log.info("{}配置加载成功, bucket: {}, username: {}, {}", ossService.getPlatform().getValue(), bucketName, ossConfigDTO.getUsername(), ossService.hashCode());
    }

    public String getUploadId(String objectName) {
        if (objectName == null) {
            return null;
        }
        return updateIdCache.get(objectName, key -> {
            String uploadId = ossService.initiateMultipartUpload(key);
            return CharSequenceUtil.isBlank(uploadId) ? null : uploadId;
        });
    }

    public void setUpdateIdCache(String objectName, String uploadId) {
        if (objectName == null || CharSequenceUtil.isBlank(uploadId)) {
            return;
        }
        updateIdCache.put(objectName, uploadId);
    }

    public void removeUploadIdCache(String objectName, String uploadId) {
        if (objectName == null || uploadId == null) {
            return;
        }
        updateIdCache.asMap().remove(objectName, uploadId);
    }

    public void removeUploadIdCache(String objectName) {
        if (objectName == null) {
            return;
        }
        updateIdCache.invalidate(objectName);
    }

    Cache<String, String> getUpdateIdCache() {
        return updateIdCache;
    }

    /**
     * 根据objectName获取FileInfo
     * @param objectName objectName
     * @return FileInfo
     */
    public FileInfo getFileInfo(String objectName) {
        FileInfo fileInfo = getFileInfoCache(objectName);
        if (fileInfo == null) {
            String path = getObjectParentName(objectName);
            refresh(path);
        }
        fileInfo = getFileInfoCache(objectName);
        if (fileInfo == null) {
            refresh(objectName);
        }
        fileInfo = getFileInfoCache(objectName);
        return fileInfo;
    }

    public boolean delete(String objectName) {
        if (isLock(objectName)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }
        boolean deleted;
        deleteTempFileCache(objectName);
        if (objectName.endsWith("/")) {
            // 删除目录
            deleted = ossService.deleteDir(objectName);
        } else {
            // 删除文件
            deleted = ossService.deleteObject(objectName);
        }
        if (deleted) {
            onDeleteSuccess(objectName);
        }
        return deleted;
    }

    public boolean mkdir(String objectName) {
        if (isLock(objectName)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }
        FileInfo fileInfo = ossService.newFolder(objectName);
        if (fileInfo != null) {
            onMkdirSuccess(objectName, fileInfo);
        }
        return fileInfo != null;
    }

    /**
     * 上传对象到临时文件
     * @param inputStream 网络输入流
     * @param ossPath     oss路径前缀, 例如：/username/aliyunoss
     * @param objectName  objectName
     * @return 写入临时文件是否成功
     */
    public boolean writeTempFile(InputStream inputStream, String ossPath, String objectName) {
        if (isLock(objectName)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }
        // 临时文件绝对路径
        Path tempFileAbsolutePath = Paths.get(fileProperties.getRootDir(), ossPath, objectName);
        try {
            if (tempFileAbsolutePath.getNameCount() > 1) {
                Path parentPath = tempFileAbsolutePath.getParent();
                if (!Files.exists(parentPath)) {
                    PathUtil.mkdir(parentPath);
                }
            }
            Files.copy(inputStream, tempFileAbsolutePath, StandardCopyOption.REPLACE_EXISTING);
            setTempFileCache(objectName, tempFileAbsolutePath);
            setWaitingUploadCache(objectName, tempFileAbsolutePath);
            // 稍后执行真正的上传, 在 checkUpload 方法里
            return true;
        } catch (IOException e) {
            log.warn(e.getMessage(), e);
            return false;
        }
    }

    /**
     * 获取文件名列表
     * @param objectName objectName
     * @return object下的文件名列表
     */
    public List<String> getFileNameList(String objectName) {
        List<FileInfo> fileInfoList = getFileInfoListCache(objectName);
        List<String> fileNameList = fileInfoList.stream().map(FileInfo::getName).collect(Collectors.toList());
        fileNameList = getTmepFileNameList(objectName, fileNameList);
        return fileNameList;
    }

    public List<FileInfo> getFileInfoListCache(String objectName) {
        return fileInfoListCache.get(objectName, _ -> {
            List<FileInfo> fileInfos = ossService.getFileInfoList(objectName);
            if (fileInfos != null && !fileInfos.isEmpty()) {
                for (FileInfo fileInfo : fileInfos) {
                    setFileInfoCache(fileInfo.getKey(), fileInfo);
                }
            }
            return fileInfos;
        });
    }

    public AbstractOssObject getObject(String objectName) {
        Path path = getTempFileCache(objectName);
        if (path != null) {
            return new TempFileObject(path.toFile(), objectName, bucketName, ossService);
        }
        printOperation(ossService.getPlatform().getKey(), "getObject", objectName);
        return ossService.getAbstractOssObject(objectName);
    }

    /**
     * 删除临时文件缓存
     * @param objectName objectName
     */
    private void deleteTempFileCache(String objectName) {
        Path path = getTempFileCache(objectName);
        if (path != null) {
            clearTempFileCache(objectName);
        }
    }

    /**
     * 删除oss文件成功后，要干的事
     * @param objectName objectName
     */
    private void onDeleteSuccess(String objectName) {
        log.debug("delete success: {}", objectName);
        FileInfo fileInfo = getFileInfoCache(objectName);
        if (fileInfo != null) {
            clearFileCache(objectName);
            clearFileListCache(objectName);
        }
    }

    private void clearFileListCache(String objectName) {
        Path objectNamePath = Paths.get(objectName);
        if (objectNamePath.getNameCount() > 1) {
            String pathObjectName = objectNamePath.getParent().toString() + MyWebdavServlet.PATH_DELIMITER;
            fileInfoListCache.invalidate(pathObjectName);
            for (String key : fileInfoListCache.asMap().keySet()) {
                if (key.startsWith(objectName)) {
                    fileInfoListCache.invalidate(key);
                }
            }
        } else {
            fileInfoListCache.invalidate(objectName);
            fileInfoListCache.invalidate("");
        }
    }

    private void clearFileCache(String objectName) {
        if (objectName.endsWith("/")) {
            fileInfoCache.invalidate(objectName.substring(0,objectName.length() - 1));
            for (String key : fileInfoCache.asMap().keySet()) {
                if (key.startsWith(objectName)) {
                    fileInfoCache.invalidate(key);
                }
            }
        } else {
            fileInfoCache.invalidate(objectName);
        }
    }

    /**
     * 上传至oos成功后，要干的事
     * @param objectName objectName
     * @param tempFileAbsolutePath 临时文件绝对路径
     */
    public void onUploadSuccess(String objectName, Path tempFileAbsolutePath) {
        log.debug("put file success: {}", objectName);
        setFileInfoCache(objectName, newFileInfo(objectName, tempFileAbsolutePath.toFile()));
        clearTempFileCache(objectName);
        clearFileListCache(objectName);
        removeWaitingUploadCache(objectName);
    }

    /**
     * 上传至oos成功后，要干的事
     * @param objectName objectName
     * @param fileSize 文件大小
     */
    public void onUploadSuccess(String objectName, Long fileSize) {
        log.debug("upload file success: {}", objectName);
        setFileInfoCache(objectName, newFileInfo(objectName, fileSize));
        clearTempFileCache(objectName);
        clearFileListCache(objectName);
        removeWaitingUploadCache(objectName);
    }

    /**
     * 在oss创建目录成功后，要干的事
     * @param objectName objectName
     * @param fileInfo FileInfo
     */
    private void onMkdirSuccess(String objectName, FileInfo fileInfo) {
        log.debug("mkdir success: {}", objectName);
        setFileInfoCache(objectName, fileInfo);
        clearFileListCache(objectName);
    }

    /**
     * 刷新缓存
     * @param objectName objectName
     */
    private void refresh(String objectName) {
        if (objectName.equals("/")) {
            getFileNameList(objectName);
        } else {
            if (objectName.length() > 1) {
                getFileNameList(objectName + "/");
            } else {
                getFileNameList(objectName);
            }
        }
    }

    /**
     * 获取临时文件名列表
     * @param objectName objectName
     * @param fileNameList object下的文件名列表
     * @return object下的文件名列表 + object下的临时文件名列表
     */
    private List<String> getTmepFileNameList(String objectName, List<String> fileNameList) {
        if (fileNameList == null) {
            fileNameList = new ArrayList<>();
        }
        String objectParentName = objectName;
        if (objectParentName.endsWith("/")) {
            objectParentName = objectParentName.substring(0, objectParentName.length() - 1);
        }
        Set<String> nameList = getTempFileListCache(objectParentName);
        if (nameList != null) {
            fileNameList.addAll(nameList);
        }
        return fileNameList;
    }

    /**
     * <p>检查是否有需要上传的文件 </p>
     * 有等待上传的文件且文件的最后修改时间大于5秒就上传 <br/>
     * 该方法每秒执行一次 <br/>
     */
    private void checkUpload() {
        if (waitingUploadCache.estimatedSize() < 1) {
            return;
        }
        getWaitingUploadCacheMap().forEach((objectName, tempFileAbsolutePath) -> {
            long lastModified = tempFileAbsolutePath.toFile().lastModified();
            // 临时文件的最后修改时间大于5秒就上传
            if ((System.currentTimeMillis() - lastModified) > 5000) {
                removeWaitingUploadCache(objectName);
                Completable.fromAction(() -> ossService.uploadFile(tempFileAbsolutePath, objectName))
                        .subscribeOn(Schedulers.io())
                        .doOnError(e -> log.error(e.getMessage(), e))
                        .onErrorComplete()
                        .subscribe();
            }
        });
    }

    public void addFileInfoList(String objectName, List<FileInfo> fileInfoList, S3ObjectSummary s3ObjectSummary) {
        if (!s3ObjectSummary.getKey().equals(objectName)) {
            FileInfo fileInfo = getFileInfo(s3ObjectSummary);
            fileInfoList.add(fileInfo);
        } else {
            FileInfo fileInfo = getFileInfoCache(objectName);
            if (fileInfo == null) {
                setFileInfoCache(objectName, newFileInfo(objectName));
            }
        }
    }

    public FileInfo getFileInfo(S3ObjectSummary objectSummary) {
        FileInfo fileInfo = new FileInfo();
        fileInfo.setSize(objectSummary.getSize());
        fileInfo.setKey(objectSummary.getKey());
        fileInfo.setETag(objectSummary.getETag());
        fileInfo.setLastModified(objectSummary.getLastModified());
        fileInfo.setBucketName(objectSummary.getBucketName());
        return fileInfo;
    }

    public FileInfo newFileInfo(String objectName) {
        return newFileInfo(objectName, bucketName);
    }

    public static FileInfo newFileInfo(String objectName, String bucketName) {
        FileInfo fileInfo = new FileInfo();
        fileInfo.setSize(0);
        fileInfo.setKey(objectName);
        fileInfo.setLastModified(new Date());
        fileInfo.setBucketName(bucketName);
        return fileInfo;
    }

    public FileInfo newFileInfo(String objectName, File file) {
        return newFileInfo(objectName, bucketName, file);
    }

    public static FileInfo newFileInfo(String objectName, String bucketName, File file) {
        FileInfo fileInfo = new FileInfo();
        fileInfo.setSize(file.length());
        fileInfo.setKey(objectName);
        fileInfo.setLastModified(new Date(file.lastModified()));
        fileInfo.setBucketName(bucketName);
        return fileInfo;
    }

    private FileInfo newFileInfo(String objectName, Long fileSize) {
        FileInfo fileInfo = new FileInfo();
        fileInfo.setSize(fileSize);
        fileInfo.setKey(objectName);
        fileInfo.setLastModified(new Date());
        fileInfo.setBucketName(bucketName);
        return fileInfo;
    }

    /**
     * 获取object的父级object
     * @param objectName objectName
     * @return 父级objectName, 结尾不带"/"
     */
    private String getObjectParentName(String objectName) {
        Path path = Paths.get(objectName);
        String objectParentName = "";
        if (path.getNameCount() > 1) {
            objectParentName = path.getParent().toString();
        }
        return objectParentName;
    }

    private void setFileInfoCache(String key, FileInfo fileInfo) {
        if (key.length() > 1 && key.endsWith("/")) {
            key = key.substring(0, key.length() - 1);
        }
        fileInfoCache.put(key, fileInfo);
    }

    private FileInfo getFileInfoCache(String key) {
        if (key.length() > 1 && key.endsWith("/")) {
            key = key.substring(0, key.length() - 1);
        }
        FileInfo fileInfo = fileInfoCache.getIfPresent(key);
        if (fileInfo == null) {
            Path path = getTempFileCache(key);
            if (path != null) {
                fileInfo = newFileInfo(key, path.toFile());
            }
        }
        return fileInfo;
    }

    public void printOperation(String platform, String operation, String objectName) {
        log.debug("{}, {}, {}", platform, operation, objectName);
    }

    /**
     * 设置临时文件缓存
     * @param objectName objectName
     * @param tempFileAbsolutePath 临时文件绝对路径
     */
    private void setTempFileCache(String objectName, Path tempFileAbsolutePath) {
        tempFileCache.put(objectName, tempFileAbsolutePath);
        // setTempFileListCache
        String objectParentName = getObjectParentName(objectName);
        Set<String> fileNameList = getTempFileListCache(objectParentName);
        if (fileNameList == null) {
            fileNameList = new HashSet<>();
        }
        fileNameList.add(tempFileAbsolutePath.getFileName().toString());
        setTempFileListCache(objectParentName, fileNameList);
    }


    /**
     * 清理临时文件缓存
     * @param objectName objectName
     */
    private void clearTempFileCache(String objectName) {
        Path path = getTempFileCache(objectName);
        if (path != null) {
            tempFileCache.invalidate(objectName);
            try {
                // 删除临时文件
                Files.delete(path);
            } catch (IOException e) {
                log.warn(e.getMessage(), e);
            }
        }
        String objectParentName = getObjectParentName(objectName);
        Set<String> fileNameList = getTempFileListCache(objectParentName);
        if (fileNameList != null) {
            String objectFileName = Paths.get(objectName).getFileName().toString();
            if (fileNameList.contains(objectFileName)) {
                fileNameList.remove(objectFileName);
                setTempFileListCache(objectParentName, fileNameList);
            }
            if (fileNameList.isEmpty()) {
                tempFileListCache.invalidate(objectParentName);
            }
        }
    }

    private Set<String> getTempFileListCache(String objectParentName) {
        return tempFileListCache.getIfPresent(objectParentName);
    }

    private void setTempFileListCache(String objectParentName, Set<String> fileNameList) {
        tempFileListCache.put(objectParentName, fileNameList);
    }

    private Path getTempFileCache(String objectName) {
        return tempFileCache.getIfPresent(objectName);
    }

    private void setWaitingUploadCache(String objectName, Path tempFileAbsolutePath) {
        waitingUploadCache.put(objectName, tempFileAbsolutePath);
    }

    private Map<String, Path> getWaitingUploadCacheMap() {
        return waitingUploadCache.asMap();
    }

    private void removeWaitingUploadCache(String objectName) {
        waitingUploadCache.invalidate(objectName);
    }

    public void setObjectNameLock(String objectName) {
        objectNameLock.add(objectName);
    }

    public void removeObjectNameLock(String objectName) {
        objectNameLock.remove(objectName);
    }

    public boolean isLock(String objectName) {
        if (objectNameLock.contains(objectName)) {
            return true;
        }
        return objectNameLock.stream().anyMatch(objectName::startsWith);
    }

    public String getContentType(String objectName) {
        String contentType = FileContentTypeUtils.getContentType(FileUtil.getSuffix(objectName));
        if (CharSequenceUtil.isBlank(contentType)) {
            contentType = "application/octet-stream";
        }
        return contentType;
    }

    public void clearCache(String objectName) {
        clearFileCache(objectName);
        clearFileListCache(objectName);
    }

    public void closePrint() {
        log.debug("platform: {}, bucketName: {} shutdown... {}", this.ossService.getPlatform().getValue(), bucketName, this.ossService.hashCode());
    }
}
