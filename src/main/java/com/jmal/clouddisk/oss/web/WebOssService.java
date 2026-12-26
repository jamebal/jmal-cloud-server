package com.jmal.clouddisk.oss.web;

import cn.hutool.core.convert.Convert;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.IORuntimeException;
import cn.hutool.core.io.IoUtil;
import cn.hutool.core.io.file.PathUtil;
import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.ReUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.ShareBaseInfoDTO;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadResponse;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.FileIntroVO;
import com.jmal.clouddisk.oss.AbstractOssObject;
import com.jmal.clouddisk.oss.BaseOssService;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.FileInfo;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.oss.PlatformOSS;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IFileVersionService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.CommonUserFileService;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.FileSortService;
import com.jmal.clouddisk.service.impl.MessageService;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.FileContentTypeUtils;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.FileResponsePolicy;
import com.jmal.clouddisk.util.ImageExifUtil;
import com.jmal.clouddisk.util.MyFileUtils;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.webdav.MyWebdavServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.jetbrains.annotations.NotNull;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
@Slf4j
@RequiredArgsConstructor
public class WebOssService {

    private static final List<String> PROXY_REQUEST_HEADERS = List.of(HttpHeaders.RANGE, HttpHeaders.IF_RANGE,
            HttpHeaders.IF_MATCH, HttpHeaders.IF_NONE_MATCH, HttpHeaders.IF_MODIFIED_SINCE, HttpHeaders.IF_UNMODIFIED_SINCE);

    private final WebOssCommonService webOssCommonService;

    private final IFileDAO fileDAO;

    private final MessageService messageService;

    private final CommonFileService commonFileService;

    private final CommonUserFileService commonUserFileService;

    private final FileProperties fileProperties;

    private final IFileVersionService fileVersionService;

    private final CommonUserService userService;

    private final IShareDAO shareDAO;

    static final long LIST_PARTS_CACHE_MAX_SIZE = 2048;
    private static final Duration LIST_PARTS_CACHE_EXPIRE_AFTER_ACCESS = Duration.ofHours(6);
    static final int MAX_OSS_PARTS = 10_000;

    /***
     * 断点恢复上传缓存(已上传的分片缓存)
     * key: uploadId
     * value: 已上传的分片号列表
     */
    private static final Cache<String, CopyOnWriteArrayList<Integer>> LIST_PARTS_CACHE = Caffeine.newBuilder()
            .maximumSize(LIST_PARTS_CACHE_MAX_SIZE)
            .expireAfterAccess(LIST_PARTS_CACHE_EXPIRE_AFTER_ACCESS)
            .build();

    static Cache<String, CopyOnWriteArrayList<Integer>> getListPartsCache() {
        return LIST_PARTS_CACHE;
    }

    public List<Map<String, String>> getPlatformList() {
        List<Map<String, String>> maps = new ArrayList<>(PlatformOSS.values().length);
        for (PlatformOSS platformOSS : PlatformOSS.values()) {
            Map<String, String> map = new HashMap<>(2);
            map.put("value", platformOSS.getKey());
            map.put("label", platformOSS.getValue());
            maps.add(map);
        }
        return maps;
    }

    public static String getObjectName(Path prePath, String ossPath, boolean isFolder) {
        // 判断prePath是否为url编码过的，如果是则解码
        String prePathStr = prePath.toString();
        String decodedPathStr = FileNameUtils.decodeAndCheckPath(prePathStr);
        if (!prePathStr.equals(decodedPathStr)) {
            prePath = Paths.get(decodedPathStr);
        }
        String name = "";
        int ossPathCount = Paths.get(ossPath).getNameCount();
        if (prePath.getNameCount() > ossPathCount) {
            name = prePath.subpath(ossPathCount, prePath.getNameCount()).toString();
            if (!name.endsWith("/") && isFolder) {
                name = name + "/";
            }
        }
        return FileNameUtils.decodeAndCheckPath(name);
    }

    public static String getFilenameFromObjectName(String objectName) {
        return Paths.get(objectName).getFileName().toString();
    }

    public ResponseResult<Object> searchFileAndOpenOssFolder(Path prePth, UploadApiParamDTO upload) {
        String ossPath = CaffeineUtil.getOssPath(prePth);
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        messageService.pushMessage(upload.getUsername(), new Constants.UploaderOption(Constants.OSS_CHUNK_SIZE, ossService.getProxyEnabled()), Constants.UPLOADER_CHUNK_SIZE);
        if (ossPath == null) {
            return ResultUtil.success().setData(new ArrayList<>(0)).setCode(0);
        }
        return getOssFileList(ossPath, prePth, upload);
    }

