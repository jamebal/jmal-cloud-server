package com.jmal.clouddisk.dao.impl.mongodb;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IArticleDAO;
import com.jmal.clouddisk.dao.impl.mongodb.repository.FileDocumentRepository;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.lucene.LuceneQueryService;
import com.jmal.clouddisk.model.ArchivesVO;
import com.jmal.clouddisk.model.ArticleDTO;
import com.jmal.clouddisk.model.ArticleParamDTO;
import com.jmal.clouddisk.model.ArticleVO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.util.JacksonUtil;
import com.jmal.clouddisk.util.MongoUtil;
import com.jmal.clouddisk.util.MyFileUtils;
import com.jmal.clouddisk.util.UploadPaths;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.List;

@Repository
@RequiredArgsConstructor
@ConditionalOnProperty(name = "jmalcloud.datasource.type", havingValue = "mongodb")
@Slf4j
public class ArticleDAOImpl implements IArticleDAO {

    private final MongoTemplate mongoTemplate;

    private final FileDocumentRepository fileDocumentRepository;

    private final IUserService userService;

    private final CommonFileService commonFileService;

    private final FileProperties fileProperties;

    private final LuceneQueryService luceneQueryService;

    @Override
    public FileDocument getMarkdownOne(String mark) {
        FileDocument fileDocument = mongoTemplate.findById(mark, FileDocument.class, CommonFileService.COLLECTION_NAME);
        if (fileDocument != null) {
            String username = userService.userInfoById(fileDocument.getUserId()).getUsername();
            fileDocument.setUsername(username);
            String currentDirectory = commonFileService.getUserDirectory(fileDocument.getPath());
            File file = Paths.get(fileProperties.getRootDir(), username, currentDirectory, fileDocument.getName()).toFile();
            String content = FileUtil.readString(file, MyFileUtils.getFileCharset(file));
            fileDocument.setContentText(content);
        }
        return fileDocument;
    }

    @Override
    public Page<FileDocument> getMarkdownList(ArticleDTO articleDTO) {
        Query query = new Query();
        // 查询条件
        query.addCriteria(Criteria.where(Constants.SUFFIX).is("md"));
        query.addCriteria(Criteria.where("path").regex("^" + ReUtil.escape(fileProperties.getDocumentDir())));
        if (!CharSequenceUtil.isBlank(articleDTO.getUserId())) {
            query.addCriteria(Criteria.where(IUserService.USER_ID).is(articleDTO.getUserId()));
        }
        if (articleDTO.getIsRelease() != null && articleDTO.getIsRelease()) {
            query.addCriteria(Criteria.where(Constants.RELEASE).is(true));
        }
        if (articleDTO.getIsAlonePage() != null && articleDTO.getIsAlonePage()) {
            query.addCriteria(Criteria.where(Constants.ALONE_PAGE).exists(true));

            if (CharSequenceUtil.isBlank(articleDTO.getSortableProp()) || CharSequenceUtil.isBlank(articleDTO.getOrder())) {
                articleDTO.setOrder(Constants.ASCENDING);
                articleDTO.setSortableProp("pageSort");
            }
        } else {
            query.addCriteria(Criteria.where(Constants.ALONE_PAGE).exists(false));
        }
        if (articleDTO.getIsDraft() != null && articleDTO.getIsDraft()) {
            query.addCriteria(Criteria.where(Constants.CONTENT_DRAFT).exists(true));
        }
        if (articleDTO.getCategoryIds() != null && articleDTO.getCategoryIds().length > 0) {
            query.addCriteria(Criteria.where("categoryIds").in((Object[]) articleDTO.getCategoryIds()));
        }
        if (articleDTO.getTagIds() != null && articleDTO.getTagIds().length > 0) {
            query.addCriteria(Criteria.where(Constants.TAG_IDS).in((Object[]) articleDTO.getTagIds()));
        }

        if (!CharSequenceUtil.isBlank(articleDTO.getKeyword())) {
            List<String> luceneFileIds = luceneQueryService.findByArticleKeyword(articleDTO.getKeyword());
            query.addCriteria(Criteria.where("_id").in(luceneFileIds));
        }

        if (CharSequenceUtil.isBlank(articleDTO.getSortableProp()) || CharSequenceUtil.isBlank(articleDTO.getOrder())) {
            articleDTO.setOrder(Constants.DESCENDING);
            articleDTO.setSortableProp(Constants.UPLOAD_DATE);
        }

        // 只保留需要的字段
        query.fields()
                .include("_id")
                .include("cover")
                .include(Constants.FILENAME_FIELD)
                .include(IUserService.USER_ID)
                .include(Constants.CONTENT_TYPE)
                .include(Constants.UPDATE_DATE)
                .include(Constants.UPLOAD_DATE)
                .include(Constants.CONTENT_DRAFT)
                .include("pageSort")
                .include("slug")
                .include("suffix")
                .include(Constants.RELEASE)
                .include("tagIds")
                .include("categoryIds");

        long total = mongoTemplate.count(query, FileDocument.class);

        Pageable pageable = articleDTO.getPageable();
        if (total == 0) {
            return Page.empty(pageable);
        }
        query.with(pageable);


        List<FileDocument> fileDocumentList = mongoTemplate.find(query, FileDocument.class, CommonFileService.COLLECTION_NAME);
        return  new PageImpl<>(fileDocumentList, pageable, total);
    }

    @Override
    public List<FileDocument> getAllReleaseArticles() {
        Query query = new Query();
        query.addCriteria(Criteria.where(Constants.RELEASE).is(true));
        return mongoTemplate.find(query, FileDocument.class);
    }

