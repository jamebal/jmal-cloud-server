package com.jmal.clouddisk.service.impl;

import cn.hutool.core.convert.Convert;
import cn.hutool.core.date.LocalDateTimeUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IArticleDAO;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.Either;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.lucene.LuceneService;
import com.jmal.clouddisk.model.ArchivesVO;
import com.jmal.clouddisk.model.ArticleDTO;
import com.jmal.clouddisk.model.ArticleParamDTO;
import com.jmal.clouddisk.model.ArticleVO;
import com.jmal.clouddisk.model.CategoryDO;
import com.jmal.clouddisk.model.MarkdownBaseFile;
import com.jmal.clouddisk.model.MarkdownVO;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.Page;
import com.jmal.clouddisk.model.TagDO;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadImageDTO;
import com.jmal.clouddisk.model.UploadImageResult;
import com.jmal.clouddisk.model.Urlset;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.dto.FileBaseDTO;
import com.jmal.clouddisk.util.ImageExifUtil;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.model.rbac.UserLoginContext;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IMarkdownService;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.util.CalcMd5;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.JacksonUtil;
import com.jmal.clouddisk.util.MyFileUtils;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.TimeUntils;
import com.jmal.clouddisk.util.UploadPaths;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.types.ObjectId;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.BeanUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * @author jmal
 * @Description 文档管理
 * @Date 2020/12/11 4:35 下午
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class MarkdownServiceImpl implements IMarkdownService {

    private final IUserService userService;

    private final FileProperties fileProperties;

    private final CategoryService categoryService;

    private final SettingService settingService;

    private final TagService tagService;

    private final CommonFileService commonFileService;

    private final CommonUserFileService commonUserFileService;

    private final ApplicationEventPublisher eventPublisher;

    private final LuceneService luceneService;

    private final LogService logService;

    private final UserLoginHolder userLoginHolder;

    private final IArticleDAO articleDAO;

    private final IFileDAO fileDAO;

    private final MarkdownLinkImageDownloader linkImageDownloader;


    @Override
    public ResponseResult<FileDocument> getMarkDownOne(ArticleDTO articleDTO) {
        String mark = articleDTO.getMark();
        if (CharSequenceUtil.isBlank(mark)) {
            return ResultUtil.success(new FileDocument());
        }
        FileDocument fileDocument = articleDAO.getMarkdownOne(mark);
        if (fileDocument == null) {
            return ResultUtil.warning("该文章不存在");
        }
        String username = userService.userInfoById(fileDocument.getUserId()).getUsername();
        fileDocument.setUsername(username);
        return ResultUtil.success(fileDocument);
    }

    @Override
    public Page<List<MarkdownVO>> getArticles(Integer page, Integer pageSize) {
        ArticleDTO articleDTO = new ArticleDTO();
        articleDTO.setPageIndex(page);
        articleDTO.setPageSize(pageSize);
        return getArticles(articleDTO);
    }

    @Override
    public Urlset getSitemapXml() {
        String siteUrl = getSiteUrl();
        List<FileDocument> fileDocumentList = getArticlesUrl();
        Urlset urlset = new Urlset();
        List<Urlset.Url> urlList = new ArrayList<>();
        fileDocumentList.forEach(fileDocument -> {
            Urlset.Url url = new Urlset.Url();
            String prefix = "/s/";
            if (fileDocument.getAlonePage() != null && fileDocument.getAlonePage()) {
                prefix = "/o/";
            }
            String slug = fileDocument.getSlug();
            if (CharSequenceUtil.isBlank(slug)) {
                slug = fileDocument.getId();
            }
            url.setLoc(siteUrl + prefix + slug);
            url.setLastmod(LocalDateTimeUtil.format(fileDocument.getUpdateDate(), "yyyy-MM-dd"));
            urlList.add(url);
        });
        urlset.setUrl(urlList);
        return urlset;
    }

    @Override
    public String getSitemapTxt() {
        String siteUrl = getSiteUrl();
        List<FileDocument> fileDocumentList = getArticlesUrl();
        StringBuilder stringBuilder = new StringBuilder();
        fileDocumentList.forEach(fileDocument -> {
            stringBuilder.append(siteUrl);
            if (fileDocument.getAlonePage() != null && fileDocument.getAlonePage()) {
                stringBuilder.append("/o/");
            } else {
                stringBuilder.append("/s/");
            }
            String slug = fileDocument.getSlug();
            if (CharSequenceUtil.isBlank(slug)) {
                stringBuilder.append(fileDocument.getId());
            } else {
                stringBuilder.append(slug);
            }
            stringBuilder.append("\r\n");
        });
        return stringBuilder.toString();
    }

    private String getSiteUrl() {
        String siteUrl = settingService.getWebsiteSetting().getSiteUrl();
        if (siteUrl.endsWith("/")) {
            siteUrl = siteUrl.substring(0, siteUrl.length() - 1);
        }
        return siteUrl;
    }

    private List<FileDocument> getArticlesUrl() {
        return articleDAO.getAllReleaseArticles();
    }

    @Override
    public List<MarkdownVO> getAlonePages() {
        ArticleDTO articleDTO = new ArticleDTO();
        articleDTO.setIsAlonePage(true);
        return getMarkdownList(articleDTO).getData();
    }

    private Page<List<MarkdownVO>> getArticles(ArticleDTO articleDTO) {
        articleDTO.setIsRelease(true);
        ResponseResult<List<MarkdownVO>> responseResult = getMarkdownList(articleDTO);
        Page<List<MarkdownVO>> pageResult = new Page<>(articleDTO.getPageIndex() - 1, articleDTO.getPageSize(), Convert.toInt(responseResult.getCount()));
        pageResult.setData(responseResult.getData());
        return pageResult;
    }

    @Override
    public Page<List<MarkdownVO>> getArticlesByCategoryId(Integer page, Integer pageSize, String categoryId) {
        ArticleDTO articleDTO = new ArticleDTO();
        articleDTO.setPageIndex(page);
        articleDTO.setPageSize(pageSize);
        if (!CharSequenceUtil.isBlank(categoryId)) {
            articleDTO.setCategoryIds(new String[]{categoryId});
        }
        return getArticles(articleDTO);
    }

    @Override
    public Page<List<MarkdownVO>> getArticlesByTagId(int page, int pageSize, String tagId) {
        ArticleDTO articleDTO = new ArticleDTO();
        articleDTO.setPageIndex(page);
        articleDTO.setPageSize(pageSize);
        if (!CharSequenceUtil.isBlank(tagId)) {
            articleDTO.setTagIds(new String[]{tagId});
        }
        return getArticles(articleDTO);
    }

    @Override
    public Page<List<MarkdownVO>> getArticlesByKeyword(int page, int pageSize, String keyword) {
        ArticleDTO articleDTO = new ArticleDTO();
        articleDTO.setPageIndex(page);
        articleDTO.setPageSize(pageSize);
        articleDTO.setKeyword(keyword);
        return getArticles(articleDTO);
    }

    @Override
    public Page<List<MarkdownVO>> getArticlesByAuthor(int page, int pageSize, String userId) {
        ArticleDTO articleDTO = new ArticleDTO();
        articleDTO.setPageIndex(page);
        articleDTO.setPageSize(pageSize);
        articleDTO.setUserId(userId);
        return getArticles(articleDTO);
    }

    @Override
    public Page<Object> getArchives(Integer page, Integer pageSize) {
        boolean pagination = page != null && pageSize != null;
        org.springframework.data.domain.Page<ArchivesVO> archivesVOPage = articleDAO.getArchives(page, pageSize);
        Map<String, List<ArchivesVO>> resultMap = new LinkedHashMap<>();
        for (ArchivesVO proj : archivesVOPage.getContent()) {
            String day = proj.getDay();
            resultMap.computeIfAbsent(day, _ -> new ArrayList<>());
            ArchivesVO archivesVO = new ArchivesVO();
            archivesVO.setId(proj.getId());
            String name = proj.getName();
            archivesVO.setName(name.substring(0, name.length() - 3));
            archivesVO.setSlug(proj.getSlug());
            archivesVO.setDate(proj.getDate());
            resultMap.get(day).add(archivesVO);
        }

        if (page == null) {
            page = 1;
        }
        if (pageSize == null) {
            pageSize = 10;
        }
        Page<Object> pageResult;
        if (pagination) {
            pageResult = new Page<>(page - 1, pageSize, Convert.toInt(archivesVOPage.getTotalElements()));
        } else {
            pageResult = new Page<>(Convert.toInt(archivesVOPage.getTotalElements()));
        }
        pageResult.setData(resultMap.values());
        return pageResult;
    }

    @Override
    public ArticleVO getMarkDownContentBySlug(String slug) {
        ArticleVO articleVO;
        if (CharSequenceUtil.isBlank(slug)) {
            return null;
        }
        articleVO = articleDAO.findBySlug(slug);
        if (articleVO == null) {
            articleVO = articleDAO.findByFileId(slug);
        }
        if (articleVO == null) {
            return null;
        }
        String username = userService.userInfoById(articleVO.getUserId()).getShowName();
        articleVO.setUsername(username);
        String filename = articleVO.getName();
        articleVO.setName(filename.substring(0, filename.length() - articleVO.getSuffix().length() - 1));
        setOtherProperties(articleVO);
        return articleVO;
    }

    private void setOtherProperties(MarkdownBaseFile markdownBaseFile) {
        if (markdownBaseFile.getCategoryIds() != null) {
            List<CategoryDO> categories = categoryService.getCategoryListByIds(markdownBaseFile.getCategoryIds());
            markdownBaseFile.setCategories(categories);
        }
        if (markdownBaseFile.getTagIds() != null) {
            List<TagDO> tags = tagService.getTagListByIds(markdownBaseFile.getTagIds());
            markdownBaseFile.setTags(tags);
        }
    }

    @Override
    public ResponseResult<Object> sortMarkdown(List<String> fileIdList) {
        String callerUserId = userLoginHolder.getUserId();
        requireMarkdownCaller(userLoginHolder.getUsername(), callerUserId);
        if (fileIdList == null || fileIdList.isEmpty()) {
            return ResultUtil.success();
        }
        List<FileDocument> list = new ArrayList<>();
        Set<String> documentIds = new HashSet<>();
        for (String fileId : new LinkedHashSet<>(fileIdList)) {
            String documentId = requireOwnedMarkdown(fileId, callerUserId).getId();
            if (documentIds.add(documentId)) {
                FileDocument fileDocument = new FileDocument();
                fileDocument.setPageSort(list.size());
                fileDocument.setId(documentId);
                list.add(fileDocument);
            }
        }
        articleDAO.updatePageSort(list);
        return ResultUtil.success();
    }

    /***
     * 文档列表
     * @return List<MarkdownVO>
     */
    @Override
    public ResponseResult<List<MarkdownVO>> getMarkdownList(ArticleDTO articleDTO) {
        org.springframework.data.domain.Page<FileDocument> page = articleDAO.getMarkdownList(articleDTO);
        List<MarkdownVO> markdownVOList = page.getContent().parallelStream().map(Either.wrap(fileDocument -> getMarkdownVO(fileDocument, BooleanUtil.isTrue(articleDTO.getIsDraft())))).toList();
        return ResultUtil.success(markdownVOList).setCount(page.getTotalElements());
    }

    private MarkdownVO getMarkdownVO(FileDocument fileDocument, boolean isDraft) {
        MarkdownVO markdownVO = new MarkdownVO();
        if (isDraft && fileDocument.getDraft() != null) {
            markdownVO = JacksonUtil.parseObject(fileDocument.getDraft(), MarkdownVO.class);
            markdownVO.setId(fileDocument.getId());
        } else {
            BeanUtils.copyProperties(getFileDocument(fileDocument), markdownVO);
        }
        if (!CharSequenceUtil.isBlank(fileDocument.getDraft())) {
            markdownVO.setDraft(true);
        }
        setOtherProperties(markdownVO);
        String username = userService.userInfoById(fileDocument.getUserId()).getShowName();
        markdownVO.setUsername(username);
        return markdownVO;
    }

    /***
     * 修改fileDocument
     * 去掉文件名后缀
     * 添加用户头像
     * @param fileDocument FileDocument
     */
    private FileDocument getFileDocument(FileDocument fileDocument) {
        ConsumerDO user = userService.userInfoById(fileDocument.getUserId());
        String avatar = user.getAvatar();
        fileDocument.setUsername(user.getUsername());
        fileDocument.setContentText(null);
        String filename = fileDocument.getName();
        fileDocument.setName(filename.substring(0, filename.length() - fileDocument.getSuffix().length() - 1));
        fileDocument.setAvatar(avatar);
        return fileDocument;
    }

    @Override
    public ResponseResult<Object> editMarkdown(ArticleParamDTO upload) {
        String username = userLoginHolder.getUsername();
        String userId = userLoginHolder.getUserId();
        requireMarkdownCaller(username, userId);
        upload.setUsername(username);
        upload.setUserId(userId);
        boolean isUpdate = CharSequenceUtil.isNotBlank(upload.getFileId());
        LocalDateTime nowDate = LocalDateTime.now(TimeUntils.ZONE_ID);
        LocalDateTime uploadDate = nowDate;
        if (upload.getUploadDate() != null) {
            uploadDate = upload.getUploadDate();
        }
        FileDocument fileDocument = new FileDocument();
        if (isUpdate) {
            fileDocument = articleDAO.findByFileId(upload.getFileId(), Constants.CONTENT_TEXT, Constants.CONTENT_DRAFT, Constants.CONTENT_HTML);
            if (fileDocument == null) {
                return ResultUtil.warning("该文档不存在");
            }
            checkMarkdownOwner(userId, fileDocument);
            if (CommonFileService.isLock(new FileBaseDTO(fileDocument))) {
                throw new CommonException(ExceptionType.LOCKED_RESOURCES);
            }
        } else {
            fileDocument.setId(new ObjectId().toHexString());
        }
        String requestedName = UploadPaths.segment(upload.getFilename());
        String filename = isUpdate && Boolean.TRUE.equals(upload.getIsDraft()) ? fileDocument.getName() : requestedName;
        if (fileDAO.existsByNameAndIdNotIn(filename, upload.getFileId())) {
            return ResultUtil.warning("该标题已存在");
        }
        String currentDirectory = syncDocFile(upload, uploadDate, fileDocument, filename, isUpdate);
        fileDocument.setSuffix(MyFileUtils.extName(filename));
        fileDocument.setUserId(upload.getUserId());
        fileDocument.setUpdateDate(nowDate);
        fileDocument.setPath(currentDirectory);
        fileDocument.setSize((long) upload.getContentText().length());
        fileDocument.setContentType(Constants.CONTENT_TYPE_MARK_DOWN);
        fileDocument.setMd5(CalcMd5.getMd5(filename + upload.getContentText()));
        fileDocument.setUploadDate(uploadDate);
        fileDocument.setName(filename);
        fileDocument.setCover(upload.getCover());
        String slug = getSlug(upload.getSlug(), filename, fileDocument.getId());
        fileDocument.setSlug(slug);
        fileDocument.setCategoryIds(List.of(upload.getCategoryIds()));
        fileDocument.setTagIds(List.of(tagService.getTagIdsByNames(upload.getTagNames())));
        fileDocument.setIsFolder(false);
        if (upload.getIsAlonePage() != null && upload.getIsAlonePage()) {
            fileDocument.setAlonePage(true);
        }
        if (upload.getPageSort() != null) {
            fileDocument.setPageSort(upload.getPageSort());
        }
        articleDAO.upsert(upload, isUpdate, fileDocument);
        luceneService.pushCreateIndexQueue(upload.getFileId());
        return ResultUtil.success(upload.getFileId());
    }

    private String syncDocFile(ArticleParamDTO upload, LocalDateTime uploadDate, FileDocument document,
                               String filename, boolean isUpdate) {
        String requestedDirectory = upload.getCurrentDirectory();
        Path requested = requestedDirectory == null ? null : UploadPaths.directory(requestedDirectory);
        boolean monthlyDirectory = !isUpdate && requested == null;
        Path directory = isUpdate ? UploadPaths.directory(document.getPath())
                : monthlyDirectory ? UploadPaths.directory(fileProperties.getDocumentDir())
                        .resolve(TimeUntils.getFileTimeStrOfMonth(uploadDate)) : requested;
        String username = upload.getUsername();
        try {
            Path root = Path.of(fileProperties.getRootDir()).toRealPath();
            if (requested != null) {
                UploadPaths.local(root, UploadPaths.userPath(username, requested), true);
            }
            Path relative = UploadPaths.userPath(username, directory);
            Path target = UploadPaths.local(root, relative.resolve(UploadPaths.segment(filename)), false);
            Path previous = isUpdate
                    ? UploadPaths.local(root, relative.resolve(UploadPaths.segment(document.getName())), false) : null;
            if (monthlyDirectory) {
                commonUserFileService.upsertFolder(directory, username, upload.getUserId());
            }
            Files.createDirectories(target.getParent());
            boolean replace = target.equals(previous);
            if (replace) {
                Files.writeString(target, upload.getContentText(), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            } else {
                Files.writeString(target, upload.getContentText(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            }
            if (previous != null && !replace) {
                Files.deleteIfExists(previous);
            }
            return directory.toString().isEmpty() ? File.separator : File.separator + directory + File.separator;
        } catch (IOException e) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "保存文档失败");
        }
    }

    private static void requireMarkdownCaller(String username, String userId) {
        if (CharSequenceUtil.isBlank(username) || CharSequenceUtil.isBlank(userId)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        UploadPaths.segment(username);
    }

    private static void checkMarkdownOwner(String userId, FileDocument document) {
        if (!userId.equals(document.getUserId()) || document.getMountFileId() != null
                || Boolean.TRUE.equals(document.getIsFolder())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
    }

    @Override
    public ResponseResult<Object> deleteDraft(String fileId, String ignoredUsername) {
        String callerUsername = userLoginHolder.getUsername();
        String callerUserId = userLoginHolder.getUserId();
        requireMarkdownCaller(callerUsername, callerUserId);
        FileDocument document = requireOwnedMarkdown(fileId, callerUserId);
        if (CommonFileService.isLock(new FileBaseDTO(document))) {
            throw new CommonException(ExceptionType.LOCKED_RESOURCES);
        }
        articleDAO.deleteDraft(fileId, callerUsername);
        return ResultUtil.success();
    }

    private FileDocument requireOwnedMarkdown(String fileId, String callerUserId) {
        if (CharSequenceUtil.isBlank(fileId)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        FileDocument document = articleDAO.findByFileId(fileId, Constants.CONTENT_TEXT, Constants.CONTENT_DRAFT, Constants.CONTENT_HTML);
        if (document == null) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        checkMarkdownOwner(callerUserId, document);
        return document;
    }

    private String getSlug(String newSlug, String name, String fileId) {
        String baseSlug = CharSequenceUtil.isBlank(newSlug) ? name : newSlug;
        if (!fileDAO.existsBySlugAndIdNot(baseSlug, fileId)) {
            return newSlug;
        }
        for (int i = 0; i < 3; i++) {
            String trySlug = baseSlug + RandomUtil.randomInt(1, 10000);
            if (!fileDAO.existsBySlugAndIdNot(trySlug, fileId)) {
                return trySlug;
            }
        }
        return new ObjectId().toHexString();
    }

    @Override
    public ResponseResult<Object> editTextByPath(UploadApiParamDTO upload) {
        commonFileService.checkPermissionUsername(upload.getUsername(), upload.getOperationPermissionList(), OperationPermission.PUT);
        Path relative = UploadPaths.directory(upload.getRelativePath());
        if (relative.toString().isEmpty()) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE);
        }
        try {
            Path root = Path.of(fileProperties.getRootDir()).toRealPath();
            Path file = UploadPaths.local(root, UploadPaths.userPath(upload.getUsername(), relative), false);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new CommonException(ExceptionType.FILE_NOT_FIND);
            }
            if (CommonFileService.isLock(file.toFile(), root.toString(), upload.getUsername())) {
                throw new CommonException(ExceptionType.LOCKED_RESOURCES);
            }
            Files.writeString(file, upload.getContentText(), StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "保存文档失败");
        }
        String userId = userService.getUserIdByUserName(upload.getUsername());
        // 文件操作日志
        logService.asyncAddLogFileOperation(upload.getUsername(), upload.getRelativePath(), "修改文件");
        // 修改文件之后保存历史版本
        String operator = userLoginHolder.getUsername();
        Completable.fromAction(() -> {
                    eventPublisher.publishEvent(new FileVersionEvent(this, upload.getUsername(), relative.toString(), userId, operator));
                }).subscribeOn(Schedulers.io())
                .doOnError(e -> log.error(e.getMessage(), e))
                .onErrorComplete()
                .subscribe();

        return ResultUtil.success();
    }

    @Override
    public ResponseResult<Object> uploadMarkdownImage(UploadImageDTO upload) throws CommonException {
        String username = userLoginHolder.getUsername();
        String userId = userLoginHolder.getUserId();
        requireMarkdownCaller(username, userId);
        upload.setUsername(username);
        upload.setUserId(userId);
        Path directory = getDocImagePaths(upload);
        List<UploadImageResult> list = new ArrayList<>();
        MultipartFile[] multipartFiles = upload.getFiles();
        if (multipartFiles != null) {
            for (MultipartFile multipartFile : multipartFiles) {
                list.add(uploadImage(upload, directory, multipartFile));
            }
        }
        return ResultUtil.success(list);
    }

    @Override
    public ResponseResult<Object> uploadMarkdownLinkImage(UploadImageDTO upload) {
        UserLoginContext user = userLoginHolder.getCurrentUser();
        String username = user.getUsername();
        String userId = user.getUserId();
        if (CharSequenceUtil.isBlank(username) || CharSequenceUtil.isBlank(userId)) {
            throw new CommonException(ExceptionType.LOGIN_EXCEPTION);
        }
        if (CharSequenceUtil.isBlank(upload.getUrl())) {
            return ResultUtil.warning("url不能为空");
        }
        try {
            MarkdownLinkImageDownloader.Download download = linkImageDownloader.download(upload.getUrl());
            byte[] raster = MarkdownLinkImageRaster.reencode(download.bytes());
            return storeLinkImage(download.originalUrl(), raster, username, userId);
        } catch (IOException e) {
            log.debug("Failed to import a Markdown link image", e);
            throw new CommonException(ExceptionType.WARNING.getCode(), "上传失败: 无法导入链接图片");
        }
    }

    private ResponseResult<Object> storeLinkImage(String originalUrl, byte[] raster, String username, String userId)
            throws IOException {
        // Link imports use a server-owned destination, never a file ID, filename or path from the request.
        Path directory = UploadPaths.directory(fileProperties.getDocumentImgDir()).resolve(TimeUntils.getFileTimeStrOfMonth());
        Path userDirectory = UploadPaths.userPath(username, directory);
        Path configuredRoot = Path.of(fileProperties.getRootDir());
        Path canonicalRoot = configuredRoot.toRealPath();
        UploadPaths.local(canonicalRoot, userDirectory, true);
        commonUserFileService.upsertFolder(directory, username, userId);

        // The bytes are freshly encoded WebP. Bypass the generic upload/conversion path completely.
        Path relative = userDirectory.resolve(UUID.randomUUID() + ".webp");
        Path output = UploadPaths.local(canonicalRoot, relative, false);
        boolean created = false;
        boolean registered = false;
        try {
            try (var stream = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                created = true;
                stream.write(raster);
            }
            File file = configuredRoot.resolve(relative).toFile();
            String fileId = commonUserFileService.createFile(username, file, userId, true);
            // createFile may return its generated ID even if persistence failed.
            if (CharSequenceUtil.isBlank(fileId) || !fileDAO.existsById(fileId)) {
                throw new IOException("Could not register imported image");
            }
            registered = true;
            String filepath = getFileShareUrl(fileId, file);
            return ResultUtil.success(new UploadImageResult(filepath, originalUrl, fileId, file.getName(), filepath));
        } finally {
            if (created && !registered) {
                Files.deleteIfExists(output);
            }
        }
    }

    /***
     * 上传成功后返回文件名和路径
     * @param upload UploadImageDTO
     * @param multipartFile MultipartFile
     * @return
     * {
     *    "filename1": "filepath1",
     *    "filename2": "filepath2"
     *    }
     */
    private UploadImageResult uploadImage(UploadImageDTO upload, Path docImagePaths, MultipartFile multipartFile) {
        String originalFilename = FileNameUtils.validateAndSanitizeFilename(multipartFile.getOriginalFilename());
        String fileName = UploadPaths.segment(TimeUntils.getFileTimeStrOfDay() + originalFilename);
        String username = upload.getUsername();
        String userId = upload.getUserId();

        try (InputStream inputStream = multipartFile.getInputStream()) {
            Path root = Path.of(fileProperties.getRootDir()).toRealPath();
            Path directory = UploadPaths.userPath(username, docImagePaths);
            UploadPaths.local(root, directory.resolve(fileName), false);
            String extension = FileUtil.getSuffix(fileName);
            if (!Constants.SUFFIX_WEBP.equals(extension) && ImageExifUtil.needToHandle(extension)) {
                String webpName = StrUtil.removeSuffix(fileName, "." + extension) + Constants.POINT_SUFFIX_WEBP;
                UploadPaths.local(root, directory.resolve(webpName), false);
            }
            commonUserFileService.upsertFolder(docImagePaths, username, userId);
            File newFile = commonUserFileService.createFileWithConversion(fileName, username, docImagePaths, inputStream);
            String fileId = commonUserFileService.createFile(username, newFile, userId, true);
            String filepath = getFileShareUrl(fileId, newFile);
            return new UploadImageResult(null, null, fileId, newFile.getName(), filepath);
        } catch (IOException e) {
            log.error("Failed to upload image: {}", originalFilename, e);
            throw new CommonException(ExceptionType.WARNING, "上传失败: " + e.getMessage());
        }
    }

    @NotNull
    private static String getFileShareUrl(String fileId, File newFile) {
        return org.apache.catalina.util.URLEncoder.DEFAULT.encode(ShareFileInterceptor.SHARE_FILE_PREFIX + fileId + "/" + newFile.getName(), StandardCharsets.UTF_8);
    }

    @NotNull
    private Path getDocImagePaths(UploadImageDTO upload) {
        Path docImagePaths;
        String markdownFileId = upload.getFileId();
        if (CharSequenceUtil.isNotBlank(markdownFileId) && !"undefined".equals(markdownFileId)) {
            FileDocument fileDocument = commonFileService.getById(markdownFileId);
            if (fileDocument == null) {
                throw new CommonException(ExceptionType.FILE_NOT_FIND);
            }
            checkMarkdownOwner(upload.getUserId(), fileDocument);
            UploadPaths.segment(fileDocument.getName());
            docImagePaths = UploadPaths.directory(fileDocument.getPath());
        } else {
            docImagePaths = UploadPaths.directory(fileProperties.getDocumentImgDir()).resolve(TimeUntils.getFileTimeStrOfMonth());
        }
        return docImagePaths;
    }

}