    public ResponseResult<Object> getOssFileList(String ossPath, Path prePth, UploadApiParamDTO upload) {
        ResponseResult<Object> result = ResultUtil.genResult();
        result.setData(Collections.emptyList());
        result.setCount(0);
        List<FileIntroVO> fileIntroVOList;
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, true);
        List<FileInfo> list = ossService.getFileInfoListCache(objectName);
        if (!list.isEmpty()) {
            String userId = null;
            if (upload != null) {
                userId = upload.getUserId();
            }
            if (CharSequenceUtil.isNotBlank(userId)) {
                userId = userService.getUserIdByUserName(WebOssCommonService.getUsernameByOssPath(ossPath));
            }

            // 过滤条件
            list = filterOther(upload, list);
            result.setCount(list.size());

            // 设置附加属性
            fileIntroVOList = setAdditionalAttributes(ossPath, upload, list, objectName, userId);

            // 排序
            fileIntroVOList = getSortFileList(upload, fileIntroVOList);
            // 分页
            if (upload != null && upload.getPageIndex() != null && upload.getPageSize() != null) {
                fileIntroVOList = getPageFileList(fileIntroVOList, upload.getPageSize(), upload.getPageIndex());
            }
            result.setData(fileIntroVOList);
        }
        return result;
    }

    /**
     * 设置附加属性
     *
     * @param ossPath     ossPath
     * @param upload      upload
     * @param list        list
     * @param objectName  objectName
     * @param finalUserId finalUserId
     */
    @NotNull
    private List<FileIntroVO> setAdditionalAttributes(String ossPath, UploadApiParamDTO upload, List<FileInfo> list, String objectName, String finalUserId) {
        List<FileIntroVO> fileIntroVOList;
        if (list.isEmpty()) {
            return List.of();
        }
        // 检测上级目录是否有分享属性
        ShareBaseInfoDTO shareBaseDocument = commonUserFileService.getShareBaseDocument(finalUserId, WebOssCommonService.getPath(list.getFirst().getKey(), WebOssCommonService.getOssRootFolderName(ossPath)));

        List<FileDocument> fileDocumentList = getFileDocuments(ossPath, objectName);

        // 删除fileDocumentList里面有而fileIntroVOList没有的数据
        List<String> fileDocumentIds = fileDocumentList.stream().map(fileDocument -> fileDocument.getId().substring(ossPath.length())).toList();
        List<String> fileIntroVOIds = list.stream().map(FileInfo::getKey).toList();
        List<String> deleteIds = fileDocumentIds.stream().filter(id -> !fileIntroVOIds.contains(id)).toList();
        if (!deleteIds.isEmpty()) {
            fileDAO.removeByIdIn(deleteIds);
        }

        // 添加fileIntroVOList里有而fileDocumentList里没有的列表
        List<FileDocument> listToBeAdded = new ArrayList<>();

        // 配置属性
        fileIntroVOList = list.stream().map(fileInfo -> {
            FileIntroVO fileIntroVO = fileInfo.toFileIntroVO(ossPath, finalUserId);
            if (upload != null && BooleanUtil.isTrue(upload.getPathAttachFileName())) {
                fileIntroVO.setPath(fileIntroVO.getPath() + fileIntroVO.getName());
            }
            // 设置文件的额外属性:分享属性和收藏属性
            FileDocument fileDocument = fileDocumentList.stream().filter(f -> f.getId().equals(fileIntroVO.getId())).findFirst().orElse(null);
            if (shareBaseDocument != null) {
                fileIntroVO.setIsPrivacy(Convert.toBool(shareBaseDocument.getIsPrivacy(), null));
                fileIntroVO.setExpiresAt(Convert.toLong(shareBaseDocument.getExpireDate(), null));
                fileIntroVO.setIsShare(true);
                if (shareBaseDocument.getOperationPermissionList() != null) {
                    List<OperationPermission> operationPermissionList = Convert.toList(OperationPermission.class, shareBaseDocument.getOperationPermissionList());
                    fileIntroVO.setOperationPermissionList(operationPermissionList);
                }
                if (fileDocument == null) {
                    FileDocument fileDocumentToBeAdded = fileInfo.toFileDocument(ossPath, finalUserId);
                    fileDocumentToBeAdded.setIsPrivacy(fileIntroVO.getIsPrivacy());
                    fileDocumentToBeAdded.setExpiresAt(fileIntroVO.getExpiresAt());
                    fileDocumentToBeAdded.setIsShare(fileIntroVO.getIsShare());
                    fileDocumentToBeAdded.setOperationPermissionList(fileIntroVO.getOperationPermissionList());
                    fileDocumentToBeAdded.setExtractionCode(Convert.toStr(shareBaseDocument.getExtractionCode(), null));
                    fileDocumentToBeAdded.setShareId(Convert.toStr(shareBaseDocument.getShareId(), null));
                    listToBeAdded.add(fileDocumentToBeAdded);
                }
            }
            if (fileDocument != null) {
                fileIntroVO.setIsFavorite(fileDocument.getIsFavorite());
                fileIntroVO.setIsPrivacy(fileDocument.getIsPrivacy());
                fileIntroVO.setShareBase(fileDocument.getShareBase());
                fileIntroVO.setExpiresAt(fileDocument.getExpiresAt());
                fileIntroVO.setIsShare(fileDocument.getIsShare());
                fileIntroVO.setOperationPermissionList(fileDocument.getOperationPermissionList());
            }
            return fileIntroVO;
        }).toList();

        // 添加fileIntroVOList里有而fileDocumentList里没有的列表
        if (!listToBeAdded.isEmpty()) {
            fileDAO.saveAll(listToBeAdded);
        }
        return fileIntroVOList;
    }

    /**
     * 查询object目录下是否有额外属性,有就返回List<FileDocument>
     *
     * @param ossPath    ossPath
     * @param objectName objectName必须为目录
     * @return List<FileDocument>
     */
    private List<FileDocument> getFileDocuments(String ossPath, String objectName) {
        if (!objectName.isEmpty() && !objectName.endsWith("/")) {
            return new ArrayList<>();
        }
        String parentName = Paths.get(objectName).getFileName().toString();
        String path = WebOssCommonService.getPath(objectName, WebOssCommonService.getOssRootFolderName(ossPath));
        if (!parentName.isEmpty()) {
            path += parentName + MyWebdavServlet.PATH_DELIMITER;
        }
        String userId = userService.getUserIdByUserName(WebOssCommonService.getUsernameByOssPath(ossPath));
        return fileDAO.findByPath(userId, path);
    }

    private static List<FileInfo> filterOther(UploadApiParamDTO upload, List<FileInfo> fileInfoList) {
        if (upload != null && BooleanUtil.isTrue(upload.getJustShowFolder())) {
            // 只显示文件夹
            return fileInfoList.stream().filter(FileInfo::isFolder).toList();
        }
        return fileInfoList;
    }

    private List<FileIntroVO> getSortFileList(UploadApiParamDTO upload, List<FileIntroVO> fileIntroVOList) {
        if (upload == null) {
            return fileIntroVOList;
        }
        String order = upload.getOrder();
        if (!CharSequenceUtil.isBlank(order)) {
            String sortableProp = upload.getSortableProp();
            // 按文件大小排序
            if ("size".equals(sortableProp)) {
                if (Constants.DESCENDING.equals(order)) {
                    // 倒序
                    fileIntroVOList = fileIntroVOList.stream().sorted(commonFileService::compareBySizeDesc).toList();
                } else {
                    // 正序
                    fileIntroVOList = fileIntroVOList.stream().sorted(commonFileService::compareBySize).toList();
                }
            }
            // 按文件最近修改时间排序
            if (Constants.UPDATE_DATE.equals(sortableProp)) {
                if (Constants.DESCENDING.equals(order)) {
                    // 倒序
                    fileIntroVOList = fileIntroVOList.stream().sorted(commonFileService::compareByUpdateDateDesc).toList();
                } else {
                    // 正序
                    fileIntroVOList = fileIntroVOList.stream().sorted(commonFileService::compareByUpdateDate).toList();
                }
            }
        }
        // 默认按文件排序
        fileIntroVOList = FileSortService.sortByFileName(upload.getSortableProp(), fileIntroVOList, order);
        return fileIntroVOList;
    }

    public List<FileIntroVO> getPageFileList(List<FileIntroVO> fileIntroVOList, int pageSize, int pageIndex) {
        List<FileIntroVO> pageList = new ArrayList<>();
        int startIndex = (pageIndex - 1) * pageSize;
        int endIndex = Math.min(startIndex + pageSize, fileIntroVOList.size());
        for (int i = startIndex; i < endIndex; i++) {
            pageList.add(fileIntroVOList.get(i));
        }
        return pageList;
    }

    public Optional<FileIntroVO> readToText(String ossPath, Path prePth, Boolean content) {
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, false);
        try (AbstractOssObject abstractOssObject = ossService.getAbstractOssObject(objectName);
             InputStream inputStream = abstractOssObject.getInputStream()) {
            FileIntroVO fileIntroVO = new FileIntroVO();
            FileInfo fileInfo = abstractOssObject.getFileInfo();
            if (fileInfo != null && inputStream != null) {
                String userId = userService.getUserIdByUserName(WebOssCommonService.getUsernameByOssPath(ossPath));
                fileIntroVO = fileInfo.toFileIntroVO(ossPath, userId);
                if (BooleanUtil.isTrue(content)) {
                    String context = IoUtil.read(inputStream, StandardCharsets.UTF_8);
                    fileIntroVO.setContentText(context);
                }
            }
            return Optional.of(fileIntroVO);
        } catch (IOException e) {
            log.error(e.getMessage(), e);
        }
        return Optional.empty();
    }

    public StreamingResponseBody readToTextStream(String ossPath, Path prePth) {
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, false);
        return outputStream -> {
            try (AbstractOssObject abstractOssObject = ossService.getAbstractOssObject(objectName);
                 InputStream inputStream = abstractOssObject.getInputStream();
                 InputStreamReader inputStreamReader = new InputStreamReader(inputStream, StandardCharsets.UTF_8);
                 BufferedReader bufferedReader = new BufferedReader(inputStreamReader)) {
                String line;
                while ((line = bufferedReader.readLine()) != null) {
                    outputStream.write(line.getBytes(StandardCharsets.UTF_8));
                    outputStream.write(Constants.NEWLINE);
                    outputStream.flush();
                }
            } catch (IOException e) {
                log.error(e.getMessage(), e);
            }
        };
    }

    public UploadResponse checkExist(String ossPath, Path prePth) {
        UploadResponse uploadResponse = new UploadResponse();
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, false);
        if (ossService.doesObjectExist(objectName)) {
            // 对象已存在
            uploadResponse.setPass(true);
            uploadResponse.setExist(true);
            return uploadResponse;
        }
        return uploadResponse;
    }

    public UploadResponse checkChunk(String ossPath, Path prePth, UploadApiParamDTO upload) {
        UploadResponse uploadResponse = new UploadResponse();
        int totalChunks = validateTotalChunks(upload.getTotalChunks());
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, false);
        String uploadId = ossService.getUploadId(objectName);
        if (CharSequenceUtil.isBlank(uploadId)) {
            throw new CommonException(ExceptionType.SYSTEM_ERROR.getCode(), "初始化分片上传失败");
        }
        // 已上传的分片号
        CopyOnWriteArrayList<Integer> chunks = getCachedParts(ossService, objectName, uploadId);
        // 返回已存在的分片
        uploadResponse.setResume(chunks);
        if (totalChunks == chunks.size()) {
            // 文件不存在,并且已经上传了所有的分片,则合并保存文件
            ossService.completeMultipartUpload(objectName, uploadId, upload.getTotalSize());
            // 清除缓存
            removeListPartsCache(uploadId);
            webOssCommonService.notifyCreateFile(upload.getUsername(), objectName, WebOssCommonService.getOssRootFolderName(ossPath));
            FileDocument fileDocument = getFileDocumentByOssPath(ossPath, upload, objectName);
            webOssCommonService.afterUploadComplete(objectName, ossPath, fileDocument);
        }
        uploadResponse.setUpload(true);
        return uploadResponse;
    }

    private static FileDocument getFileDocumentByOssPath(String ossPath, UploadApiParamDTO upload, String objectName) {
        FileInfo fileInfo = new FileInfo(objectName, upload.getIdentifier(), upload.getTotalSize(), new Date());
        return fileInfo.toFileDocument(ossPath, upload.getUserId());
    }

    public UploadResponse mergeFile(String ossPath, Path prePth, UploadApiParamDTO upload) {
        UploadResponse uploadResponse = new UploadResponse();
        if (upload.getTotalChunks() != null) {
            validateTotalChunks(upload.getTotalChunks());
        }

        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, false);
        String uploadId = ossService.getUploadId(objectName);
        if (CharSequenceUtil.isBlank(uploadId)) {
            throw new CommonException(ExceptionType.FAIL_MERGE_FILE);
        }
        ossService.completeMultipartUpload(objectName, uploadId, upload.getTotalSize());
        // 清除缓存
        removeListPartsCache(uploadId);
        webOssCommonService.notifyCreateFile(upload.getUsername(), objectName, WebOssCommonService.getOssRootFolderName(ossPath));
        FileDocument fileDocument = getFileDocumentByOssPath(ossPath, upload, objectName);
        webOssCommonService.afterUploadComplete(objectName, ossPath, fileDocument);
        uploadResponse.setUpload(true);
        return uploadResponse;
    }

    /**
     * 清除分片缓存
     *
     * @param uploadId uploadId
     */
    private static void removeListPartsCache(String uploadId) {
        if (uploadId != null) {
            LIST_PARTS_CACHE.invalidate(uploadId);
        }
    }

    public UploadResponse upload(String ossPath, Path prePth, UploadApiParamDTO upload) throws IOException {
        UploadResponse uploadResponse = new UploadResponse();

        Integer currentChunkSize = upload.getCurrentChunkSize();
        Long totalSize = upload.getTotalSize();
        MultipartFile file = upload.getFile();
        if (currentChunkSize == null || totalSize == null || file == null || currentChunkSize < 0
                || currentChunkSize.longValue() > totalSize) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE);
        }

        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, false);

        if (currentChunkSize.longValue() == totalSize) {
            // 没有分片,直接存
            try (InputStream inputStream = file.getInputStream()) {
                ossService.uploadFile(inputStream, objectName, currentChunkSize);
            }
            webOssCommonService.notifyCreateFile(upload.getUsername(), objectName, WebOssCommonService.getOssRootFolderName(ossPath));
            FileDocument fileDocument = getFileDocumentByOssPath(ossPath, upload, objectName);
            webOssCommonService.afterUploadComplete(objectName, ossPath, fileDocument);
        } else {
            int totalChunks = validateTotalChunks(upload.getTotalChunks());
            int chunkNumber = validateChunkNumber(upload.getChunkNumber(), totalChunks);
            // 上传分片
            String uploadId = ossService.getUploadId(objectName);
            if (CharSequenceUtil.isBlank(uploadId)) {
                uploadResponse.setUpload(false);
                return uploadResponse;
            }

            // 已上传的分片号列表
            CopyOnWriteArrayList<Integer> chunks = getCachedParts(ossService, objectName, uploadId);

            // 上传本次的分片
            boolean success;
            try (InputStream inputStream = file.getInputStream()) {
                success = ossService.uploadPart(inputStream, objectName, currentChunkSize, chunkNumber, uploadId);
            }
            if (!success) {
                // 上传分片失败
                uploadResponse.setUpload(false);
                return uploadResponse;
            }

            // 去重写入缓存，避免重复上传同一分片号导致列表膨胀
            chunks.addIfAbsent(chunkNumber);
            LIST_PARTS_CACHE.put(uploadId, chunks);
            // 检测是否已经上传完了所有分片,上传完了则需要合并
            if (chunks.size() == totalChunks) {
                uploadResponse.setMerge(true);
            }
        }
        uploadResponse.setUpload(true);
        return uploadResponse;
    }

    private static CopyOnWriteArrayList<Integer> getCachedParts(IOssService ossService, String objectName, String uploadId) {
        return LIST_PARTS_CACHE.get(uploadId, _ -> {
            CopyOnWriteArrayList<Integer> loaded = ossService.getListParts(objectName, uploadId);
            CopyOnWriteArrayList<Integer> deduplicated = new CopyOnWriteArrayList<>();
            if (loaded != null) {
                for (Integer partNumber : loaded) {
                    if (partNumber != null) {
                        deduplicated.addIfAbsent(partNumber);
                    }
                }
            }
            return deduplicated;
        });
    }

    private static int validateTotalChunks(Integer totalChunks) {
        if (totalChunks == null || totalChunks < 1 || totalChunks > MAX_OSS_PARTS) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "分片总数必须在1到10000之间");
        }
        return totalChunks;
    }

    private static int validateChunkNumber(Integer chunkNumber, int totalChunks) {
        if (chunkNumber == null || chunkNumber < 1 || chunkNumber > totalChunks) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "非法的分片序号");
        }
        return chunkNumber;
    }

    public String mkdir(String ossPath, Path prePth) {
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, true);
        ossService.mkdir(objectName);
        String username = WebOssCommonService.getUsernameByOssPath(ossPath);
        webOssCommonService.notifyCreateFile(username, objectName, WebOssCommonService.getOssRootFolderName(ossPath));
        webOssCommonService.afterUploadComplete(objectName, ossPath, null);
        return ossPath.substring(1) + MyWebdavServlet.PATH_DELIMITER + objectName;
    }

    public void rename(String ossPath, String pathName, String newFileName, String operator) {
        boolean isFolder = pathName.endsWith("/");
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(Paths.get(pathName), ossPath, isFolder);
        Path newFilePath = Paths.get(Paths.get(pathName).getParent().toString(), newFileName);
        String destinationObjectName;
        if (!isFolder) {
            destinationObjectName = getObjectName(newFilePath, ossPath, false);
        } else {
            destinationObjectName = getObjectName(newFilePath, ossPath, true);
        }
        // 复制
        List<String> copiedList = ossService.copyObject(objectName, destinationObjectName);
        if (!copiedList.isEmpty()) {
            // 删除
            ossService.delete(objectName);
        } else {
            throw new CommonException(ExceptionType.SYSTEM_ERROR.getCode(), "重命名失败");
        }
        // 修改历史文件中的filename
        String username = WebOssCommonService.getUsernameByOssPath(ossPath);
        String sourceFileId = WebOssCommonService.getFileId(WebOssCommonService.getOssRootFolderName(ossPath), objectName, username);
        String destinationFileId = WebOssCommonService.getFileId(WebOssCommonService.getOssRootFolderName(ossPath), destinationObjectName, username);
        fileVersionService.rename(sourceFileId, destinationFileId);
        // 通知文件创建成功
        webOssCommonService.notifyCreateFile(WebOssCommonService.getUsernameByOssPath(ossPath), objectName, WebOssCommonService.getOssRootFolderName(ossPath));
        String rootFolderName = WebOssCommonService.getOssRootFolderName(ossPath);
        Path fromPath = Paths.get(rootFolderName, objectName);
        Path toPath = Paths.get(rootFolderName, destinationObjectName);
        commonFileService.pushMessageOperationFileSuccess(fromPath.toString(), toPath.toString(), operator, "重命名");
        renameAfter(ossPath, pathName, isFolder, objectName, newFilePath);
    }

    private void renameAfter(String ossPath, String pathName, boolean isFolder, String objectName, Path newFilePath) {
        // 删除临时文件，如果有的话
        deleteTemp(ossPath, objectName);
        // 检查该目录是否有其他依赖的缓存等等。。
        List<FileDocument> fileDocumentList = fileDAO.findAllAndRemoveByIdPrefix(pathName);
        String newFullPathName = newFilePath.toString();
        if (isFolder) {
            newFullPathName += MyWebdavServlet.PATH_DELIMITER;
        }
        // 修改关联的分享文件
        String username = WebOssCommonService.getUsernameByOssPath(ossPath);
        String newPathName = newFullPathName.substring(username.length());
        String oldPath = pathName.substring(username.length());
        List<FileDocument> newList = new ArrayList<>();
        for (FileDocument fileDocument : fileDocumentList) {
            String oldId = fileDocument.getId();
            String newId = CharSequenceUtil.replace(oldId, pathName, newFullPathName);
            String newPath = CharSequenceUtil.replace(fileDocument.getPath(), oldPath, newPathName);
            fileDocument.setId(newId);
            fileDocument.setPath(newPath);
            if (pathName.endsWith(oldId)) {
                fileDocument.setName(newFilePath.getFileName().toString());
            }
            newList.add(fileDocument);
        }
        if (!newList.isEmpty()) {
            fileDAO.saveAll(newList);
        }
        // 修改关联的分享配置
        List<ShareDO> shareDOList = shareDAO.findAllAndRemoveByFileIdPrefix(pathName);
        List<ShareDO> newShareDOList = new ArrayList<>();
        for (ShareDO shareDO : shareDOList) {
            String oldFileId = shareDO.getFileId();
            String newFileId = CharSequenceUtil.replace(oldFileId, pathName, newFullPathName);
            shareDO.setFileId(newFileId);
            if (pathName.endsWith(oldFileId)) {
                shareDO.setFileName(newFilePath.getFileName().toString());
            }
            newShareDOList.add(shareDO);
        }
        if (!newShareDOList.isEmpty()) {
            shareDAO.saveAll(newShareDOList);
        }
        // 修改关联的挂载文件
        List<FileDocument> mountFileDocumentList = fileDAO.findAllAndRemoveByMountFileIdPrefix(pathName);
        List<FileDocument> newMountFileDocumentList = new ArrayList<>();
        for (FileDocument fileDocument : mountFileDocumentList) {
            String oldMountFileId = fileDocument.getMountFileId();
            String newMountFileId = CharSequenceUtil.replace(oldMountFileId, pathName, newFullPathName);
            fileDocument.setMountFileId(newMountFileId);
            if (pathName.endsWith(oldMountFileId)) {
                fileDocument.setName(newFilePath.getFileName().toString());
            }
            newMountFileDocumentList.add(fileDocument);
        }
        if (!newMountFileDocumentList.isEmpty()) {
            fileDAO.saveAll(newMountFileDocumentList);
        }
    }

    /**
     * 删除临时文件，如果有的话
     *
     * @param ossPath    ossPath
     * @param objectName objectName
     */
    private void deleteTemp(String ossPath, String objectName) {
        Path tempFilePath = Paths.get(fileProperties.getRootDir(), ossPath, objectName);
        if (Files.exists(tempFilePath)) {
            PathUtil.del(tempFilePath);
        }
    }

    public void delete(String ossPath, List<String> pathNameList) {
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        for (String pathName : pathNameList) {
            String objectName = getObjectName(Paths.get(pathName), ossPath, pathName.endsWith("/"));
            // 删除对象
            if (ossService.delete(objectName)) {
                // 删除文件历史版本，如果有的话
                deleteHistory(ossPath, objectName);
                webOssCommonService.notifyDeleteFile(ossPath, objectName);
                // 删除临时文件，如果有的话
                deleteTemp(ossPath, objectName);
                // 删除依赖，如果有的话
                List<String> fileIds = fileDAO.findIdsAndRemoveByIdPrefix(pathName);
                shareDAO.removeByFileIdIn(fileIds);
            }
        }
    }

    private void deleteHistory(String ossPath, String objectName) {
        String username = WebOssCommonService.getUsernameByOssPath(ossPath);
        String fileId = WebOssCommonService.getFileId(WebOssCommonService.getOssRootFolderName(ossPath), objectName, username);
        fileVersionService.deleteAll(fileId);
    }

    public ResponseEntity<InputStreamResource> thumbnail(String ossPath, String pathName) {
        FileDocument cached = fileDAO.findThumbnailContentInputStreamById(pathName);
        if (cached != null && cached.getInputStream() != null) {
            cached.setInputStream(FileResponsePolicy.generatedImageStream(cached.getInputStream()));
            return commonFileService.getImageInputStreamResourceEntity(cached);
        }
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(Paths.get(pathName), ossPath, false);
        try {
            FileDocument thumbnail = new FileDocument();
            thumbnail.setName(getFilenameFromObjectName(objectName));
            String suffix = FileResponsePolicy.extension(thumbnail.getName());
            String contentType = FileContentTypeUtils.getContentType(suffix);
            if (ImageExifUtil.isImageType(contentType, suffix)) {
                thumbnail.setInputStream(FileResponsePolicy.generatedImageStream(ossService.getThumbnail(objectName, 256)));
            } else {
                AbstractOssObject object = ossService.getAbstractOssObject(objectName);
                if (object != null) {
                    try {
                        thumbnail.setName(getFilenameFromObjectName(object.getKey()));
                        thumbnail.setContentType(object.getContentType());
                        // Spring closes the stream after writing, so transfer ownership of the OSS object with it.
                        thumbnail.setInputStream(new FilterInputStream(object.getInputStream()) {
                            @Override
                            public void close() throws IOException {
                                object.close();
                            }
                        });
                    } catch (Exception e) {
                        object.close();
                        throw e;
                    }
                }
            }
            return commonFileService.getImageInputStreamResourceEntity(thumbnail);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
    }

    public FileIntroVO addFile(String ossPath, Boolean isFolder, Path prePth) {
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, isFolder);
        Path tempFileAbsolutePath = Paths.get(fileProperties.getRootDir(), prePth.toString());
        if (ossService.doesObjectExist(objectName)) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "该文件已存在");
        }
        FileInfo fileInfo;
        BucketInfo bucketInfo = CaffeineUtil.getOssDiameterPrefixCache(ossPath);
        Path path = Paths.get(ossPath);
        try {
            if (BooleanUtil.isTrue(isFolder)) {
                ossService.mkdir(objectName);
                fileInfo = BaseOssService.newFileInfo(objectName, bucketInfo.getBucketName());
            } else {
                Path tempFileAbsoluteFolderPath = tempFileAbsolutePath.getParent();
                PathUtil.mkdir(tempFileAbsoluteFolderPath);
                if (!Files.exists(tempFileAbsolutePath)) {
                    Files.createFile(tempFileAbsolutePath);
                }
                ossService.uploadFile(tempFileAbsolutePath, objectName);
                fileInfo = BaseOssService.newFileInfo(objectName, bucketInfo.getBucketName(), tempFileAbsolutePath.toFile());
                Files.delete(tempFileAbsolutePath);
            }
            webOssCommonService.notifyCreateFile(path.subpath(0, 1).toString(), objectName, bucketInfo.getFolderName());
            String username = WebOssCommonService.getUsernameByOssPath(ossPath);
            FileDocument fileDocument = fileInfo.toFileDocument(ossPath, userService.getUserIdByUserName(username));
            webOssCommonService.afterUploadComplete(objectName, ossPath, fileDocument);
        } catch (IOException e) {
            log.error(e.getMessage(), e);
            throw new CommonException(ExceptionType.SYSTEM_ERROR.getCode(), "新建文件失败");
        }
        String userId = userService.getUserIdByUserName(path.subpath(0, 1).toString());
        return fileInfo.toFileIntroVO(ossPath, userId);
    }

    public void putObjectText(String ossPath, Path prePth, String contentText) {
        byte[] contentBytes = contentText.getBytes(StandardCharsets.UTF_8);
        putObject(ossPath, prePth, new ByteArrayInputStream(contentBytes), contentBytes.length);
    }


    public void putOfficeCallback(String ossPath, Path prePth, File file, long size) throws IOException {
        putObject(ossPath, prePth, new FileInputStream(file), size);
    }

    public void putObject(String ossPath, Path prePth, InputStream inputStream, long size) {
        try {
            IOssService ossService = OssConfigService.getOssStorageService(ossPath);
            String objectName = getObjectName(prePth, ossPath, false);
            ossService.write(inputStream, ossPath, objectName, size);
            FileInfo fileInfo = ossService.getFileInfo(objectName);
            webOssCommonService.notifyUpdateFile(ossPath, objectName, fileInfo);
        } finally {
            IoUtil.close(inputStream);
        }
    }

    public void download(String ossPath, Path prePth, HttpServletRequest request, HttpServletResponse response, String downloadFilename) {
        IOssService ossService = OssConfigService.getOssStorageService(ossPath);
        String objectName = getObjectName(prePth, ossPath, false);
        if (redirectExplicitDownload(ossService, objectName, downloadFilename, request, response)) {
            return;
        }
        String declaredType = (String) request.getAttribute(FileResponsePolicy.DECLARED_TYPE_ATTRIBUTE);
        String rangeHeader = request.getHeader(HttpHeaders.RANGE);
        boolean head = HttpMethod.HEAD.matches(request.getMethod());
        try {
            if (head || (CharSequenceUtil.isNotBlank(rangeHeader) && request.getHeader(HttpHeaders.IF_RANGE) == null)) {
                IOssService.ObjectHead metadata = ossService.headObject(objectName);
                if (metadata == null) {
                    response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                    return;
                }
                if (head) {
                    storedResponse(metadata.key(), objectName, downloadFilename, declaredType, metadata.contentType()).apply(response);
                    response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
                    response.setContentLengthLong(metadata.length());
                    return;
                }
                if (sendRange(ossService, objectName, downloadFilename, declaredType, rangeHeader, metadata, response)) {
                    return;
                }
            }
            try (AbstractOssObject object = ossService.getAbstractOssObject(objectName)) {
                if (object == null) {
                    response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                    return;
                }
                storedResponse(object.getKey(), objectName, downloadFilename, declaredType, object.getContentType()).apply(response);
                response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
                response.setContentLengthLong(object.getContentLength());
                IoUtil.copy(object.getInputStream(), response.getOutputStream());
            }
        } catch (ClientAbortException | IORuntimeException ignored) {
            // Client closed the stream.
        } catch (IOException e) {
            log.error(e.getMessage(), e);
        }
    }

    private boolean sendRange(IOssService ossService, String objectName, String downloadFilename, String declaredType,
            String rangeHeader, IOssService.ObjectHead metadata, HttpServletResponse response) throws IOException {
        var base = storedResponse(metadata.key(), objectName, downloadFilename, declaredType, metadata.contentType());
        long start;
        long end;
        try {
            List<HttpRange> ranges = HttpRange.parseRanges(rangeHeader);
            if (ranges.size() != 1) {
                // This backend serves one range per object request. Multi-range requests get a full response.
                return false;
            }
            start = ranges.getFirst().getRangeStart(metadata.length());
            end = ranges.getFirst().getRangeEnd(metadata.length());
            if (start >= metadata.length() || end < start) {
                throw new IllegalArgumentException("Unsatisfiable range");
            }
        } catch (IllegalArgumentException invalidRange) {
            base.apply(response);
            response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
            response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + metadata.length());
            return true;
        }
        try (AbstractOssObject region = ossService.getAbstractOssObject(objectName, start, end)) {
            if (region == null) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return true;
            }
            // The object may have changed between HEAD and GET. Check the actual region as well.
            var representation = base.forcedDownload() ? base : storedResponse(region.getKey(), objectName, downloadFilename,
                    declaredType, metadata.contentType(), region.getContentType());
            representation.apply(response);
            response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
            response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + metadata.length());
            response.setContentLengthLong(end - start + 1);
            IoUtil.copy(region.getInputStream(), response.getOutputStream());
            return true;
        }
    }

    private boolean redirectExplicitDownload(IOssService ossService, String key, String filename,
            HttpServletRequest request, HttpServletResponse response) {
        if (filename == null || !HttpMethod.GET.matches(request.getMethod()) || !"download".equals(request.getParameter("o"))
                || PROXY_REQUEST_HEADERS.stream().anyMatch(header -> request.getHeader(header) != null)
                || !Boolean.FALSE.equals(ossService.getProxyEnabled())) {
            return false;
        }
        try {
            URI target = ossService.presignBrowserAttachment(key, filename);
            if (target == null || !isUnambiguousExternalDownload(target, request)) {
                return false;
            }
            FileResponsePolicy.attachment(filename).apply(response);
            response.setHeader("Referrer-Policy", "no-referrer");
            response.setStatus(HttpServletResponse.SC_TEMPORARY_REDIRECT);
            response.setHeader(HttpHeaders.LOCATION, target.toASCIIString());
            return true;
        } catch (RuntimeException invalidTarget) {
            // Signing failed or an authority could not be verified: stream through the application.
            return false;
        }
    }

    private static boolean isUnambiguousExternalDownload(URI target, HttpServletRequest request) {
        String host = target.getHost();
        if (!"https".equalsIgnoreCase(target.getScheme()) || host == null || target.getUserInfo() != null
                || target.getFragment() != null || target.getRawQuery() == null || (target.getPort() != -1 && target.getPort() != 443)
                || CharSequenceUtil.isBlank(request.getServerName()) || sameHost(request.getServerName(), host)) {
            return false;
        }
        // Native forwarded-header handling may leave the servlet server name as the internal vhost. Also
        // compare raw/public authorities, including multiple proxy hops; reject ambiguous authority syntax.
        for (String header : List.of(HttpHeaders.HOST, "X-Forwarded-Host")) {
            for (String values : Collections.list(request.getHeaders(header))) {
                for (String authority : values.split(",", -1)) {
                    if (!differentHost(authority, host)) {
                        return false;
                    }
                }
            }
        }
        for (String values : Collections.list(request.getHeaders("Forwarded"))) {
            for (String pair : values.split("[,;]", -1)) {
                int separator = pair.indexOf('=');
                if (separator < 1) {
                    return false;
                }
                if ("host".equalsIgnoreCase(pair.substring(0, separator).trim())) {
                    String authority = pair.substring(separator + 1).trim();
                    if (authority.length() > 1 && authority.startsWith("\"") && authority.endsWith("\"")) {
                        authority = authority.substring(1, authority.length() - 1);
                    }
                    if (!differentHost(authority, host)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean differentHost(String authority, String targetHost) {
        URI origin = URI.create("https://" + authority.trim());
        return origin.getHost() != null && origin.getUserInfo() == null && origin.getRawPath().isEmpty()
                && origin.getRawQuery() == null && origin.getFragment() == null && !sameHost(origin.getHost(), targetHost);
    }

    private static boolean sameHost(String first, String second) {
        return first.toLowerCase(Locale.ROOT).replaceFirst("\\.$", "")
                .equals(second.toLowerCase(Locale.ROOT).replaceFirst("\\.$", ""));
    }

    private FileResponsePolicy.Representation storedResponse(String storedKey, String objectName,
            String downloadFilename, String... declarations) {
        String storedName = getFilenameFromObjectName(storedKey);
        String requestedName = getFilenameFromObjectName(objectName);
        String name = downloadFilename != null ? downloadFilename : requestedName;
        var type = FileResponsePolicy.stored(storedName, false, declarations);
        var requested = FileResponsePolicy.stored(requestedName, false, declarations);
        return type.forcedDownload() || requested.forcedDownload() || !type.type().equals(requested.type())
                ? FileResponsePolicy.attachment(name) : new FileResponsePolicy.Representation(type.type(), downloadFilename, false);
    }

    /**
     * 设置ossPath所关联的FileDocument
     *
     * @param userId      userId
     * @param fileId      fileId 例如: jmal/tencent/新建文件夹/屏幕录制.2020-03-04 16_36_03.gif
     * @param objectName  objectName
     * @param ossPath     ossPath 例如: /jmal/tencent
     * @param ossRootPath ossRootPath 例如: tencent
     */
    public void setOssPath(String userId, String fileId, String objectName, String ossPath, boolean ossRootPath) {
        if (objectName.endsWith("/") || objectName.isEmpty()) {
            // 设置其下的所有文件
            IOssService ossService = OssConfigService.getOssStorageService(ossPath);
            List<FileDocument> fileDocumentListOld = removeOssPathFile(userId, fileId, ossPath, ossRootPath, false);

            List<FileInfo> list = ossService.getAllObjectsWithPrefix(objectName);
            List<FileDocument> fileDocumentList = list.parallelStream().map(fileInfo -> fileInfo.toFileDocument(ossPath, userId)).toList();
            fileDocumentListOld.addAll(fileDocumentList);
            List<FileDocument> newFileDocumentList = fileDocumentListOld.stream().distinct().toList();
            // 插入oss目录下的共享文件
            fileDAO.saveAll(newFileDocumentList);
        }
    }

    /**
     * 删除ossPath所关联的FileDocument
     *
     * @param userId      userId
     * @param fileId      fileId 例如: jmal/tencent/新建文件夹/屏幕录制.2020-03-04 16_36_03.gif
     * @param ossPath     ossPath 例如: /jmal/tencent
     * @param ossRootPath ossRootPath 例如: tencent
     * @param unSetShare  移除 share 属性
     */
    public List<FileDocument> removeOssPathFile(String userId, String fileId, String ossPath, boolean ossRootPath, boolean unSetShare) {
        String path;
        if (ossRootPath) {
            path = ossPath.substring(1);
        } else {
            path = fileId;
        }
        List<FileDocument> fileDocumentList = fileDAO.findAllAndRemoveByUserIdAndIdPrefix(userId, ReUtil.escape(path));
        List<FileDocument> list = new ArrayList<>();
        for (FileDocument fileDocument : fileDocumentList) {
            if (unSetShare) {
                // 移除 share 属性
                fileDocument.setIsShare(null);
                fileDocument.setIsPrivacy(null);
                fileDocument.setExpiresAt(null);
                fileDocument.setExtractionCode(null);
                fileDocument.setShareBase(null);
            }
            // 如果 favorite 和 share 属性都没有了就过滤掉
            if (!BooleanUtil.isTrue(fileDocument.getIsFavorite()) && fileDocument.getIsShare() == null) {
                continue;
            }
            list.add(fileDocument);
        }
        return list;
    }
}