    @Override
    public Page<ArchivesVO> getArchives(Integer page, Integer pageSize) {
        // 1. 获取总数
        long totalCount = fileDocumentRepository.countByReleaseIsTrueAndAlonePageExists(true, false);

        // 2. 准备分页参数
        boolean pagination = (page != null && pageSize != null);
        Pageable pageable = Pageable.unpaged();
        if (pagination) {
            pageable = PageRequest.of(page - 1, pageSize);
        }

        // 3. 执行聚合查询
        List<ArchivesVO> projections = fileDocumentRepository.findArchives(pageable);

        return new PageImpl<>(projections, pageable, totalCount);
    }

    @Override
    public ArticleVO findBySlug(String slug) {
        Query query = new Query();
        query.addCriteria(Criteria.where("slug").is(slug));
        return mongoTemplate.findOne(query, ArticleVO.class, CommonFileService.COLLECTION_NAME);
    }

    @Override
    public ArticleVO findByFileId(String fileId) {
        return mongoTemplate.findById(fileId, ArticleVO.class, CommonFileService.COLLECTION_NAME);
    }

    @Override
    public void updatePageSort(List<FileDocument> list) {
        list.parallelStream().forEach(doc -> {
            Query query = new Query();
            query.addCriteria(Criteria.where("_id").is(doc.getId()));
            Update update = new Update();
            update.set("pageSort", doc.getPageSort());
            mongoTemplate.updateFirst(query, update, CommonFileService.COLLECTION_NAME);
        });
    }

    @Override
    public FileDocument findByFileId(String fileId, String... excludeFields) {
        Query query = new Query();
        query.addCriteria(Criteria.where("_id").is(fileId));
        if (excludeFields != null) {
            query.fields().exclude(excludeFields);
        }
        return mongoTemplate.findOne(query, FileDocument.class, CommonFileService.COLLECTION_NAME);
    }

    @Override
    public String newArticle(FileDocument fileDocument) {
        FileDocument saved = mongoTemplate.save(fileDocument, CommonFileService.COLLECTION_NAME);
        return saved.getId();
    }

    @Override
    public void upsert(ArticleParamDTO upload, boolean isUpdate, FileDocument fileDocument) {
        Update update = getUpdate(upload, isUpdate, fileDocument);
        if (!isUpdate) {
            String newFileId = newArticle(fileDocument);
            upload.setFileId(newFileId);
        }
        mongoTemplate.upsert(new Query().addCriteria(Criteria.where("_id").is(upload.getFileId())), update, CommonFileService.COLLECTION_NAME);
    }

    @Override
    public void deleteDraft(String fileId, String username) {
        Query query = new Query();
        query.addCriteria(Criteria.where("_id").is(fileId));
        FileDocument fileDocument = mongoTemplate.findOne(query, FileDocument.class, CommonFileService.COLLECTION_NAME);
        if (fileDocument == null || fileDocument.getDraft() == null) {
            return;
        }
        String draftJson = fileDocument.getDraft();
        FileDocument draft = CharSequenceUtil.isBlank(draftJson) ? null : JacksonUtil.parseObject(draftJson, FileDocument.class);
        try {
            Path root = Path.of(fileProperties.getRootDir()).toRealPath();
            Path draftFile = draft == null ? null : UploadPaths.local(root, UploadPaths.userPath(username, UploadPaths.directory(draft.getPath()))
                    .resolve(UploadPaths.segment(draft.getName())), false);
            Path file = UploadPaths.local(root, UploadPaths.userPath(username, UploadPaths.directory(fileDocument.getPath()))
                    .resolve(UploadPaths.segment(fileDocument.getName())), false);
            String contentText = fileDocument.getContentText();
            if (contentText != null) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, contentText, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            }
            if (draftFile != null && (contentText == null || !draftFile.equals(file))
                    && Files.isRegularFile(draftFile, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(draftFile);
            }
        } catch (IOException e) {
            log.error("删除草稿或恢复正文失败, fileId: {}", fileId, e);
            throw new CommonException(ExceptionType.FAIL_DELETE_FILE);
        }
        Update update = new Update();
        update.unset(Constants.CONTENT_DRAFT);
        mongoTemplate.updateFirst(query, update, FileDocument.class, CommonFileService.COLLECTION_NAME);
    }

    @Override
    public long countByCategoryIdsAndRelease(String id) {
        Query query = new Query();
        query.addCriteria(Criteria.where("categoryIds").is(id));
        query.addCriteria(Criteria.where(Constants.RELEASE).is(true));
        return mongoTemplate.count(query, FileDocument.class);
    }

    private static Update getUpdate(ArticleParamDTO upload, boolean isUpdate, FileDocument fileDocument) {
        boolean isDraft = false;
        if (Boolean.TRUE.equals(upload.getIsDraft())) {
            isDraft = true;
        } else {
            fileDocument.setRelease(true);
            fileDocument.setContentText(upload.getContentText());
            fileDocument.setHtml(upload.getHtml());
        }
        if (!isDraft) {
            fileDocument.setDraft(null);
        }
        Update update = MongoUtil.getUpdate(fileDocument);
        if (isDraft) {
            // 保存草稿
            if (isUpdate && !StrUtil.isBlankIfStr(upload.getIsRelease())) {
                update = new Update();
            }
            fileDocument.setContentText(upload.getContentText());
            fileDocument.setDraft(null);
            update.set(Constants.CONTENT_DRAFT, JacksonUtil.toJSONStringWithDateFormat(fileDocument, "yyyy-MM-dd HH:mm:ss"));
        } else {
            if (upload.getFileId() != null) {
                update.unset(Constants.CONTENT_DRAFT);
            }
        }
        return update;
    }

}
