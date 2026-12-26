package com.jmal.clouddisk.lucene;

import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.BooleanUtil;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IFileQueryDAO;
import com.jmal.clouddisk.dao.ISearchHistoryDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.TagDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.FileIntroVO;
import com.jmal.clouddisk.model.file.dto.FileBaseDTO;
import com.jmal.clouddisk.model.query.SearchDTO;
import com.jmal.clouddisk.model.query.SearchOptionHistoryDO;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.TagService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.ShortSignedIdUtil;
import com.jmal.clouddisk.util.TimeUntils;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.jmal.clouddisk.lucene.LuceneService.FIELD_TAG_ID;

@Service
@RequiredArgsConstructor
@Slf4j
public class SearchFileService {

    private final LuceneQueryService luceneQueryService;
    private final UserLoginHolder userLoginHolder;
    private final TagService tagService;
    private final ISearchHistoryDAO searchHistoryDAO;
    private final IFileDAO fileDAO;
    private final IFileQueryDAO fileQueryDAO;
    private final CommonUserService userService;
    private final IShareDAO shareDAO;
    private final HttpServletRequest request;

    private static final long HALF_YEAR_TIME = 182L * 24 * 60 * 60 * 1000;

    public ResponseResult<List<FileIntroVO>> searchFile(SearchDTO searchDTO) {
        String userId = userLoginHolder.getUserId();
        if (CharSequenceUtil.isBlank(userId) || CharSequenceUtil.isBlank(searchDTO.getKeyword())) {
            return emptySearch();
        }
        try {
            List<SearchScope> scopes = resolveScopes(searchDTO, userId);
            if (scopes.isEmpty()) {
                return emptySearch();
            }
            Query query = getQuery(searchDTO, userId, scopes);
            // Both the Lucene hit and current database metadata must be inside an authorized scope.
            Page<String> page = luceneQueryService.findAuthorized(query, searchDTO,
                    ids -> fileDAO.findAllFileBaseDTOByIdIn(ids).stream()
                            .filter(file -> isInScope(scopes, file.getUserId(), file.getPath()))
                            .map(FileBaseDTO::getId).collect(Collectors.toSet()));
            Set<String> pageIds = new HashSet<>(page.getContent());
            List<FileIntroVO> results = pageIds.isEmpty() ? List.of()
                    : fileQueryDAO.findAllFileIntroVOByIdIn(page.getContent()).stream()
                            .filter(file -> pageIds.contains(file.getId()) && isInScope(scopes, file.getUserId(), file.getPath()))
                            .toList();
            ResponseResult<List<FileIntroVO>> result = ResultUtil.success(results).setCount(page.getTotalElements());
            if (scopes.size() == 1 && CharSequenceUtil.isNotBlank(searchDTO.getFolder())
                    && !BooleanUtil.isTrue(searchDTO.getSearchOverall()) && !userId.equals(scopes.getFirst().ownerId())) {
                String fileUsername = userService.getUserNameById(scopes.getFirst().ownerId());
                if (fileUsername != null) {
                    result.setProps(Map.of("fileUsername", fileUsername));
                }
            }

            SearchOptionHistoryDO history = searchDTO.toSearchOptionDO(userId);
            Completable.fromAction(() -> addSearchHistory(history)).subscribeOn(Schedulers.io())
                    .doOnError(e -> log.error(e.getMessage(), e))
                    .onErrorComplete()
                    .subscribe();
            return result;
        } catch (ParseException | IllegalArgumentException e) {
            log.error("搜索失败", e);
            return emptySearch();
        }
    }

    private static ResponseResult<List<FileIntroVO>> emptySearch() {
        return ResultUtil.<List<FileIntroVO>>success(List.of()).setCount(0);
    }

    private void addSearchHistory(SearchOptionHistoryDO history) {
        long now = System.currentTimeMillis();
        history.setSearchTime(now);
        String userId = history.getUserId();
        searchHistoryDAO.removeByUserIdAndKeyword(history.getKeyword(), userId);
        searchHistoryDAO.removeByUserIdAndSearchTimeLessThan(userId, now - HALF_YEAR_TIME);
        searchHistoryDAO.save(history);
    }

