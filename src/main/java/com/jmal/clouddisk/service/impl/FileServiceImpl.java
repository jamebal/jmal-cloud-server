package com.jmal.clouddisk.service.impl;

import cn.hutool.core.convert.Convert;
import cn.hutool.core.date.DatePattern;
import cn.hutool.core.date.LocalDateTimeUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.io.file.PathUtil;
import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.SecureUtil;
import cn.hutool.crypto.symmetric.AES;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.controller.rest.FileController;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IFileQueryDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.dao.ITrashDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.lucene.LuceneIndexQueueEvent;
import com.jmal.clouddisk.lucene.LuceneService;
import com.jmal.clouddisk.lucene.SearchFileService;
import com.jmal.clouddisk.media.VideoInfo;
import com.jmal.clouddisk.media.VideoProcessService;
import com.jmal.clouddisk.model.EditTagDTO;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.model.Music;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.OperationTips;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.Tag;
import com.jmal.clouddisk.model.TagDO;
import com.jmal.clouddisk.model.TagDTO;
import com.jmal.clouddisk.model.Trash;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadResponse;
import com.jmal.clouddisk.model.file.FileBase;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.FileIntroVO;
import com.jmal.clouddisk.model.file.dto.FileBaseAllDTO;
import com.jmal.clouddisk.model.file.dto.FileBaseDTO;
import com.jmal.clouddisk.model.file.dto.FileBaseMountDTO;
import com.jmal.clouddisk.model.file.dto.FileBaseOssPathDTO;
import com.jmal.clouddisk.model.query.SearchDTO;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.oss.web.WebOssCommonService;
import com.jmal.clouddisk.oss.web.WebOssCopyFileService;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.util.FileResponsePolicy;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.CompressUtils;
import com.jmal.clouddisk.util.FileContentTypeUtils;
import com.jmal.clouddisk.util.FileContentUtil;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.MyFileUtils;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.UploadPaths;
import com.jmal.clouddisk.webdav.MyWebdavServlet;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.apache.commons.compress.utils.Lists;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mozilla.universalchardet.ReaderFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.InputStreamResource;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Optional;