    public List<SearchDTO> recentlySearchHistory(String keyword) {
        String userId = userLoginHolder.getUserId();
        if (CharSequenceUtil.isBlank(userId)) {
            return List.of();
        }
        // 最近6条搜索记录
        Sort sort = Sort.by(Sort.Direction.DESC, "searchTime");
        Pageable pageable = PageRequest.of(0, 6, sort);
        List<SearchOptionHistoryDO> searchOptionHistoryDOList = searchHistoryDAO.findRecentByUserIdAndKeyword(userId, keyword, pageable);
        return searchOptionHistoryDOList.stream().map(SearchOptionHistoryDO::toSearchDTO).toList();
    }

    public void deleteSearchHistory(String id) {
        if (CharSequenceUtil.isBlank(id)) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS);
        }
        String userId = userLoginHolder.getUserId();
        if (CharSequenceUtil.isBlank(userId)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        searchHistoryDAO.removeByIdAndUserId(id, userId);
    }

    public void deleteAllSearchHistory() {
        String userId = userLoginHolder.getUserId();
        if (CharSequenceUtil.isBlank(userId)) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS);
        }
        searchHistoryDAO.removeAllByUserId(userId);
    }

    private Query getQuery(SearchDTO searchDTO, String userId, List<SearchScope> scopes) throws ParseException {
        BooleanQuery.Builder scopeQuery = new BooleanQuery.Builder();
        for (SearchScope scope : scopes) {
            BooleanQuery.Builder branch = new BooleanQuery.Builder()
                    .add(luceneQueryService.getUserIdQuery(scope.ownerId()), BooleanClause.Occur.FILTER);
            if (!"/".equals(scope.directory())) {
                branch.add(LuceneQueryService.getPathQueryBuilder(scope.directory()), BooleanClause.Occur.FILTER);
            }
            if (userId.equals(scope.ownerId())) {
                addPersonalOptions(searchDTO, scope, branch);
            }
            scopeQuery.add(branch.build(), BooleanClause.Occur.SHOULD);
        }
        BooleanQuery.Builder query = new BooleanQuery.Builder()
                .add(scopeQuery.build(), BooleanClause.Occur.FILTER)
                .add(luceneQueryService.getKeywordQuery(searchDTO), BooleanClause.Occur.MUST);
        BooleanQuery options = getOtherOption(searchDTO);
        if (!options.clauses().isEmpty()) {
            query.add(options, BooleanClause.Occur.FILTER);
        }
        return query.build();
    }

    private List<SearchScope> resolveScopes(SearchDTO dto, String userId) {
        boolean overall = BooleanUtil.isTrue(dto.getSearchOverall());
        boolean searchMount = BooleanUtil.isTrue(dto.getSearchMount());
        String folderId = dto.getFolder();
        if (!overall && CharSequenceUtil.isNotBlank(folderId) && !Constants.REGION_DEFAULT.equals(folderId)) {
            FileDocument folder = fileQueryDAO.findBaseFileDocumentById(folderId, true);
            if (folder == null || !BooleanUtil.isTrue(folder.getIsFolder())) {
                return List.of();
            }
            SearchScope selected = folderScope(folder.getUserId(), folder.getPath(), folder.getName());
            if (selected == null) {
                return List.of();
            }
            if (userId.equals(selected.ownerId())) {
                if (CharSequenceUtil.isBlank(folder.getMountFileId())) {
                    if (!searchMount) {
                        return List.of(selected);
                    }
                    List<SearchScope> scopes = new ArrayList<>();
                    scopes.add(selected);
                    grantedMounts(userId).stream().map(MountScope::scope).distinct().forEach(scopes::add);
                    return scopes;
                }
                // When a local mount entry was selected, resolve only its authorized target.
                return grantedMounts(userId).stream().filter(mount -> folder.getMountFileId().equals(mount.id()))
                        .map(MountScope::scope).toList();
            }
            // An ID in another user's tree is usable only beneath a current authorized mount.
            return grantedMounts(userId).stream().anyMatch(mount -> mount.scope().contains(selected.ownerId(), selected.directory()))
                    ? List.of(selected) : List.of();
        }

        List<SearchScope> scopes = new ArrayList<>();
        boolean onlyMounts = BooleanUtil.isTrue(dto.getIsMount());
        if (!onlyMounts) {
            String currentDirectory = dto.getCurrentDirectory();
            String path = CharSequenceUtil.isBlank(currentDirectory) ? "/" : currentDirectory;
            String directory = directoryPrefix(path.startsWith("/") ? path : "/" + path);
            if (directory == null) {
                return List.of();
            }
            scopes.add(new SearchScope(userId, directory));
        }
        if (searchMount || onlyMounts) {
            grantedMounts(userId).stream().map(MountScope::scope).distinct().forEach(scopes::add);
        }
        return scopes;
    }

    private List<MountScope> grantedMounts(String userId) {
        List<FileBaseDTO> targets = fileDAO.findMountFileBaseDTOByUserId(userId);
        if (targets.isEmpty()) {
            return List.of();
        }
        String shareToken = request.getHeader(Constants.SHARE_TOKEN);
        List<MountScope> mounts = new ArrayList<>();
        for (FileBaseDTO target : targets) {
            SearchScope scope = folderScope(target);
            if (scope != null && CharSequenceUtil.isNotBlank(target.getId()) && hasValidShare(target.getId(), scope, shareToken)) {
                mounts.add(new MountScope(target.getId(), scope));
            }
        }
        return mounts;
    }

    private boolean hasValidShare(String fileId, SearchScope scope, String token) {
        ShareDO share = shareDAO.findByFileId(fileId);
        if (!isActiveShare(share, fileId, scope.ownerId())) {
            return false;
        }
        // Old mount rows can exist without ever verifying a private share's extraction code.
        String privateCode = share.getExtractionCode();
        boolean privateShare = BooleanUtil.isTrue(share.getIsPrivacy());
        Set<String> visited = new HashSet<>();
        visited.add(share.getId());
        String parentId = share.getFatherShareId();
        while (CharSequenceUtil.isNotBlank(parentId)) {
            if (!visited.add(parentId)) {
                return false;
            }
            ShareDO parent = shareDAO.findById(parentId);
            if (parent == null || !parentId.equals(parent.getId()) || !isActiveShare(parent, parent.getFileId(), scope.ownerId())) {
                return false;
            }
            // Inherited sub-shares cannot outlive, escape or weaken their parent grant.
            SearchScope parentScope = folderScope(fileDAO.findFileBaseDTOById(parent.getFileId()));
            if (parentScope == null || !parentScope.contains(scope.ownerId(), scope.directory())
                    || parentScope.directory().equals(scope.directory())) {
                return false;
            }
            if (BooleanUtil.isTrue(parent.getIsPrivacy())
                    && (!privateShare || CharSequenceUtil.isBlank(privateCode) || !privateCode.equals(parent.getExtractionCode()))) {
                return false;
            }
            parentId = parent.getFatherShareId();
        }
        if (!privateShare) {
            return true;
        }
        if (CharSequenceUtil.isBlank(privateCode) || !ShortSignedIdUtil.isValidTokenFormat(token)) {
            return false;
        }
        var verified = ShortSignedIdUtil.verifyToken(token, privateCode);
        return verified.isValid() && share.getId().equals(verified.getKey());
    }

    private static boolean isActiveShare(ShareDO share, String fileId, String ownerId) {
        return share != null && CharSequenceUtil.isNotBlank(share.getId()) && CharSequenceUtil.isNotBlank(fileId)
                && fileId.equals(share.getFileId()) && ownerId.equals(share.getUserId())
                && BooleanUtil.isTrue(share.getIsFolder())
                && (share.getExpireDate() == null || share.getExpireDate().isAfter(LocalDateTime.now(TimeUntils.ZONE_ID)));
    }

    private static SearchScope folderScope(FileBaseDTO folder) {
        return folder != null && BooleanUtil.isTrue(folder.getIsFolder())
                ? folderScope(folder.getUserId(), folder.getPath(), folder.getName()) : null;
    }

    private static SearchScope folderScope(String ownerId, String path, String name) {
        String directory = storedDirectory(path);
        if (CharSequenceUtil.isBlank(ownerId) || directory == null || CharSequenceUtil.isBlank(name) || name.contains("/")) {
            return null;
        }
        String prefix = directoryPrefix(directory + name);
        return prefix == null ? null : new SearchScope(ownerId, prefix);
    }

    private static String directoryPrefix(String path) {
        if (path == null || !path.startsWith("/") || path.contains("//") || path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0) {
            return null;
        }
        String prefix = path.endsWith("/") ? path : path + "/";
        return prefix.contains("/../") || prefix.contains("/./") ? null : prefix;
    }

    private static String storedDirectory(String path) {
        return path != null && path.endsWith("/") ? directoryPrefix(path) : null;
    }

    private static boolean isInScope(List<SearchScope> scopes, String ownerId, String path) {
        String directory = storedDirectory(path);
        return directory != null && scopes.stream().anyMatch(scope -> scope.contains(ownerId, directory));
    }

    private record SearchScope(String ownerId, String directory) {
        private boolean contains(String owner, String path) {
            return ownerId.equals(owner) && path.startsWith(directory);
        }
    }

    private record MountScope(String id, SearchScope scope) {}

    private static BooleanQuery getOtherOption(SearchDTO searchDTO) {
        BooleanQuery.Builder otherOptionBuilder = new BooleanQuery.Builder();
        // 文件类型
        if (CharSequenceUtil.isNotBlank(searchDTO.getType())) {
            otherOptionBuilder.add(new TermQuery(new Term("type", searchDTO.getType())), BooleanClause.Occur.MUST);
        }

        // 是否文件夹
        if (searchDTO.getIsFolder() != null) {
            otherOptionBuilder.add(IntPoint.newExactQuery("isFolder", searchDTO.getIsFolder() ? 1 : 0), BooleanClause.Occur.MUST);
        }

        // 更新时间范围查询
        if (searchDTO.getModifyStart() != null || searchDTO.getModifyEnd() != null) {
            long start = searchDTO.getModifyStart() != null ? searchDTO.getModifyStart() : Long.MIN_VALUE;
            long end = searchDTO.getModifyEnd() != null ? searchDTO.getModifyEnd() : Long.MAX_VALUE;
            otherOptionBuilder.add(NumericDocValuesField.newSlowRangeQuery("modified", start, end), BooleanClause.Occur.MUST);
        }

        // 文件大小范围查询
        if (searchDTO.getSizeMin() != null || searchDTO.getSizeMax() != null) {
            long minSize = searchDTO.getSizeMin() != null ? searchDTO.getSizeMin() : Long.MIN_VALUE;
            long maxSize = searchDTO.getSizeMax() != null ? searchDTO.getSizeMax() : Long.MAX_VALUE;
            otherOptionBuilder.add(NumericDocValuesField.newSlowRangeQuery("size", minSize, maxSize), BooleanClause.Occur.MUST);
        }
        return otherOptionBuilder.build();
    }

    private void addPersonalOptions(SearchDTO searchDTO, SearchScope scope, BooleanQuery.Builder builder) {
        boolean queryPath = !"/".equals(scope.directory());
        if (!queryPath && searchDTO.getTagId() != null) {
            TagDO tag = tagService.getTagInfo(searchDTO.getTagId());
            if (tag != null) {
                Query tagQuery = new TermQuery(new Term(FIELD_TAG_ID, searchDTO.getTagId()));
                builder.add(includeFolderContents(scope, tagQuery), BooleanClause.Occur.FILTER);
            }
        }

        if (searchDTO.getIsFavorite() != null && !queryPath) {
            Query favoriteQuery = IntPoint.newExactQuery(Constants.IS_FAVORITE, searchDTO.getIsFavorite() ? 1 : 0);
            builder.add(BooleanUtil.isTrue(searchDTO.getIsFavorite())
                    ? includeFolderContents(scope, favoriteQuery) : favoriteQuery, BooleanClause.Occur.FILTER);
        }
    }

    private Query includeFolderContents(SearchScope scope, Query condition) {
        Query folderQuery = new BooleanQuery.Builder()
                .add(luceneQueryService.getUserIdQuery(scope.ownerId()), BooleanClause.Occur.FILTER)
                .add(IntPoint.newExactQuery(Constants.IS_FOLDER, 1), BooleanClause.Occur.FILTER)
                .add(condition, BooleanClause.Occur.FILTER)
                .build();
        List<String> folderIds = luceneQueryService.find(folderQuery);
        if (folderIds.isEmpty()) {
            return condition;
        }
        BooleanQuery.Builder expanded = new BooleanQuery.Builder().add(condition, BooleanClause.Occur.SHOULD);
        for (FileBaseDTO folder : fileDAO.findAllFileBaseDTOByIdIn(folderIds)) {
            SearchScope folderScope = folderScope(folder);
            if (folderScope != null && scope.contains(folderScope.ownerId(), folderScope.directory())) {
                expanded.add(LuceneQueryService.getPathQueryBuilder(folderScope.directory()), BooleanClause.Occur.SHOULD);
            }
        }
        return expanded.build();
    }

}