/**
 * @author jmal
 * @Description 文件管理
 * @Author jmal
 * @Date 2020-01-14 13:05
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FileServiceImpl implements IFileService {

    private final IFileDAO fileDAO;

    private final IFileQueryDAO fileQueryDAO;

    private final ITrashDAO trashDAO;

    private final IShareDAO shareDAO;

    private final CommonUserService userService;

    private final UserLoginHolder userLoginHolder;

    private final LuceneService luceneService;

    private final FileProperties fileProperties;

    private final CommonFileService commonFileService;

    private final CommonUserFileService commonUserFileService;

    private final MessageService messageService;

    private final MultipartUpload multipartUpload;

    private final WebOssService webOssService;

    private final WebOssCopyFileService webOssCopyFileService;

    private final PathService pathService;

    private final VideoProcessService videoProcessService;

    private final TagService tagService;

    private final SearchFileService searchFileService;

    private static final AES aes = SecureUtil.aes();

    private final LogService logService;

    private final ApplicationEventPublisher eventPublisher;

    private Constants.UploaderOption loadStoreUploaderOption;

    @PostConstruct
    private void init() {
        loadStoreUploaderOption = new Constants.UploaderOption(Constants.LOCAL_CHUNK_SIZE, false);
    }

    @Override
    public ResponseResult<Object> listFiles(UploadApiParamDTO upload) throws CommonException {
        ResponseResult<Object> result = ResultUtil.genResult();
        Path path = UploadPaths.userPath(upload.getUsername(), UploadPaths.directory(upload.getCurrentDirectory()));
        if (UploadPaths.ossPath(path) != null) {
            return webOssService.searchFileAndOpenOssFolder(path, upload);
        }
        String currentDirectory = commonFileService.getUserDirectory(upload.getCurrentDirectory());
        return getFileIntroVOResult(upload, currentDirectory, result);
    }

    @Override
    public ResponseResult<List<FileIntroVO>> searchFile(UploadApiParamDTO upload, String keyword)
            throws CommonException {
        SearchDTO.SearchDTOBuilder builder = SearchDTO.builder();
        builder.keyword(keyword) // 直接在builder上调用方法，而不是在searchDTO上调用set
                .currentDirectory(upload.getCurrentDirectory())
                .isFolder(upload.getIsFolder())
                .type(upload.getQueryFileType())
                .isFavorite(upload.getIsFavorite())
                .isMount(upload.getIsMount())
                .tagId(upload.getTagId())
                .folder(upload.getFolder())
                .modifyStart(upload.getQueryModifyStart())
                .modifyEnd(upload.getQueryModifyEnd())
                .sizeMin(upload.getQuerySizeMin())
                .sizeMax(upload.getQuerySizeMax())
                .searchMount(upload.getSearchMount())
                .searchOverall(upload.getSearchOverall())
                .exactSearch(upload.getExactSearch())
                .includeTagName(Convert.toBool(upload.getIncludeTagName(), true))
                .includeFileName(Convert.toBool(upload.getIncludeFileName(), true))
                .includeFileContent(Convert.toBool(upload.getIncludeFileContent(), true));
        SearchDTO searchDTO = builder.build();
        searchDTO.setPage(upload.getPageIndex());
        searchDTO.setPageSize(upload.getPageSize());
        searchDTO.setSortProp(upload.getSortableProp());
        searchDTO.setSortOrder(upload.getOrder());
        return searchFileService.searchFile(searchDTO);
    }

    @Override
    public ResponseResult<Object> searchFileAndOpenDir(UploadApiParamDTO upload, String id, String folder) {
        setTransferCaller(upload);
        String token = currentShareToken();
        FileDocument file = requireFile(id, token, true);
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            return openAuthorizedDirectory(upload, file);
        }
        Path parent = UploadPaths.directory(file.getPath());
        if (!ShareAccess.isOwner(userLoginHolder.getUserId(), file.getUserId())) {
            FileDocument directory = findParentFolder(file, parent);
            checkFilePermission(directory, token);
            return openAuthorizedDirectory(upload, directory);
        }
        String username = storageUsername(file);
        setDirectoryScope(upload, file.getUserId(), username, parent);
        return openDirectory(upload, UploadPaths.userPath(username, parent));
    }

    @Override
    public ResponseResult<Object> openAuthorizedDirectory(UploadApiParamDTO upload, FileDocument directory) {
        setDirectoryScope(upload, directory);
        return openDirectory(upload, folderStoragePath(upload.getUsername(), directory));
    }

    private ResponseResult<Object> openDirectory(UploadApiParamDTO upload, Path path) {
        if (UploadPaths.ossPath(path) != null) {
            return webOssService.searchFileAndOpenOssFolder(path, upload);
        }
        return getFileIntroVOResult(upload, upload.getCurrentDirectory(), ResultUtil.genResult());
    }

    private void setDirectoryScope(UploadApiParamDTO upload, FileDocument directory) {
        if (!Boolean.TRUE.equals(directory.getIsFolder())) {
            throw new CommonException(ExceptionType.DIR_NOT_FIND);
        }
        setDirectoryScope(upload, directory.getUserId(), storageUsername(directory), UploadPaths.documentFolder(directory));
    }

    private void setDirectoryScope(UploadApiParamDTO upload, String userId, String username, Path directory) {
        upload.setUserId(userId);
        upload.setUsername(username);
        upload.setCurrentDirectory(commonFileService.getUserDirectory(File.separator + directory));
        upload.setFolder(null);
        upload.setQueryFileType(Constants.PATH_FIELD);
        upload.setIsTrash(false);
        upload.setProps(Map.of("fileUsername", username));
    }

    private static Path folderStoragePath(String username, FileDocument folder) {
        Path expected = UploadPaths.documentFolder(folder);
        if (folder.getOssFolder() != null && !expected.equals(UploadPaths.directory(folder.getOssFolder()))) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return UploadPaths.userPath(username, expected);
    }

    private ResponseResult<Object> getFileIntroVOResult(UploadApiParamDTO upload, String currentDirectory,
            ResponseResult<Object> result) {
        upload.setCurrentDirectory(currentDirectory);
        Page<FileIntroVO> page = fileQueryDAO.getFileIntroVO(upload);
        messageService.pushMessage(upload.getUsername(), loadStoreUploaderOption, Constants.UPLOADER_CHUNK_SIZE);
        result.setData(page.getContent());
        result.setCount(page.getTotalElements());
        if (upload.getProps() != null) {
            result.setProps(upload.getProps());
        }
        return result;
    }

    /**
     * 获取文件的相对路径
     *
     * @param fileDocument FileDocument
     * @return 相对路径
     */
    private String getRelativePath(FileDocument fileDocument) {
        if (fileDocument == null) {
            return commonFileService.getUserDirectory(null);
        }
        if (Boolean.TRUE.equals(fileDocument.getIsFolder())) {
            return commonFileService.getUserDirectory(fileDocument.getPath() + fileDocument.getName());
        }
        String currentDirectory = fileDocument.getPath() + fileDocument.getName();
        return currentDirectory.replaceAll(fileProperties.getSeparator(), File.separator);
    }

    /***
     * 获取用户的绝对目录
     *
     * @param username username
     */
    private String getUserDir(String username) {
        return Paths.get(fileProperties.getRootDir(), username).toString();
    }

    @Override
    public ResponseResult<Object> queryFileTree(UploadApiParamDTO upload, String fileId) {
        setTransferCaller(upload);
        upload.setJustShowFolder(true);
        upload.setFolder(null);
        upload.setQueryFileType(Constants.PATH_FIELD);
        upload.setCurrentDirectory(commonFileService.getUserDirectory(null));
        boolean hideMounts = BooleanUtil.isTrue(upload.getHideMountFile());
        if (CharSequenceUtil.isNotBlank(fileId) && !Constants.REGION_DEFAULT.equals(fileId)) {
            FileDocument directory = requireFile(fileId, currentShareToken(), !hideMounts);
            if (hideMounts && directory.getMountFileId() != null) {
                return ResultUtil.success(List.of());
            }
            setDirectoryScope(upload, directory);
            Path path = folderStoragePath(upload.getUsername(), directory);
            if (UploadPaths.ossPath(path) != null) {
                if (hideMounts) {
                    return ResultUtil.success(List.of());
                }
                return webOssService.searchFileAndOpenOssFolder(path, upload);
            }
        }
        List<FileBaseMountDTO> list = fileQueryDAO.getDirDocuments(upload).stream()
                .filter(file -> !hideMounts || file.getMountFileId() == null)
                .sorted((first, second) -> FileSortService.compareByFileName(new FileBase(first), new FileBase(second)))
                .toList();
        return ResultUtil.success(list);
    }

    @Override
    public String imgUpload(String baseUrl, String filepath, MultipartFile file) {
        String username = userLoginHolder.getUsername();
        FileNameUtils.checkPath(filepath);
        String fileName = FileNameUtils.validateAndSanitizeFilename(file.getOriginalFilename());
        Path path = Paths.get(fileProperties.getRootDir(), username, filepath, fileName);
        try {
            File newFile = path.toFile();
            FileUtil.writeFromStream(file.getInputStream(), newFile);
            loopCreateDir(username, Paths.get(fileProperties.getRootDir(), username).getNameCount(), path);
            if (!commonUserFileService.getDisabledWebp(userLoginHolder.getUserId())
                    && (!"ico".equals(FileUtil.getSuffix(newFile)))) {
                fileName += Constants.POINT_SUFFIX_WEBP;
            }
            uploadFile(username, newFile);
            return baseUrl + Paths.get("/file", username, filepath, fileName);
        } catch (IOException e) {
            throw new CommonException(ExceptionType.FAIL_UPLOAD_FILE.getCode(),
                    ExceptionType.FAIL_UPLOAD_FILE.getMsg());
        }
    }

    /***
     * 递归创建父级目录(数据库层面)
     *
     * @param username username
     * @param path     path
     */
    private void loopCreateDir(String username, int rootPathCount, Path path) {
        commonUserFileService.createFile(username, path.toFile(), userLoginHolder.getUserId(), true);
        if (path.getNameCount() > rootPathCount + 1) {
            loopCreateDir(username, rootPathCount, path.getParent());
        }
    }

    @Override
    public Optional<FileDocument> getById(String id, Boolean content) {
        FileDocument fileDocument = fileQueryDAO.findBaseFileDocumentById(id, true);
        if (fileDocument != null) {
            String currentDirectory = commonFileService.getUserDirectory(fileDocument.getPath());
            String username = userService.getUserNameById(fileDocument.getUserId());
            Path filepath = Paths.get(fileProperties.getRootDir(), username, currentDirectory, fileDocument.getName());
            if (Files.exists(filepath)) {
                File file = filepath.toFile();
                Charset charset = MyFileUtils.getCharset(file);
                if (charset != null) {
                    fileDocument.setDecoder(charset.name());
                    if (BooleanUtil.isTrue(content)) {
                        fileDocument.setContentText(FileUtil.readString(file, charset));
                    }
                }
            }
            return Optional.of(fileDocument);
        }
        return Optional.empty();
    }

    @Override
    public StreamingResponseBody getStreamById(String id) {
        FileBaseDTO fileBaseDTO = fileDAO.findFileBaseDTOById(id);
        if (fileBaseDTO != null) {
            String currentDirectory = commonFileService.getUserDirectory(fileBaseDTO.getPath());
            String username = userService.getUserNameById(fileBaseDTO.getUserId());
            Path filepath = Paths.get(fileProperties.getRootDir(), username, currentDirectory, fileBaseDTO.getName());
            if (Files.exists(filepath)) {
                File file = filepath.toFile();
                return getStreamingResponseBody(file);
            }
        }
        return _ -> {
        };
    }

    @Override
    public FileDocument getFileDocumentByPathAndName(String path, String name, String username) {
        return getFileDocumentByPathAndName(path, name, username, true);
    }

    @Override
    public FileDocument getFileDocumentByPathAndName(String path, String name, String username,
            boolean excludeContent) {
        String userId = userService.getUserIdByUserName(username);
        if (userId == null) {
            return null;
        }
        return commonUserFileService.getFileDocumentByPath(path, name, userId, excludeContent);
    }

    /**
     * 校验文件路径
     *
     * @param path     文件路径
     * @param username 用户名
     */
    private void checkFilePath(Path path, String username) {
        // 用户文件根目录
        Path userDir = Paths.get(fileProperties.getRootDir(), username).toAbsolutePath().normalize();
        // 目标文件路径
        Path targetPath = path.toAbsolutePath().normalize();
        // 校验目标文件路径是否在用户文件根目录下
        if (!targetPath.startsWith(userDir)) {
            throw new CommonException(ExceptionType.ACCESS_FORBIDDEN);
        }
    }

    @Override
    public FileDocument previewTextByPath(String filePath, String username) throws CommonException {
        Path path = Paths.get(fileProperties.getRootDir(), username, filePath);
        checkFilePath(path, username);
        File file = path.toFile();
        if (!file.exists()) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        FileDocument fileDocument = new FileDocument();
        Charset charset = MyFileUtils.getCharset(file);
        if (charset != null) {
            fileDocument.setDecoder(charset.name());
        }
        Path path1 = path.subpath(0, path.getNameCount() - 1);
        int rootCount = Paths.get(fileProperties.getRootDir(), username).getNameCount();
        int path1Count = path1.getNameCount();
        String resPath = "/";
        if (rootCount < path1Count) {
            resPath = path1.subpath(rootCount, path1Count).toString();
        }
        fileDocument.setPath(resPath);
        fileDocument.setName(file.getName());
        fileDocument.setIsFolder(file.isDirectory());
        return fileDocument;
    }

    @Override
    public StreamingResponseBody previewTextByPathStream(String filePath, String username) {
        Path path = Paths.get(fileProperties.getRootDir(), username, filePath);
        checkFilePath(path, username);
        File file = path.toFile();
        if (!file.exists()) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        return getStreamingResponseBody(file);
    }

    private static StreamingResponseBody getStreamingResponseBody(File file) {
        // 通过扩展名判断，而不是读取文件内容
        boolean isLogFile = file.getName().toLowerCase().endsWith(".log");

        return outputStream -> {
            try (BufferedReader bufferedReader = ReaderFactory.createBufferedReader(file)) {

                String line;
                while ((line = bufferedReader.readLine()) != null) {
                    if (isLogFile) {
                        line = Constants.ANSI_PATTERN.matcher(line).replaceAll("");
                    }
                    outputStream.write(line.getBytes(StandardCharsets.UTF_8));
                    outputStream.write(Constants.NEWLINE);
                    outputStream.flush();
                }

            } catch (ClientAbortException ignored) {
                // ignored
            } catch (IOException e) {
                log.error(e.getMessage(), e);
            }
        };
    }

    @Override
    public Optional<FileDocument> thumbnail(String id, Boolean showCover) {
        FileDocument fileDocument = fileQueryDAO.findBaseFileDocumentById(id, false);
        if (fileDocument != null) {

            String username = userService.getUserNameById(fileDocument.getUserId());

            if (BooleanUtil.isTrue(showCover) && BooleanUtil.isTrue(fileDocument.getShowCover())) {
                File file = FileContentUtil.getCoverPath(pathService.getVideoCacheDir(username, id));
                if (file.exists()) {
                    try {
                        fileDocument.setInputStream(FileResponsePolicy.generatedImageStream(new FileInputStream(file)));
                    } catch (FileNotFoundException e) {
                        throw new CommonException(ExceptionType.FILE_NOT_FIND);
                    }
                    return Optional.of(fileDocument);
                }
            }
            if (fileDocument.getInputStream() == null) {
                String currentDirectory = commonFileService.getUserDirectory(fileDocument.getPath());
                File file = new File(fileProperties.getRootDir() + File.separator + username + currentDirectory
                        + fileDocument.getName());
                if (file.exists()) {
                    try {
                        fileDocument.setInputStream(new FileInputStream(file));
                    } catch (FileNotFoundException e) {
                        throw new CommonException(ExceptionType.FILE_NOT_FIND);
                    }
                }
            } else {
                fileDocument.setInputStream(FileResponsePolicy.generatedImageStream(fileDocument.getInputStream()));
            }
            return Optional.of(fileDocument);
        }
        return Optional.empty();
    }

    @Override
    public Optional<FileDocument> coverOfMedia(String id, String username) throws CommonException {
        username = userLoginHolder.getUsername();
        FileDocument fileDocument = commonFileService.getFileDocumentById(id, false);
        if (fileDocument != null && fileDocument.getInputStream() != null) {
            fileDocument.setInputStream(FileResponsePolicy.generatedImageStream(fileDocument.getInputStream()));
            return Optional.of(fileDocument);
        }
        String ossPath = CaffeineUtil.getOssPath(Paths.get(id));
        if (ossPath != null) {
            // S3存储
            if (fileDocument == null) {
                FileDocument ossFileDocument = commonFileService.getFileDocumentByOssPath(ossPath, id);
                setMediaCover(id, username, ossFileDocument, false);
                fileDocument = ossFileDocument;
            } else {
                setMediaCover(id, username, fileDocument, true);
            }
        } else {
            // 本地储存
            if (fileDocument != null) {
                setMediaCover(id, username, fileDocument, true);
            } else {
                return Optional.empty();
            }
        }
        return Optional.of(fileDocument);
    }

    @Override
    public ResponseEntity<InputStreamResource> getImageInputStreamResourceEntity(FileDocument fileDocument) {
        return commonFileService.getImageInputStreamResourceEntity(fileDocument);
    }

    private void setMediaCover(String id, String username, FileDocument fileDocument, boolean hasOldFileDocument) {
        String contentType = fileDocument.getContentType();
        if (contentType.contains(Constants.VIDEO)) {
            // 视频文件
            VideoInfo videoInfo = videoProcessService.getVideoCover(id, username, fileDocument.getPath(),
                    fileDocument.getName());
            String imagePath = videoInfo.getCovertPath();
            if (!CharSequenceUtil.isBlank(imagePath)) {
                try {
                    fileDocument.setInputStream(FileResponsePolicy.generatedImageStream(new FileInputStream(imagePath)));
                } catch (FileNotFoundException e) {
                    throw new CommonException(ExceptionType.FILE_NOT_FIND);
                }
                fileDocument.setContent(FileUtil.readBytes(imagePath));
                if (hasOldFileDocument) {
                    fileDAO.setContent(id, fileDocument.getContent());
                } else {
                    fileDAO.save(fileDocument);
                }
            } else {
                fileDAO.setMediaCover(id, false);
            }
            if (imagePath != null && FileUtil.exist(imagePath)) {
                FileUtil.del(imagePath);
            }
        } else {
            // 音频文件
            Optional.of(fileDocument).map(FileDocument::getMusic).map(Music::getCoverBase64).ifPresent(base64 -> {
                byte[] imageBytes = Base64.getDecoder().decode(base64);
                fileDocument.setInputStream(FileResponsePolicy.generatedImageStream(new ByteArrayInputStream(imageBytes)));
            });
        }
        fileDocument.setContentType("image/png");
        fileDocument.setName("cover");
    }

    @Override
    public void publicPackageDownload(HttpServletRequest request, HttpServletResponse response,
            List<FileDocument> files) {
        List<Path> paths = packagePaths(files);
        String filename = files.size() == 1 ? files.getFirst().getName() : "download";
        writePackage(request, response, filename, paths);
    }

    private List<Path> packagePaths(List<FileDocument> files) {
        try {
            Path storage = Path.of(fileProperties.getRootDir()).toRealPath();
            List<Path> paths = new ArrayList<>(files.size());
            for (FileDocument file : files) {
                Path relative = UploadPaths.userPath(storageUsername(file), UploadPaths.documentFolder(file));
                if (file.getOssFolder() != null || ossRoute(file.getId()) != null || UploadPaths.ossPath(relative) != null) {
                    throw new CommonException(ExceptionType.WARNING.getCode(), "暂不支持打包下载");
                }
                Path path = UploadPaths.local(storage, relative, Boolean.TRUE.equals(file.getIsFolder()));
                if (UploadPaths.attributes(path) == null) {
                    throw new CommonException(ExceptionType.FILE_NOT_FIND);
                }
                paths.add(path);
            }
            return paths;
        } catch (IOException e) {
            log.error("Failed to prepare download", e);
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
    }

    @Override
    public void packageDownload(HttpServletRequest request, HttpServletResponse response, List<String> fileIdList) {
        List<FileDocument> files = requireFiles(fileIdList, false, ShareFileInterceptor.requestShareToken(request),
                OperationPermission.DOWNLOAD);
        publicPackageDownload(request, response, files);
    }

    private void writePackage(HttpServletRequest request, HttpServletResponse response, String filename, List<Path> paths) {
        // 响应头的设置
        response.reset();
        response.setCharacterEncoding("utf-8");
        response.setContentType("multipart/form-data");
        // 设置压缩包的名字
        setDownloadName(request, response, filename + ".zip");

        // 压缩传输
        try {
            CompressUtils.compress(paths, response.getOutputStream());
        } catch (IOException e) {
            log.error(e.getMessage(), e);
        }
    }

    /***
     * 对下载的文件名转码 解决不同浏览器压缩包名字含有中文时乱码的问题
     *
     * @param request      HttpServletRequest
     * @param downloadName downloadName
     */
    private void setDownloadName(HttpServletRequest request, HttpServletResponse response, String downloadName) {
        // 获取浏览器名（IE/Chrome/firefox）目前主流的四大浏览器内核Trident(IE)、Gecko(Firefox内核)、WebKit(Safari内核,Chrome内核原型,开源)以及Presto(Opera前内核)
        // (已废弃)
        String gecko = "Gecko";
        String webKit = "WebKit";
        String userAgent = request.getHeader("User-Agent");
        if (userAgent != null && (userAgent.contains(gecko) || userAgent.contains(webKit))) {
            downloadName = new String(downloadName.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        } else {
            downloadName = URLEncoder.encode(downloadName, StandardCharsets.UTF_8);
        }
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment;filename=\"" + downloadName + "\"");
    }

    @Override
    public ResponseResult<Object> rename(String newFileName, String username, String id, String folder) {
        UploadPaths.segment(newFileName);
        String token = currentShareToken();
        FileDocument file = requireFile(id, token, false, OperationPermission.PUT);
        String storageUser = storageUsername(file);
        String resourceId = file.getId();
        String ossPath = ossRoute(resourceId);
        if (file.getOssFolder() != null || (ossPath != null && rawOssPath(resourceId).getNameCount() == 2)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES.getCode(), "请在oss管理中修改目录名称");
        }
        boolean owner = ShareAccess.isOwner(userLoginHolder.getUserId(), file.getUserId());
        FileDocument destination = null;
        if (!owner) {
            if (ossPath == null) {
                destination = fileDAO.findByUserIdAndPathAndName(file.getUserId(), file.getPath(), newFileName);
            } else {
                Path destinationPath = rawOssPath(resourceId).resolveSibling(newFileName);
                String destinationId = destinationPath + (Boolean.TRUE.equals(file.getIsFolder()) ? "/" : "");
                destination = commonFileService.getById(destinationId);
            }
            if (destination != null) {
                checkFilePermission(destination, token, OperationPermission.PUT);
            }
        }
        boolean allowReplace = owner || destination != null;
        String operator = userLoginHolder.getUsername();
        LogOperation logOperation = logService.getLogOperation();
        Completable.fromAction(() -> {
            try {
                if (ossPath != null) {
                    webOssService.rename(ossPath, resourceId, newFileName, operator);
                    return;
                }
                renameFile(newFileName, storageUser, file, operator, logOperation, allowReplace);
            } catch (CommonException e) {
                commonFileService.pushMessageOperationFileError(storageUser,
                        Convert.toStr(e.getMsg(), Constants.UNKNOWN_ERROR), "重命名");
            } catch (Exception e) {
                commonFileService.pushMessageOperationFileError(storageUser,
                        Convert.toStr(e.getMessage(), Constants.UNKNOWN_ERROR), "重命名");
            }
        }).subscribeOn(Schedulers.io())
                .doOnError(e -> log.error(e.getMessage(), e))
                .onErrorComplete()
                .subscribe();
        return ResultUtil.success();
    }

    private void renameFile(String newFileName, String username, FileDocument authorized, String operator,
            LogOperation logOperation, boolean allowReplace) throws IOException {
        String id = authorized.getId();
        FileBaseOssPathDTO file = fileDAO.findFileBaseOssPathDTOById(id);
        if (file == null || !ShareAccess.isOwner(authorized.getUserId(), file.getUserId())
                || !Objects.equals(authorized.getPath(), file.getPath()) || !Objects.equals(authorized.getName(), file.getName())
                || !Objects.equals(authorized.getIsFolder(), file.getIsFolder()) || file.getOssFolder() != null) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        if (CommonFileService.isLock(file)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }
        boolean directory = Boolean.TRUE.equals(file.getIsFolder());
        Path storage = Path.of(fileProperties.getRootDir()).toRealPath();
        Path from = UploadPaths.userPath(username, UploadPaths.documentFolder(authorized));
        Path to = from.resolveSibling(newFileName);
        Path source = UploadPaths.local(storage, from, directory);
        Path target = UploadPaths.local(storage, to, directory);
        if (allowReplace) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.move(source, target);
        }

        fileDAO.setNameAndSuffixById(newFileName, MyFileUtils.extName(newFileName), id);
        if (directory) {
            String parent = commonFileService.getUserDirectory(file.getPath());
            String oldPrefix = parent + file.getName();
            String newPrefix = parent + newFileName;
            List<FileBaseDTO> descendants = fileDAO.findAllByUserIdAndPathPrefix(file.getUserId(),
                    ReUtil.escape(oldPrefix + "/"));
            descendants.forEach(descendant -> {
                fileDAO.setPathById(descendant.getId(), replaceStart(descendant.getPath(), oldPrefix, newPrefix));
                luceneService.pushCreateIndexQueue(descendant.getId());
            });
        }

        String oldName = file.getName();
        file.setName(newFileName);
        messageService.pushMessage(operator, file, Constants.CREATE_FILE);
        logService.syncAddLogFileOperation(logOperation, username, Paths.get(file.getPath(), newFileName).toString(),
                "重命名, 从\"" + oldName + "\"到\"" + newFileName + "\"");
        commonFileService.pushMessageOperationFileSuccess(from.subpath(1, from.getNameCount()).toString(),
                to.subpath(1, to.getNameCount()).toString(), operator, "重命名");
        afterRenameFile(id, newFileName);
    }

    /**
     * 重命名文件后修改关联配置
     *
     * @param fileId      fileId
     * @param newFileName newFileName
     */
    private void afterRenameFile(String fileId, String newFileName) {
        // 修改关联的分享配置
        shareDAO.setFileNameByFileId(fileId, newFileName);
        // 修改关联的挂载配置
        fileDAO.setNameByMountFileId(fileId, newFileName);
        luceneService.pushCreateIndexQueue(fileId);
    }

    @Override
    public ResponseResult<List<FileDocument>> checkMoveOrCopy(UploadApiParamDTO upload, List<String> froms, String to,
            String shareToken) {
        if (CharSequenceUtil.isBlank(to) && CharSequenceUtil.isBlank(upload.getTargetPath())) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS);
        }
        setTransferCaller(upload);
        List<String> fromFilenameList = froms.stream()
                .map(from -> getCopySource(upload, from, shareToken, OperationPermission.DOWNLOAD))
                .map(source -> source.document() == null ? Paths.get(source.id()).getFileName().toString() : source.document().getName())
                .toList();
        FileDocument destination = getTransferDestination(upload, to, shareToken);
        if (destination == null || getPreOssPath(upload, to) != null) {
            return ResultUtil.success();
        }
        List<FileDocument> conflicts = fileDAO.findAllByUserIdAndPathAndNameIn(destination.getUserId(),
                getRelativePath(destination), fromFilenameList).stream().map(file -> {
                    FileDocument conflict = new FileDocument();
                    conflict.setName(file.getName());
                    conflict.setPath(file.getPath());
                    conflict.setSuffix(file.getSuffix());
                    return conflict;
                }).toList();
        return ResultUtil.success(conflicts).setCount(conflicts.size());
    }

    @Nullable
    private static String getPreOssPath(UploadApiParamDTO upload, String to) {
        Path prePath;
        if (!CharSequenceUtil.isBlank(to)) {
            prePath = Paths.get(to);
        } else {
            prePath = Paths.get(upload.getUsername(), upload.getTargetPath());
        }
        return CaffeineUtil.getOssPath(prePath);
    }

    @Override
    public ResponseResult<Object> move(UploadApiParamDTO upload, List<String> froms, String to, String shareToken) {
        return transfer(upload, froms, to, shareToken, true);
    }

    @Override
    public ResponseResult<Object> copy(UploadApiParamDTO upload, List<String> froms, String to, String shareToken) {
        return transfer(upload, froms, to, shareToken, false);
    }

    private ResponseResult<Object> transfer(UploadApiParamDTO upload, List<String> froms, String to, String shareToken,
            boolean move) {
        setTransferCaller(upload);
        if (froms == null || froms.isEmpty()) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS);
        }
        OperationPermission[] sourcePermissions = move
                ? new OperationPermission[] {OperationPermission.DOWNLOAD, OperationPermission.DELETE}
                : new OperationPermission[] {OperationPermission.DOWNLOAD};
        List<CopySource> sources = froms.stream()
                .map(from -> getCopySource(upload, from, shareToken, sourcePermissions)).toList();
        FileDocument destination = getTransferDestination(upload, to, shareToken);
        String target = getTransferTarget(upload, to);
        LogOperation logOperation = logService.getLogOperation();
        String operation = move ? "移动" : "复制";
        Completable.fromAction(() -> {
            try {
                for (CopySource source : sources) {
                    ResponseResult<Object> result = copyOrMove(upload, source, target, destination, move, logOperation);
                    if (result != null && result.getCode() != 0) {
                        throw new CommonException(result.getCode(), Convert.toStr(result.getMessage(), Constants.UNKNOWN_ERROR));
                    }
                }
                if (move) {
                    for (CopySource source : sources) {
                        deleteMovedSource(source.document() == null ? source.id() : source.document().getId());
                    }
                }
            } catch (CommonException e) {
                if (!move || e.getCode() != -3) {
                    commonFileService.pushMessageOperationFileError(upload.getUsername(),
                            Convert.toStr(e.getMsg(), Constants.UNKNOWN_ERROR), operation);
                }
            } catch (Exception e) {
                commonFileService.pushMessageOperationFileError(upload.getUsername(),
                        ExceptionType.SYSTEM_ERROR.getMsg(), operation);
            }
        }).subscribeOn(Schedulers.io())
                .doOnError(e -> log.error(e.getMessage(), e))
                .onErrorComplete()
                .subscribe();
        return ResultUtil.success();
    }

    private void setTransferCaller(UploadApiParamDTO upload) {
        upload.setUserId(userLoginHolder.getUserId());
        upload.setUsername(userLoginHolder.getUsername());
        if (CharSequenceUtil.isBlank(upload.getUserId()) || CharSequenceUtil.isBlank(upload.getUsername())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
    }

    private static String getTransferTarget(UploadApiParamDTO upload, String to) {
        return CharSequenceUtil.isBlank(to)
                ? MyWebdavServlet.PATH_DELIMITER + upload.getUsername() + upload.getTargetPath() + MyWebdavServlet.PATH_DELIMITER
                : to;
    }

    private FileDocument getTransferDestination(UploadApiParamDTO upload, String to, String shareToken) {
        FileDocument destination = getToFileDocument(upload, to);
        if (destination != null) {
            checkFilePermission(destination, shareToken, OperationPermission.UPLOAD);
        } else {
            checkRawOssOwner(getTransferTarget(upload, to), upload.getUsername());
        }
        return destination;
    }

    private record CopySource(String id, FileDocument document) {
    }

    private CopySource getCopySource(UploadApiParamDTO upload, String id, String shareToken, OperationPermission... permissions) {
        if (CharSequenceUtil.isBlank(id)) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        ossRoute(id);
        FileDocument file = commonFileService.getFileDocumentById(id, true);
        if (file == null) {
            checkRawOssOwner(id, upload.getUsername());
        } else {
            if (!id.equals(file.getId())) {
                throw new CommonException(ExceptionType.PERMISSION_DENIED);
            }
            if (file.getMountFileId() != null) {
                file = resolveMount(file);
            }
            checkFilePermission(file, shareToken, permissions);
        }
        return new CopySource(id, file);
    }

    private static void checkRawOssOwner(String id, String username) {
        if (CharSequenceUtil.isBlank(id)) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        String ossPath = ossRoute(id);
        if (ossPath == null) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        if (!WebOssCommonService.getUsernameByOssPath(ossPath).equals(username)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
    }

    private static Path rawOssPath(String id) {
        return UploadPaths.directory(FileNameUtils.decodeAndCheckPath(id));
    }

    private static String ossRoute(String id) {
        Path path = rawOssPath(id);
        String ossPath = UploadPaths.ossPath(path);
        if (ossPath != null && !id.equals(FileNameUtils.safeDecode(id))) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return ossPath;
    }

    private FileDocument requireFile(String id, String token, boolean followMount, OperationPermission... permissions) {
        if (CharSequenceUtil.isBlank(id)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        String ossPath = ossRoute(id);
        FileDocument file = ossPath == null ? commonFileService.getFileDocumentById(id, true) : findOssResource(id, ossPath);
        if (file == null || (ossPath == null && !id.equals(file.getId()))) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        if (file.getMountFileId() != null) {
            ShareAccess.requireOwner(userLoginHolder.getUserId(), file.getUserId());
            if (!followMount) {
                return file;
            }
            file = resolveMount(file);
        }
        checkFilePermission(file, token, permissions);
        return file;
    }

    private FileDocument resolveMount(FileDocument mount) {
        ShareAccess.requireOwner(userLoginHolder.getUserId(), mount.getUserId());
        FileDocument target = commonFileService.getFileDocumentById(mount.getMountFileId(), true);
        if (target == null || target.getMountFileId() != null || !mount.getMountFileId().equals(target.getId())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return target;
    }

    private FileDocument findOssResource(String id, String ossPath) {
        Path path = rawOssPath(id);
        boolean bucket = path.getNameCount() == 2;
        boolean folder = bucket || id.endsWith("/");
        String canonicalId = path + (id.endsWith("/") ? "/" : "");
        FileDocument file = commonFileService.getFileDocumentById(canonicalId, true);
        String ossUsername = WebOssCommonService.getUsernameByOssPath(ossPath);
        if (file != null) {
            if (!canonicalId.equals(file.getId()) || !ossUsername.equals(storageUsername(file))
                    || !path.subpath(1, path.getNameCount()).equals(UploadPaths.documentFolder(file))) {
                throw new CommonException(ExceptionType.PERMISSION_DENIED);
            }
            return file;
        }

        String callerId = userLoginHolder.getUserId();
        if (CharSequenceUtil.isBlank(callerId) || !ossUsername.equals(userLoginHolder.getUsername())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        if (!bucket) {
            file = commonFileService.getById(canonicalId);
            if (file != null && canonicalId.equals(file.getId())) {
                ShareAccess.requireOwner(callerId, file.getUserId());
                return file;
            }
            if (!folder) {
                return null;
            }
            IOssService storage = OssConfigService.getOssStorageService(ossPath);
            String objectName = WebOssService.getObjectName(path, ossPath, true);
            if (storage == null || storage.getFileInfoListCache(objectName).isEmpty()) {
                return null;
            }
        }

        FileDocument directory = new FileDocument();
        directory.setId(canonicalId);
        directory.setName(path.getFileName().toString());
        directory.setPath(bucket ? File.separator
                : File.separator + path.subpath(1, path.getNameCount() - 1) + File.separator);
        directory.setUserId(callerId);
        directory.setIsFolder(true);
        if (bucket) {
            directory.setOssFolder(directory.getName());
        }
        return directory;
    }

    private List<FileDocument> requireFiles(List<String> ids, boolean ownerOnly, OperationPermission... permissions) {
        return requireFiles(ids, ownerOnly, currentShareToken(), permissions);
    }

    private List<FileDocument> requireFiles(List<String> ids, boolean ownerOnly, String token, OperationPermission... permissions) {
        if (ids == null || ids.isEmpty()) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS);
        }
        return ids.stream().distinct().map(id -> {
            FileDocument file = requireFile(id, token, false, permissions);
            if (ownerOnly) {
                ShareAccess.requireOwner(userLoginHolder.getUserId(), file.getUserId());
            }
            return file;
        }).distinct().toList();
    }

    private void checkFilePermission(FileDocument file, String shareToken, OperationPermission... permissions) {
        if (ShareAccess.isOwner(userLoginHolder.getUserId(), file.getUserId())) {
            return;
        }
        if (Boolean.TRUE.equals(file.getIsShare()) && CharSequenceUtil.isNotBlank(file.getShareId())) {
            ShareDO share = shareDAO.findById(file.getShareId());
            if (ShareAccess.isActive(share) && CharSequenceUtil.isNotBlank(share.getFileId())
                    && file.getShareId().equals(share.getId())) {
                FileDocument root = share.getFileId().equals(file.getId()) ? file
                        : commonFileService.getFileDocumentById(share.getFileId(), true);
                if (new ShareAccess(share, root).permits(file, shareToken, permissions)) {
                    return;
                }
            }
        }
        throw new CommonException(ExceptionType.PERMISSION_DENIED);
    }

    @Override
    public List<String> findByIdIn(List<String> fileIdList) {
        return fileDAO.findByIdIn(fileIdList);
    }

    @Override
    public String createFile(String username, File file) {
        return commonUserFileService.createFile(username, file, null, null);
    }

    private String uploadFile(String username, File file) {
        CaffeineUtil.setUploadFileCache(file.getAbsolutePath());
        return commonUserFileService.createFile(username, file, null, null);
    }

    @Override
    public void updateFile(String username, File file) {
        commonFileService.modifyFile(username, file);
    }

    @Override
    public void deleteFile(String username, File file) {
        commonFileService.deleteFile(username, file);
    }

    @Override
    public ResponseResult<Object> unzip(String fileId, String destFileId) {
        try {
            UploadApiParamDTO caller = new UploadApiParamDTO();
            setTransferCaller(caller);
            String shareToken = currentShareToken();
            FileDocument source = getCopySource(caller, fileId, shareToken, OperationPermission.DOWNLOAD).document();
            boolean preview = CharSequenceUtil.isBlank(destFileId);
            boolean besideSource = fileId.equals(destFileId);
            if (source != null && Boolean.TRUE.equals(source.getIsFolder())) {
                throw new CommonException(ExceptionType.FILE_NOT_FIND);
            }

            String username = caller.getUsername();
            Path destination = Path.of("");
            if (besideSource && source != null) {
                checkSiblingUpload(caller, source, shareToken);
                username = storageUsername(source);
                String basename = FileUtil.mainName(UploadPaths.segment(source.getName()));
                destination = UploadPaths.directory(source.getPath()).resolve(UploadPaths.segment(basename));
            } else if (!preview && !besideSource && !Constants.REGION_DEFAULT.equals(destFileId)) {
                FileDocument folder = requiredStorageFolder(caller, destFileId, shareToken);
                if (folder == null) {
                    return ResultUtil.warning("暂不支持解压到对象存储!");
                }
                username = storageUsername(folder);
                destination = UploadPaths.documentFolder(folder);
            }
            if (source == null) {
                return ResultUtil.warning("暂不支持解压!");
            }
            Path sourcePath = UploadPaths.userPath(storageUsername(source), UploadPaths.documentFolder(source));
            Path targetPath = UploadPaths.userPath(username, destination);
            if (UploadPaths.ossPath(sourcePath) != null || UploadPaths.ossPath(targetPath) != null) {
                return ResultUtil.warning("暂不支持对象存储解压!");
            }
            if (preview) {
                Path previewDirectory = Path.of(".archive-previews", SecureUtil.sha256(fileId));
                targetPath = UploadPaths.directory(fileProperties.getChunkFileDir())
                        .resolve(UploadPaths.userPath(username, previewDirectory));
            }
            Path root = Path.of(fileProperties.getRootDir()).toRealPath();
            Path archive = UploadPaths.local(root, sourcePath, false);
            Path output = UploadPaths.local(root, targetPath, true);
            CompressUtils.decompress(archive.toString(), output.toString(), !preview);
            if (!preview) {
                logService.asyncAddLogFileOperation(username, UploadPaths.documentFolder(source).toString(),
                        "解压文件, 目标目录: " + destination);
            }
            return ResultUtil.success(listFile(username, Path.of(fileProperties.getRootDir()).resolve(targetPath).toString(), preview));
        } catch (CommonException e) {
            return ResultUtil.error(e.getCode(), e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ResultUtil.error("解压已中断!");
        } catch (IOException | IllegalArgumentException e) {
            log.error("解压文件失败", e);
            return ResultUtil.error("解压失败!");
        }
    }

    private static String currentShareToken() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? ShareFileInterceptor.requestShareToken(attributes.getRequest()) : null;
    }

    private String storageUsername(FileDocument document) {
        String username = ShareAccess.isOwner(userLoginHolder.getUserId(), document.getUserId())
                ? userLoginHolder.getUsername() : userService.getUserNameById(document.getUserId());
        if (CharSequenceUtil.isBlank(username)) {
            throw new CommonException(ExceptionType.USER_NOT_FIND);
        }
        return UploadPaths.segment(username);
    }

    private FileDocument requiredStorageFolder(UploadApiParamDTO caller, String id, String shareToken) {
        FileDocument folder = getCopySource(caller, id, shareToken, OperationPermission.UPLOAD).document();
        if (folder != null && !Boolean.TRUE.equals(folder.getIsFolder())) {
            throw new CommonException(ExceptionType.DIR_NOT_FIND);
        }
        return folder;
    }

    private void checkSiblingUpload(UploadApiParamDTO caller, FileDocument source, String shareToken) {
        if (caller.getUserId().equals(source.getUserId())) {
            return;
        }
        FileDocument folder = findParentFolder(source, UploadPaths.directory(source.getPath()));
        checkFilePermission(folder, shareToken, OperationPermission.UPLOAD);
    }

    private FileDocument findParentFolder(FileDocument source, Path parent) {
        if (parent.toString().isEmpty()) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        String parentDirectory = parent.getParent() == null ? File.separator
                : File.separator + parent.getParent() + File.separator;
        FileDocument folder = fileDAO.findByUserIdAndPathAndName(source.getUserId(), parentDirectory,
                parent.getFileName().toString());
        if (folder == null || !Boolean.TRUE.equals(folder.getIsFolder()) || folder.getMountFileId() != null
                || !source.getUserId().equals(folder.getUserId())
                || !parent.equals(UploadPaths.documentFolder(folder))) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return folder;
    }

    // 按路径操作没有经过共享文件授权，只允许操作当前登录用户的存储目录。
    private void checkPathOwner(String username) {
        if (CharSequenceUtil.isBlank(userLoginHolder.getUserId()) || CharSequenceUtil.isBlank(username)
                || !username.equals(userLoginHolder.getUsername())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
    }

    @Override
    public ResponseResult<Object> listFiles(String path, String username, boolean tempDir) {
        checkPathOwner(username);
        Path prePth = Paths.get(username, path);
        String ossPath = CaffeineUtil.getOssPath(prePth);
        if (ossPath != null) {
            UploadApiParamDTO uploadApiParamDTO = new UploadApiParamDTO();
            uploadApiParamDTO.setPathAttachFileName(true);
            uploadApiParamDTO.setUsername(username);
            return webOssService.searchFileAndOpenOssFolder(prePth, uploadApiParamDTO);
        }
        if (tempDir) {
            Path relative = UploadPaths.directory(fileProperties.getChunkFileDir())
                    .resolve(UploadPaths.userPath(username, UploadPaths.directory(path)));
            try {
                UploadPaths.local(Path.of(fileProperties.getRootDir()).toRealPath(), relative, true);
            } catch (IOException e) {
                throw new CommonException(ExceptionType.DIR_NOT_FIND);
            }
            return ResultUtil.success(listFile(username, Path.of(fileProperties.getRootDir()).resolve(relative).toString(), true));
        }
        return ResultUtil.success(listFile(path, userLoginHolder.getUserId()));
    }

    @Override
    public ResponseResult<Object> upperLevelList(String path, String username) {
        Path currentPath = Paths.get(path);
        String upperLevel = path;
        if (currentPath.getParent() != null) {
            upperLevel = currentPath.getParent().toString();
        }
        return ResultUtil.success(listFile(upperLevel, userLoginHolder.getUserId()));
    }

    private List<FileIntroVO> listFile(String path, String userId) {
        if (!path.endsWith(File.separator)) {
            path += File.separator;
        }
        List<FileBaseAllDTO> fileDocuments = fileDAO.findAllFileBaseAllDTOByUserIdAndPath(userId, path);
        return fileDocuments.stream().map(fileDocument -> {
            FileIntroVO fileIntroVO = new FileIntroVO();
            fileIntroVO.setId(fileDocument.getId());
            fileIntroVO.setName(fileDocument.getName());
            fileIntroVO.setSuffix(fileDocument.getSuffix());
            fileIntroVO.setContentType(fileDocument.getContentType());
            if (fileDocument.getPath().equals(File.separator)) {
                fileIntroVO.setPath(File.separator + fileDocument.getName());
            } else {
                fileIntroVO.setPath(Paths.get(fileDocument.getPath(), fileDocument.getName()).toString());
            }
            fileIntroVO.setIsFolder(fileDocument.getIsFolder());
            return fileIntroVO;
        }).sorted(FileSortService::compareByFileName).toList();
    }

    @Override
    public ResponseResult<Object> delFile(String path, String username) throws CommonException {
        checkPathOwner(username);
        Path p = Paths.get(fileProperties.getRootDir(), username, path);
        if (CommonFileService.isLock(p.toFile(), fileProperties.getRootDir(), username)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }
        PathUtil.del(p);
        // 文件操作日志
        logService.asyncAddLogFileOperation(username, path, "彻底删除文件");
        deleteFile(username, p.toFile());
        return ResultUtil.success();
    }

    @Override
    public ResponseResult<Object> renameByPath(String newFileName, String username, String path) {
        checkPathOwner(username);
        Path path1 = Paths.get(fileProperties.getRootDir(), username).resolve(UploadPaths.directory(path));
        if (!Files.exists(path1)) {
            return ResultUtil.error("修改失败,path参数有误！");
        }
        String userId = userService.getUserIdByUserName(username);
        if (CharSequenceUtil.isBlank(userId)) {
            return ResultUtil.error("修改失败,userId参数有误！");
        }
        File file = path1.toFile();

        if (CommonFileService.isLock(file, fileProperties.getRootDir(), username)) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }

        String fileAbsolutePath = file.getAbsolutePath();
        String fileName = file.getName();
        String relativePath = fileAbsolutePath.substring(fileProperties.getRootDir().length() + username.length() + 1,
                fileAbsolutePath.length() - fileName.length());
        String fileId = fileDAO.findIdByUserIdAndPathAndName(userId, relativePath, fileName);
        if (fileId == null) {
            return ResultUtil.error("修改失败！");
        }
        return rename(newFileName, username, fileId, null);
    }

    @Override
    public ResponseResult<FileIntroVO> addFile(String fileName, Boolean isFolder, String username, String parentPath,
            String folder) {
        Path parent = creationParent(username, parentPath, folder);
        username = parent.getName(0).toString();
        Path target = parent.resolve(UploadPaths.segment(fileName));
        Path relative = target.subpath(1, target.getNameCount());
        String ossPath = UploadPaths.ossPath(target);
        if (ossPath != null) {
            return ResultUtil.success(webOssService.addFile(ossPath, isFolder, target));
        }

        String userId = userService.getUserIdByUserName(username);
        if (CharSequenceUtil.isBlank(userId)) {
            return ResultUtil.error("不存在的用户");
        }
        Path configuredRoot = Path.of(fileProperties.getRootDir());
        try {
            Path path = UploadPaths.local(configuredRoot.toRealPath(), target, BooleanUtil.isTrue(isFolder));
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return ResultUtil.warning("该文件已存在");
            }
            if (BooleanUtil.isTrue(isFolder)) {
                Files.createDirectories(path);
            } else {
                Files.createFile(path);
            }
        } catch (IOException e) {
            log.error(e.getMessage(), e);
            return ResultUtil.error("新建文件失败");
        }
        Path path = configuredRoot.resolve(target);
        String resPath = relative.toString();
        FileIntroVO fileIntroVO = new FileIntroVO();
        fileIntroVO.setName(fileName);
        fileIntroVO.setUserId(userId);
        fileIntroVO.setPath(resPath);
        fileIntroVO.setIsFolder(isFolder);
        fileIntroVO.setSuffix(MyFileUtils.extName(fileName));
        String fileId = uploadFile(username, path.toFile());
        fileIntroVO.setId(fileId);
        // 文件操作日志
        logService.syncAddLogFileOperation(username, relative.toString(),
                "新建文件" + (BooleanUtil.isTrue(isFolder) ? "夹" : ""));
        return ResultUtil.success(fileIntroVO);
    }

    @Override
    public String viewFile(String shareKey, String fileId, String shareToken, String operation) {
        FileDocument fileDocument = commonFileService.getById(fileId);
        if (fileDocument == null) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND.getCode(), ExceptionType.FILE_NOT_FIND.getMsg());
        }
        String username = userService.getUserNameById(fileDocument.getUserId());
        String relativepath = org.apache.catalina.util.URLEncoder.DEFAULT
                .encode(fileDocument.getPath() + fileDocument.getName(), StandardCharsets.UTF_8);
        StringBuilder sb = StrUtil.builder().append("forward:/api/file/").append(username).append(relativepath)
                .append("?shareKey=")
                .append(org.apache.catalina.util.URLEncoder.DEFAULT.encode(shareKey, StandardCharsets.UTF_8))
                .append("&o=").append(operation);
        if (!CharSequenceUtil.isBlank(shareToken)) {
            sb.append("&share-token=").append(shareToken);
        }
        return sb.toString();
    }

    @Override
    public String publicViewFile(String relativePath, String userId) {
        String username = userService.getUserNameById(userId);
        String userDirectory = aes.decryptStr(relativePath);
        return "forward:/api/file/" + username + userDirectory;
    }

    @Override
    public void setShareFile(FileDocument file, long expiresAt, ShareDO share) {
        if (file == null) {
            return;
        }
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            // 共享文件夹及其下的所有文件
            // 设置共享属性
            commonFileService.setShareAttribute(file, expiresAt, share, true);
            // 修改文件夹下已经共享的文件
            fileDAO.setSubShareFormShareBase(file);
        } else {
            // 设置共享属性
            commonFileService.setShareAttribute(file, expiresAt, share, false);
        }
    }

    @Override
    public void unsetShareFile(FileDocument file) {
        if (file == null) {
            return;
        }
        Path path = Paths.get(file.getId());
        String ossPath = CaffeineUtil.getOssPath(path);
        if (ossPath != null) {
            fileDAO.removeById(file.getId());
            return;
        }
        // 解除共享属性
        commonFileService.unsetShareAttribute(file, Boolean.TRUE.equals(file.getIsFolder()));
    }

    /**
     * 获取目录下的文件
     *
     * @param username username
     * @param dirPath  dirPath
     * @param tempDir  tempDir
     */
    private List<FileIntroVO> listFile(String username, String dirPath, boolean tempDir) {
        File dir = new File(dirPath);
        if (!dir.exists()) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        File[] fileList = dir.listFiles();
        if (fileList == null) {
            return Lists.newArrayList();
        }
        return Arrays.stream(fileList).filter(file -> !Files.isSymbolicLink(file.toPath())).map(file -> {
            FileIntroVO fileDocument = new FileIntroVO();
            String filename = file.getName();
            String suffix = MyFileUtils.extName(filename);
            boolean isFolder = file.isDirectory();
            fileDocument.setName(filename);
            fileDocument.setIsFolder(isFolder);
            fileDocument.setSuffix(suffix);
            String contentType = FileContentTypeUtils.getContentType(suffix);
            fileDocument.setContentType(contentType);
            String path;
            Path dirPaths = Paths.get(file.getPath());
            if (tempDir) {
                path = dirPaths
                        .subpath(Paths.get(fileProperties.getRootDir(), fileProperties.getChunkFileDir(), username)
                                .getNameCount(), dirPaths.getNameCount())
                        .toString();
            } else {
                path = dirPaths.subpath(Paths.get(fileProperties.getRootDir(), username).getNameCount(),
                        dirPaths.getNameCount()).toString();
            }
            fileDocument.setPath(path);
            return fileDocument;
        }).sorted(FileSortService::compareByFileName).toList();
    }

    /***
     * 根据username 和 fileDocument 获取FilePath
     *
     * @param username     username
     * @param fileDocument FileDocument
     */
    private String getFilePathByFileId(String username, FileDocument fileDocument) throws CommonException {
        StringBuilder sb = new StringBuilder();
        sb.append(fileProperties.getRootDir()).append(File.separator).append(username)
                .append(commonFileService.getUserDirectory(fileDocument.getPath())).append(fileDocument.getName());
        Path path = Paths.get(sb.toString());
        if (!Files.exists(path)) {
            throw new CommonException(ExceptionType.DIR_NOT_FIND);
        }

        return sb.toString();
    }

    /**
     * 根据fileDocument 获取 File
     *
     * @param fileDocument FileDocument
     */
    private File getFileByFileDocument(FileBaseDTO fileDocument) throws CommonException {
        return getFileByFileDocument(userService.getUserNameById(fileDocument.getUserId()), fileDocument);
    }

    /**
     * 根据fileDocument 获取 File
     *
     * @param username     username
     * @param fileDocument FileDocument
     */
    private File getFileByFileDocument(String username, FileBaseDTO fileDocument) throws CommonException {
        Path path = Paths.get(fileProperties.getRootDir(), username, fileDocument.getPath(), fileDocument.getName());
        if (!Files.exists(path)) {
            throw new CommonException(ExceptionType.DIR_NOT_FIND);
        }
        return path.toFile();
    }

    @Override
    public ResponseResult<Object> duplicate(String fileId, String newFilename) {
        String name = UploadPaths.segment(newFilename);
        UploadApiParamDTO caller = new UploadApiParamDTO();
        setTransferCaller(caller);
        String shareToken = currentShareToken();
        FileDocument source = getCopySource(caller, fileId, shareToken, OperationPermission.DOWNLOAD).document();
        if ((source != null && Boolean.TRUE.equals(source.getIsFolder())) || fileId.endsWith("/")) {
            return folderDuplicateDisallowed();
        }
        if (source != null) {
            checkSiblingUpload(caller, source, shareToken);
        }
        Path from = source == null ? rawOssPath(fileId)
                : UploadPaths.userPath(storageUsername(source), UploadPaths.documentFolder(source));
        Path to = from.resolveSibling(name).normalize();
        if (!from.getParent().equals(to.getParent())) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE);
        }
        String ossPath = UploadPaths.ossPath(from);
        if (ossPath != null) {
            if (from.getNameCount() <= 2) {
                return folderDuplicateDisallowed();
            }
            UploadPaths.ossPath(to);
            return duplicateOss(ossPath, from, to, source);
        }
        if (source == null) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }

        Path root = Path.of(fileProperties.getRootDir());
        try {
            Path canonicalRoot = root.toRealPath();
            Path input = UploadPaths.local(canonicalRoot, from, false);
            Path output = UploadPaths.local(canonicalRoot, to, false);
            try (InputStream stream = Files.newInputStream(input, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(stream, output);
            }
        } catch (java.nio.file.FileAlreadyExistsException e) {
            return ResultUtil.warning(Constants.COPY_EXISTS_FILE);
        } catch (IOException e) {
            log.error("创建副本失败", e);
            return ResultUtil.error("复制失败");
        }
        String username = from.getName(0).toString();
        logService.syncAddLogFileOperation(username, to.subpath(1, to.getNameCount()).toString(),
                "创建副本, 源文件: " + source.getName());
        uploadFile(username, root.resolve(to).toFile());
        return ResultUtil.success();
    }

    private ResponseResult<Object> duplicateOss(String ossPath, Path from, Path to, FileDocument source) {
        IOssService storage = OssConfigService.getOssStorageService(ossPath);
        String sourceName = WebOssService.getObjectName(from, ossPath, false);
        String targetName = WebOssService.getObjectName(to, ossPath, false);
        if (storage.doesObjectExist(targetName)) {
            return ResultUtil.warning(Constants.COPY_EXISTS_FILE);
        }
        if (storage.copyObject(sourceName, targetName).isEmpty()) {
            return ResultUtil.error("复制失败");
        }
        String username = WebOssCommonService.getUsernameByOssPath(ossPath);
        String userId = source != null ? source.getUserId() : userLoginHolder.getUserId();
        FileDocument copy = storage.getFileInfo(targetName).toFileDocument(ossPath, userId);
        commonUserFileService.checkShareBase(copy, WebOssCommonService.getPath(
                targetName, WebOssCommonService.getOssRootFolderName(ossPath)));
        if (Boolean.TRUE.equals(copy.getIsShare())) {
            fileDAO.save(copy);
        }
        logService.syncAddLogFileOperation(username, targetName, "创建副本, 源文件: " + sourceName);
        return ResultUtil.success();
    }

    @Override
    public ResponseResult<Object> setTag(EditTagDTO editTagDTO) {
        String userId = userLoginHolder.getUserId();
        ShareAccess.requireOwner(userId, userId);
        List<String> fileIds = requireFiles(editTagDTO.getFileIds(), true).stream().map(FileDocument::getId).toList();
        List<TagDTO> assigned = editTagDTO.getTagList() == null ? List.of() : editTagDTO.getTagList();
        List<String> removed = editTagDTO.getRemoveTagIds() == null ? List.of() : editTagDTO.getRemoveTagIds();
        for (TagDTO requested : assigned) {
            if (requested == null || CharSequenceUtil.isBlank(requested.getName())) {
                throw new CommonException(ExceptionType.PARAMETERS_VALUE);
            }
            TagDO existing = CharSequenceUtil.isBlank(requested.getId())
                    ? tagService.getTagInfo(userId, requested.getName())
                    : tagService.requireFileTag(userId, requested.getId());
            if (existing != null) {
                checkLinkedFiles(existing.getId(), userId);
            }
        }
        var filesToReindex = new LinkedHashSet<>(fileIds);
        for (String id : removed) {
            tagService.requireFileTag(userId, id);
            filesToReindex.addAll(checkLinkedFiles(id, userId));
        }

        List<Tag> tagList = tagService.getTagIdsByTagDTOList(assigned, userId);
        fileDAO.setTagsByIdIn(fileIds, tagList);
        if (!removed.isEmpty()) {
            deleteTgs(removed);
        }
        filesToReindex.forEach(luceneService::pushCreateIndexQueue);
        pushFileTags(userId);
        return ResultUtil.success();
    }

    @Override
    public ResponseResult<Object> setTag(String tagId, String tagName, String color) {
        String userId = userLoginHolder.getUserId();
        TagDO tag = tagService.requireFileTag(userId, tagId);
        List<String> linkedFiles = checkLinkedFiles(tagId, userId);
        TagDTO tagDTO = tag.toTagDTO();
        tagDTO.setSort(tag.getSort());
        if (CharSequenceUtil.isNotBlank(tagName)) {
            tagDTO.setName(tagName);
        }
        if (CharSequenceUtil.isNotBlank(color)) {
            tagDTO.setColor(color);
        }
        ResponseResult<Object> result = tagService.update(tagDTO);
        if (result.getCode() == 0) {
            fileDAO.updateTagInfoInFiles(tagId, tagDTO.getName(), tagDTO.getColor());
            linkedFiles.forEach(luceneService::pushCreateIndexQueue);
            pushFileTags(userId);
        }
        return result;
    }

    @Override
    public ResponseResult<Object> deleteTag(String tagId) {
        String userId = userLoginHolder.getUserId();
        tagService.requireFileTag(userId, tagId);
        List<String> linkedFiles = checkLinkedFiles(tagId, userId);
        deleteTgs(List.of(tagId));
        linkedFiles.forEach(luceneService::pushCreateIndexQueue);
        pushFileTags(userId);
        return ResultUtil.success();
    }

    private List<String> checkLinkedFiles(String tagId, String userId) {
        List<String> fileIds = fileDAO.getFileIdListByTagId(tagId);
        for (String id : fileIds) {
            FileDocument file = commonFileService.getFileDocumentById(id, true);
            ShareAccess.requireOwner(userId, file == null ? null : file.getUserId());
        }
        return fileIds;
    }

    private void deleteTgs(List<String> removeTagIds) {
        tagService.delete(removeTagIds);
        fileDAO.removeTagsByTagIdIn(removeTagIds);
    }

    private void pushFileTags(String userId) {
        messageService.pushMessage(userLoginHolder.getUsername(), tagService.list(userId), "updateTags");
    }

    @NotNull
    private static ResponseResult<Object> folderDuplicateDisallowed() {
        return ResultUtil.error("文件夹不支持创建副本");
    }

    /**
     * 复制文件
     *
     * @param upload UploadApiParamDTO
     * @param from   来源文件id
     * @param to     目标文件id
     */
    private ResponseResult<Object> copyOrMove(UploadApiParamDTO upload, CopySource source, String to,
            FileDocument toFileDocument, boolean move, LogOperation logOperation) {
        FileDocument formFileDocument = source.document();
        String from = formFileDocument == null ? source.id() : formFileDocument.getId();
        ResponseResult<Object> result = ossCopy(formFileDocument, toFileDocument, from, to, move);
        if (result != null) {
            return result;
        }
        String fromPath = getRelativePath(formFileDocument);
        String toPath = getRelativePath(toFileDocument);

        if (formFileDocument != null) {

            String formUsername = userService.getUserNameById(formFileDocument.getUserId());
            String fromFilePath = getUserDir(formUsername) + fromPath;

            if (CommonFileService.isLock(new FileBaseDTO(formFileDocument))) {
                throw new CommonException(ExceptionType.LOCKED_RESOURCES);
            }
            Path pathFrom = Paths.get(formFileDocument.getPath(), formFileDocument.getName());
            if (toFileDocument != null) {
                String toUsername = userService.getUserNameById(toFileDocument.getUserId());
                String toFilePath = Paths.get(getUserDir(toUsername), toPath).toString();
                Path pathTo = Paths.get(toFileDocument.getPath(), toFileDocument.getName());

                if (Paths.get(toFilePath).equals(Paths.get(fromFilePath).getParent())) {
                    return ResultUtil.ignore("相同位置");
                }

                boolean isOverride = BooleanUtil.isTrue(upload.getIsOverride());
                if (move) {
                    FileUtil.move(new File(fromFilePath), new File(toFilePath), isOverride);
                } else {
                    FileUtil.copy(fromFilePath, toFilePath, isOverride);
                }
                String operation = move ? "移动" : "复制";
                if (isOverride) {
                    // 文件操作日志
                    String fromUserDesc = formUsername.equals(toUsername) ? "" : ", 源用户: \"" + formUsername + "\"";
                    String filepath = Paths
                            .get(toFileDocument.getPath(), toFileDocument.getName(), formFileDocument.getName())
                            .toString();
                    logService.syncAddLogFileOperation(logOperation, toUsername, filepath,
                            operation + "文件, 源文件: \"" + fromPath + "\"" + fromUserDesc);
                    if (!formUsername.equals(toUsername)) {
                        LogOperation newLogOperation = logOperation.clone();
                        logService.syncAddLogFileOperation(newLogOperation, formUsername, fromPath,
                                "文件被" + operation + ", 目标文件: \"" + filepath + "\", 目标用户: \"" + toUsername + "\"");
                    }
                    // 复制成功
                    commonFileService.pushMessageOperationFileSuccess(pathFrom.toString(), pathTo.toString(),
                            upload.getUsername(), operation);
                }
                return ResultUtil.success();
            }
        }
        return ResultUtil.error("复制失败");
    }

    private FileDocument getToFileDocument(UploadApiParamDTO upload, String to) {
        if (CharSequenceUtil.isBlank(to)) {
            if (CharSequenceUtil.isBlank(upload.getTargetPath())) {
                throw new CommonException(ExceptionType.WARNING.getCode(), "目标文件夹不能为空");
            }
            String username = upload.getUsername();
            Path relative = UploadPaths.directory(upload.getTargetPath());
            FileBaseDTO fileBaseDTO = commonFileService.getFileBaseDTO(username,
                    Paths.get(fileProperties.getRootDir(), username).resolve(relative).toString());
            FileDocument fileDocument = fileBaseDTO == null ? null : fileDAO.findByUserIdAndPathAndName(upload.getUserId(),
                    fileBaseDTO.getPath(), fileBaseDTO.getName());
            if (fileDocument == null) {
                if (getPreOssPath(upload, to) != null) {
                    return null;
                }
                throw new CommonException(ExceptionType.WARNING.getCode(), "目标文件夹不存在");
            }
            if (!Boolean.TRUE.equals(fileDocument.getIsFolder()) || fileDocument.getMountFileId() != null) {
                throw new CommonException(ExceptionType.DIR_NOT_FIND);
            }
            return fileDocument;
        } else {
            FileDocument toFileDocument;
            if (Constants.REGION_DEFAULT.equals(to)) {
                // 复制到根目录
                toFileDocument = new FileDocument();
                toFileDocument.setPath("/");
                toFileDocument.setName("");
                toFileDocument.setUserId(upload.getUserId());
            } else {
                toFileDocument = commonFileService.getFileDocumentById(to, true);
                if (toFileDocument != null && toFileDocument.getMountFileId() != null) {
                    toFileDocument = resolveMount(toFileDocument);
                }
                if (toFileDocument != null && (!Boolean.TRUE.equals(toFileDocument.getIsFolder())
                        || toFileDocument.getMountFileId() != null)) {
                    throw new CommonException(ExceptionType.DIR_NOT_FIND);
                }
            }
            return toFileDocument;
        }
    }

    private void saveFileDocument(FileBaseDTO fileDocument) {
        File file = getFileByFileDocument(fileDocument);
        String username = userService.getUserNameById(fileDocument.getUserId());
        uploadFile(username, file);
    }

    private ResponseResult<Object> ossCopy(FileDocument fileDocumentFrom, FileDocument fileDocumentTo, String from,
            String to, boolean isMove) {
        if (fileDocumentFrom != null && fileDocumentFrom.getOssFolder() != null) {
            if (isMove) {
                throw new CommonException("不能移动oss根目录");
            }
            String formUsername = userService.getUserNameById(fileDocumentFrom.getUserId());
            from = formUsername + MyWebdavServlet.PATH_DELIMITER + fileDocumentFrom.getOssFolder()
                    + MyWebdavServlet.PATH_DELIMITER;
        }
        if (fileDocumentTo != null && !Constants.REGION_DEFAULT.equals(to)) {
            to = fileDocumentTo.getId();
        }
        if (fileDocumentTo != null && fileDocumentTo.getOssFolder() != null) {
            String toUsername = userService.getUserNameById(fileDocumentTo.getUserId());
            to = toUsername + MyWebdavServlet.PATH_DELIMITER + fileDocumentTo.getOssFolder()
                    + MyWebdavServlet.PATH_DELIMITER;
        }
        Path prePathFrom = Paths.get(from);
        Path prePathTo = Paths.get(to);
        String ossPathFrom = CaffeineUtil.getOssPath(prePathFrom);
        String ossPathTo = CaffeineUtil.getOssPath(prePathTo);
        if (ossPathFrom != null) {
            if (ossPathTo != null) {
                // 从 oss 复制 到 oss
                return webOssCopyFileService.copyOssToOss(ossPathFrom, from, ossPathTo, to, isMove);
            } else {
                // 从 oss 复制到 本地存储
                if (fileDocumentTo == null) {
                    throw new CommonException(ExceptionType.DIR_NOT_FIND);
                }
                String destinationUsername = userService.getUserNameById(fileDocumentTo.getUserId());
                return webOssCopyFileService.copyOssToLocal(ossPathFrom, from, to, destinationUsername, isMove);
            }
        } else {
            if (ossPathTo != null) {
                // 从 本地存储 复制 到 oss
                if (fileDocumentFrom == null) {
                    throw new CommonException(ExceptionType.FILE_NOT_FIND);
                }
                String sourceUsername = userService.getUserNameById(fileDocumentFrom.getUserId());
                return webOssCopyFileService.copyLocalToOss(ossPathTo, from, sourceUsername, to, isMove);
            }
        }
        return null;
    }

    private static String replaceStart(String str, CharSequence searchStr, CharSequence replacement) {
        return replacement + str.substring(searchStr.length());
    }

    /**
     * 上传文件
     *
     * @param upload UploadApiParamDTO
     * @return ResponseResult
     */
    @Override
    public ResponseResult<Object> upload(UploadApiParamDTO upload) throws IOException {
        authorizeUpload(upload);
        Path target = UploadPaths.userPath(upload.getUsername(), UploadPaths.file(upload));
        Integer currentChunkSize = upload.getCurrentChunkSize();
        Long totalSize = upload.getTotalSize();
        MultipartFile file = upload.getFile();
        if (currentChunkSize == null || totalSize == null || file == null || currentChunkSize < 0
                || currentChunkSize > totalSize) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE);
        }
        boolean isChunk = currentChunkSize.longValue() != totalSize;
        if (isChunk) {
            MultipartUpload.identifier(upload);
        }
        String ossPath = UploadPaths.ossPath(target);
        if (ossPath != null) {
            return ResultUtil.success(webOssService.upload(ossPath, target, upload));
        }

        UploadResponse response = new UploadResponse();
        if (isChunk) {
            multipartUpload.uploadChunkFile(upload, response, file);
        } else {
            Path root = Path.of(fileProperties.getRootDir());
            Path canonicalRoot = root.toRealPath();
            Path output = UploadPaths.local(canonicalRoot, target, false);
            if (CommonFileService.isLock(output.toFile(), canonicalRoot.toString(), upload.getUsername())) {
                throw new CommonException(ExceptionType.LOCKED_RESOURCES);
            }
            Files.createDirectories(output.getParent());
            try (InputStream input = file.getInputStream();
                 OutputStream out = Files.newOutputStream(output, StandardOpenOption.CREATE,
                         StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                input.transferTo(out);
            }
            CommonUserFileService.setLastModifiedTime(output, upload.getLastModified());
            uploadFile(upload.getUsername(), root.resolve(target).toFile());
            response.setUpload(true);
            logService.syncAddLogFileOperation(upload.getUsername(),
                    File.separator + target.subpath(1, target.getNameCount()), "上传文件");
        }
        return ResultUtil.success(response);
    }

    @Override
    public ResponseResult<Object> uploadFolder(UploadApiParamDTO upload) throws CommonException {
        authorizeUpload(upload);
        Path target = UploadPaths.userPath(upload.getUsername(), UploadPaths.folder(upload));
        String ossPath = UploadPaths.ossPath(target);
        if (ossPath != null) {
            webOssService.mkdir(ossPath, target);
            return ResultUtil.success();
        }
        try {
            UploadPaths.local(Path.of(fileProperties.getRootDir()).toRealPath(), target, true);
        } catch (IOException e) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "无法访问上传目录");
        }
        Path parent = target.getParent();
        String directory = parent.getNameCount() == 1 ? File.separator
                : File.separator + parent.subpath(1, parent.getNameCount());
        String fileId = fileDAO.findIdByUserIdAndPathAndName(upload.getUserId(),
                commonFileService.getUserDirectory(directory), upload.getFilename());
        if (fileId != null) {
            throw new CommonException(ExceptionType.EXISTING_RESOURCES);
        }

        upload.setIsFolder(true);
        commonUserFileService.createFolder(upload);
        logService.syncAddLogFileOperation(upload.getUsername(), commonUserFileService.getUserDirectoryFilePath(upload),
                "上传文件夹");
        return ResultUtil.success();
    }

    private void authorizeUpload(UploadApiParamDTO upload) {
        if (!upload.hasAuthorizedShareUpload()) {
            String userId = userLoginHolder.getUserId();
            String username = userLoginHolder.getUsername();
            if (CharSequenceUtil.isBlank(userId) || CharSequenceUtil.isBlank(username)) {
                throw new CommonException(ExceptionType.PERMISSION_DENIED);
            }
            // Only server-validated mounts or share links may grant permission outside the caller's drive.
            upload.setOperationPermissionList(null);
            if (CharSequenceUtil.isNotBlank(upload.getFolder()) && !Constants.REGION_DEFAULT.equals(upload.getFolder())) {
                FileDocument folder = commonFileService.getFileDocumentById(upload.getFolder(), true);
                if (folder == null || !Boolean.TRUE.equals(folder.getIsFolder())) {
                    throw new CommonException(ExceptionType.DIR_NOT_FIND);
                }
                if (folder.getMountFileId() != null) {
                    if (!userId.equals(folder.getUserId())) {
                        throw new CommonException(ExceptionType.PERMISSION_DENIED);
                    }
                    folder = commonFileService.getFileDocumentById(folder.getMountFileId(), true);
                    if (folder == null || !Boolean.TRUE.equals(folder.getIsFolder()) || folder.getMountFileId() != null) {
                        throw new CommonException(ExceptionType.DIR_NOT_FIND);
                    }
                }
                if (!userId.equals(folder.getUserId())) {
                    verifyMountedUpload(userId, folder);
                    upload.setOperationPermissionList(List.of(OperationPermission.UPLOAD));
                    userId = folder.getUserId();
                    username = userService.getUserNameById(userId);
                }
                upload.useResolvedUploadDirectory(File.separator + UploadPaths.documentFolder(folder));
            } else if (upload.getUsername() != null && !username.equals(upload.getUsername())) {
                throw new CommonException(ExceptionType.PERMISSION_DENIED);
            }
            upload.setUserId(userId);
            upload.setUsername(username);
        }
        UploadPaths.segment(upload.getUsername());
        commonFileService.checkPermissionUsername(upload.getUsername(), upload.getOperationPermissionList(),
                OperationPermission.UPLOAD);
    }

    private void verifyMountedUpload(String userId, FileDocument folder) {
        checkFilePermission(folder, currentShareToken(), OperationPermission.UPLOAD);
        ShareDO share = shareDAO.findById(folder.getShareId());
        if (share == null || !fileDAO.existsByUserIdAndMountFileId(userId, share.getFileId())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
    }

    private Path creationParent(String username, String path, String folderId) {
        String caller = userLoginHolder.getUsername();
        if (CharSequenceUtil.isBlank(userLoginHolder.getUserId()) || CharSequenceUtil.isBlank(caller)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        if (CharSequenceUtil.isBlank(folderId) || Constants.REGION_DEFAULT.equals(folderId)) {
            if (CharSequenceUtil.isNotBlank(username)) {
                checkPathOwner(username);
            }
            return UploadPaths.userPath(caller, UploadPaths.directory(path));
        }
        FileDocument folder = requireFile(folderId, currentShareToken(), true, OperationPermission.UPLOAD);
        if (!Boolean.TRUE.equals(folder.getIsFolder())) {
            throw new CommonException(ExceptionType.DIR_NOT_FIND);
        }
        return folderStoragePath(storageUsername(folder), folder);
    }

    @Override
    public ResponseResult<Object> newFolder(UploadApiParamDTO upload) {
        Path parent = creationParent(upload.getUsername(), upload.getCurrentDirectory(), upload.getFolder());
        String username = parent.getName(0).toString();
        if (!upload.getFolderPath().isEmpty()) {
            parent = parent.resolve(UploadPaths.relative(upload.getFolderPath()));
        }
        Path target = parent.resolve(UploadPaths.segment(upload.getFilename()));
        String ossPath = UploadPaths.ossPath(target);
        if (ossPath != null) {
            return ResultUtil.success(webOssService.mkdir(ossPath, target));
        }
        Path root = Path.of(fileProperties.getRootDir());
        try {
            Path dir = UploadPaths.local(root.toRealPath(), target, true);
            Files.createDirectories(dir);
        } catch (IOException e) {
            return ResultUtil.error("创建文件夹失败");
        }
        logService.syncAddLogFileOperation(username, target.subpath(1, target.getNameCount()).toString(), "创建文件夹");
        return ResultUtil.success(uploadFile(username, root.resolve(target).toFile()));
    }

    @Override
    public ResponseResult<Object> checkChunkUploaded(UploadApiParamDTO upload) throws IOException {
        authorizeUpload(upload);
        return ResultUtil.success(multipartUpload.checkChunk(upload));
    }

    @Override
    public ResponseResult<Object> merge(UploadApiParamDTO upload) throws IOException {
        authorizeUpload(upload);
        return ResultUtil.success(multipartUpload.mergeFile(upload));
    }

    @Override
    public ResponseResult<Object> favorite(List<String> fileIds) throws CommonException {
        requireFiles(fileIds, true);
        fileIds.forEach(fileId -> checkOssPath(fileId, true));
        fileDAO.setIsFavoriteByIdIn(fileIds, true);
        fileIds.forEach(luceneService::pushCreateIndexQueue);
        return ResultUtil.success();
    }

    private void checkOssPath(String fileId, boolean favorite) {
        Path path = Paths.get(fileId);
        String ossPath = CaffeineUtil.getOssPath(path);
        if (ossPath != null) {
            // oss 文件 或 目录

            if (fileDAO.existsById(fileId)) {
                FileBaseDTO fileDocument = fileDAO.findFileBaseDTOById(fileId);
                saveFileDocument(fileDocument);
            }

            String objectName = fileId.substring(ossPath.length());
            String username = WebOssCommonService.getUsernameByOssPath(ossPath);
            String userId = userService.getUserIdByUserName(username);
            if (favorite) {
                // 设置 favorite 属性
                webOssService.setOssPath(userId, fileId, objectName, ossPath, false);
            } else {
                // 移除 favorite 属性
                List<FileDocument> fileDocumentList = webOssService.removeOssPathFile(userId, fileId, ossPath, true,
                        false);
                fileDAO.saveAll(fileDocumentList);
            }
            return;
        }
        FileDocument fileDocument = commonFileService.getFileDocumentById(fileId, true);
        if (fileDocument != null && fileDocument.getOssFolder() != null) {
            // oss根目录
            String userId = fileDocument.getUserId();
            Path path1 = Paths.get(userService.getUserNameById(userId), fileDocument.getOssFolder());
            String ossPath1 = CaffeineUtil.getOssPath(path1);
            if (ossPath1 != null) {
                String objectName = WebOssService.getObjectName(path1, ossPath1, true);
                if (favorite) {
                    // 设置 favorite 属性
                    webOssService.setOssPath(userId, null, objectName, ossPath1, true);
                } else {
                    // 移除 favorite 属性
                    List<FileDocument> fileDocumentList = webOssService.removeOssPathFile(userId, null, ossPath1, true,
                            false);
                    fileDAO.saveAll(fileDocumentList);
                }
            }
        }
    }

    @Override
    public ResponseResult<Object> unFavorite(List<String> fileIds) {
        requireFiles(fileIds, true);
        fileIds.forEach(fileId -> checkOssPath(fileId, false));
        fileDAO.setIsFavoriteByIdIn(fileIds, false);
        fileIds.forEach(luceneService::pushCreateIndexQueue);
        return ResultUtil.success();
    }

    private void deleteMovedSource(String id) {
        String ossPath = CaffeineUtil.getOssPath(Paths.get(id));
        if (ossPath != null) {
            commonFileService.deleteDependencies(WebOssCommonService.getUsernameByOssPath(ossPath), List.of(id));
            webOssService.delete(ossPath, List.of(id));
            return;
        }
        for (FileBaseDTO file : fileDAO.findAllFileBaseDTOAndRemoveByIdIn(List.of(id))) {
            String username = userService.getUserNameById(file.getUserId());
            List<String> delFileIds = fileDAO.findAllIdsAndRemoveByFolder(file);
            commonFileService.deleteDependencies(username, delFileIds);
            messageService.pushMessage(username, file, Constants.DELETE_FILE);
        }
    }

    @Override
    public ResponseResult<Object> delete(String username, String currentDirectory, List<String> fileIds,
            String operator, boolean sweep) {
        List<FileDocument> files = requireFiles(fileIds, false, OperationPermission.DELETE);
        FileDocument first = files.getFirst();
        String owner = first.getUserId();
        String ossPath = ossRoute(first.getId());
        for (FileDocument file : files) {
            if (!ShareAccess.isOwner(owner, file.getUserId()) || !Objects.equals(ossPath, ossRoute(file.getId()))) {
                throw new CommonException(ExceptionType.PERMISSION_DENIED);
            }
            if (file.getOssFolder() != null || (ossPath != null && rawOssPath(file.getId()).getNameCount() == 2)) {
                throw new CommonException(ExceptionType.LOCKED_RESOURCES.getCode(), "不能删除oss根目录");
            }
            if (CommonFileService.isLock(new FileBaseDTO(file))) {
                throw new CommonException(ExceptionType.LOCKED_RESOURCES);
            }
        }
        String storageUser = storageUsername(first);
        List<String> ids = files.stream().map(FileDocument::getId).toList();
        if (ossPath != null) {
            commonFileService.deleteDependencies(storageUser, ids);
            webOssService.delete(ossPath, ids);
            return ResultUtil.success();
        }

        List<Path> paths;
        try {
            Path storage = Path.of(fileProperties.getRootDir()).toRealPath();
            paths = new ArrayList<>(files.size());
            for (FileDocument file : files) {
                if (file.getMountFileId() != null) {
                    paths.add(null);
                    continue;
                }
                Path path = UploadPaths.local(storage, UploadPaths.userPath(storageUser, UploadPaths.documentFolder(file)),
                        Boolean.TRUE.equals(file.getIsFolder()));
                if (UploadPaths.attributes(path) == null) {
                    throw new CommonException(ExceptionType.FILE_NOT_FIND);
                }
                paths.add(path);
            }
        } catch (IOException e) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        List<String> deletedIds = new ArrayList<>();
        boolean unmounted = false;
        for (int i = 0; i < files.size(); i++) {
            FileDocument file = files.get(i);
            FileBaseDTO base = new FileBaseDTO(file);
            if (file.getMountFileId() != null) {
                fileDAO.removeById(file.getId());
                unmounted = true;
                commonFileService.deleteDependencies(storageUser, List.of(file.getId()));
                messageService.pushMessage(storageUser, file.getPath(), Constants.DELETE_FILE);
                deleteFileLog(logService.getLogOperation(), true, storageUser, sweep, base);
                continue;
            }
            boolean deleted = !sweep || FileUtil.del(paths.get(i).toFile());
            if (deleted) {
                delFolder(storageUser, sweep, base);
                deletedIds.add(file.getId());
                messageService.pushMessage(storageUser, file.getPath(), Constants.DELETE_FILE);
                deleteFileLog(logService.getLogOperation(), true, storageUser, sweep, base);
            }
        }
        delDependencies(storageUser, deletedIds, sweep, unmounted);
        return ResultUtil.success();
    }

    private void delDependencies(String username, List<String> fileIds, boolean sweep, boolean unmounted) {
        OperationTips operationTips = OperationTips.builder().operation(sweep ? "删除" : "移动到回收站")
                .success(unmounted || !fileIds.isEmpty()).build();
        if (!fileIds.isEmpty()) {
            if (sweep) {
                // fileDAO.removeByIdIn(fileIds);
                fileIds.forEach(fileDAO::removeById);
            } else {
                List<FileDocument> delFileDocumentList = fileDAO.findAllAndRemoveByIdIn(fileIds);
                // 移动到回收站
                moveToTrash(username, delFileDocumentList, false);
            }
            commonFileService.deleteDependencies(username, fileIds);
        }
        messageService.pushMessage(username, operationTips, Constants.OPERATION_TIPS);
    }

    private void delFolder(String username, boolean sweep, FileBaseDTO fileBaseDTO) {
        if (Boolean.TRUE.equals(fileBaseDTO.getIsFolder())) {
            // 删除文件夹及其下的所有文件
            List<String> delFileIds;
            if (!sweep) {
                // 删除文件夹及其下的所有文件
                List<FileDocument> delFileDocumentList = fileDAO.findAllAndRemoveByFolder(fileBaseDTO);
                // 提取出delFileDocumentList中文件id
                delFileIds = delFileDocumentList.stream().map(FileDocument::getId).toList();
                // 移动到回收站
                moveToTrash(username, delFileDocumentList, true);
            } else {
                delFileIds = fileDAO.findAllIdsAndRemoveByFolder(fileBaseDTO);
            }
            commonFileService.deleteDependencies(username, delFileIds);
        }
    }

    /**
     * 删除文件日志
     *
     * @param logOperation logOperation
     * @param isDel        isDel
     * @param username     username
     * @param sweep        sweep
     * @param fileDocument fileDocument
     */
    private void deleteFileLog(LogOperation logOperation, boolean isDel, String username, boolean sweep,
            FileBaseDTO fileDocument) {
        if (!isDel) {
            return;
        }
        String filepath = "";
        String folder = "文件";
        if (fileDocument != null) {
            filepath = Paths.get(fileDocument.getPath(), fileDocument.getName()).toString();
            folder = Boolean.TRUE.equals(fileDocument.getIsFolder()) ? "文件夹" : "文件";
        }
        String desc = logOperation.getOperationFun();
        if (CharSequenceUtil.isBlank(desc)) {
            desc = sweep ? "彻底删除" + folder : "移动到回收站";
        }
        logService.asyncAddLogFileOperation(logOperation, username, filepath, desc);
    }

    @Override
    public ResponseResult<Object> restore(List<String> fileIds, String username) {
        String owner = requireTrashOwner(fileIds, username);
        LogOperation logOperation = logService.getLogOperation();
        logOperation.setOperationFun("从回收站还原文件");
        Completable.fromAction(() -> {
            restoreFile(username, owner, fileIds, logOperation);
            OperationTips operationTips = OperationTips.builder().success(true).operation("还原").build();
            messageService.pushMessage(username, operationTips, Constants.OPERATION_TIPS);
        }).subscribeOn(Schedulers.io())
                .doOnError(e -> log.error(e.getMessage(), e))
                .onErrorComplete()
                .subscribe();
        return ResultUtil.success();
    }

    @Override
    public ResponseResult<Object> sweep(List<String> fileIds, String username) {
        String owner = requireTrashOwner(fileIds, username);
        LogOperation logOperation = logService.getLogOperation();
        Completable.fromAction(() -> {
            deleteTrash(username, owner, fileIds, logOperation);
            OperationTips operationTips = OperationTips.builder().success(true).operation("删除").build();
            messageService.pushMessage(username, operationTips, Constants.OPERATION_TIPS);
        }).subscribeOn(Schedulers.io())
                .doOnError(e -> log.error(e.getMessage(), e))
                .onErrorComplete()
                .subscribe();
        return ResultUtil.success();
    }

    private String requireTrashOwner(List<String> ids, String username) {
        checkPathOwner(username);
        String owner = userLoginHolder.getUserId();
        if (CharSequenceUtil.isBlank(owner) || ids == null || ids.isEmpty()
                || ids.stream().anyMatch(CharSequenceUtil::isBlank)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        if (trashDAO.findIdsByUserIdAndIdIn(owner, ids).size() != ids.stream().distinct().count()) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return owner;
    }

    @Override
    public ResponseResult<FileController.DownloadBeforeResult> isAllowDownload(List<String> fileIds) {
        return allowDownload(requireFiles(fileIds, false, OperationPermission.DOWNLOAD));
    }

    @Override
    public ResponseResult<FileController.DownloadBeforeResult> isAllowPackageDownload(List<String> fileIds) {
        List<FileDocument> files = requireFiles(fileIds, false, OperationPermission.DOWNLOAD);
        packagePaths(files);
        return allowDownload(files);
    }

    private ResponseResult<FileController.DownloadBeforeResult> allowDownload(List<FileDocument> files) {
        FileDocument first = files.getFirst();
        String username = storageUsername(first);
        String desc = first.getPath() + first.getName();
        if (files.size() > 1) {
            desc += ",等" + files.size() + "个文件";
        }
        logService.asyncAddLogFileOperation(logService.getLogOperation(), username, desc, "下载文件");
        return ResultUtil.success(new FileController.DownloadBeforeResult(true, false, null));
    }

    @Override
    public ResponseResult<Object> clearTrash(String username) {
        checkPathOwner(username);
        String userId = userLoginHolder.getUserId();
        ShareAccess.requireOwner(userId, userService.getUserIdByUserName(username));
        LogOperation logOperation = logService.getLogOperation();
        logOperation.setOperationFun("清空回收站");
        Completable.fromAction(() -> {
            List<String> fileIds = trashDAO.findAllIdsAndRemove(userId);
            commonFileService.deleteDependencies(username, fileIds);
            Path trashPath = Paths.get(fileProperties.getRootDir(), fileProperties.getChunkFileDir(), username,
                    fileProperties.getJmalcloudTrashDir());
            PathUtil.del(trashPath);
            deleteFileLog(logOperation, true, username, true, null);
            OperationTips operationTips = OperationTips.builder().success(true).operation("清空回收站").build();
            messageService.pushMessage(username, operationTips, Constants.OPERATION_TIPS);
        }).subscribeOn(Schedulers.io())
                .doOnError(e -> log.error(e.getMessage(), e))
                .onErrorComplete()
                .subscribe();
        return ResultUtil.success();
    }

    private void deleteTrash(String username, String owner, List<String> fileIds, LogOperation logOperation) {
        List<FileBaseDTO> fileDocumentList = trashDAO.findAllFileBaseDTOAndRemoveByUserIdAndIdIn(owner, fileIds);
        commonFileService.deleteDependencies(username, fileDocumentList.stream().map(FileBaseDTO::getId).toList());
        // 删除文件
        fileDocumentList.forEach(trashFileDocument -> {
            Path trashFilePath = getTrashFilePath(username, trashFileDocument);
            PathUtil.del(trashFilePath);
            deleteFileLog(logOperation, true, username, true, trashFileDocument);
        });
    }

    private void moveToTrash(String username, List<FileDocument> delFileDocumentList, boolean hidden) {
        List<Trash> trashList = delFileDocumentList.parallelStream().map(fileDocument -> {
            if (!hidden) {
                doMoveFileToTrash(username, new FileBaseDTO(fileDocument));
            }
            return fileDocument.toTrash(hidden, true);
        }).toList();
        trashDAO.saveAll(trashList);
    }

    /**
     * 移动文件到回收站
     *
     * @param username     username
     * @param fileDocument fileDocument
     */
    public void doMoveFileToTrash(String username, FileBaseDTO fileDocument) {
        Path sourceAbsolutePath;
        try {
            sourceAbsolutePath = getFileByFileDocument(username, fileDocument).toPath();
        } catch (CommonException e) {
            return;
        }
        Path trashFilePath = getTrashFilePath(username, fileDocument);
        PathUtil.move(sourceAbsolutePath, trashFilePath, true);
    }

    private Path getTrashFilePath(String username, FileBaseDTO fileDocument) {
        return Paths.get(fileProperties.getRootDir(), fileProperties.getChunkFileDir(), username,
                fileProperties.getJmalcloudTrashDir(), fileDocument.getId() + fileDocument.getName());
    }

    private void restoreFile(String username, String owner, List<String> trashFileIdList, LogOperation logOperation) {
        trashFileIdList.stream().distinct().forEach(trashFileId -> {
            FileDocument trashFileDocument = trashDAO.findAndRemoveByUserIdAndId(owner, trashFileId);
            if (trashFileDocument != null) {
                if (BooleanUtil.isTrue(trashFileDocument.getMove())) {
                    // 从回收站移动到原位置
                    Path trashFilePath = getTrashFilePath(username, new FileBaseDTO(trashFileDocument));
                    Path sourceFilePath = Paths.get(fileProperties.getRootDir(), username, trashFileDocument.getPath(),
                            trashFileDocument.getName());
                    if (PathUtil.exists(sourceFilePath, true)) {
                        // 加一个时间后缀
                        String timePrefix = LocalDateTimeUtil.now()
                                .format(DateTimeFormatter.ofPattern(DatePattern.PURE_DATETIME_PATTERN));
                        sourceFilePath = Paths.get(fileProperties.getRootDir(), username, trashFileDocument.getPath(),
                                timePrefix + "_" + trashFileDocument.getName());
                    }
                    PathUtil.move(trashFilePath, sourceFilePath, false);
                    eventPublisher.publishEvent(new LuceneIndexQueueEvent(this, trashFileDocument.getId()));
                }
                deleteFileLog(logOperation, true, username, true, new FileBaseDTO(trashFileDocument));
            }
        });
    }

}
