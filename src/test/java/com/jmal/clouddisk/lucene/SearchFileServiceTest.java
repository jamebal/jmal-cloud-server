package com.jmal.clouddisk.lucene;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.controller.rest.FileController;
import com.jmal.clouddisk.controller.rest.LuceneSearchController;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IFileQueryDAO;
import com.jmal.clouddisk.dao.ISearchHistoryDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.TagDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.FileIntroVO;
import com.jmal.clouddisk.model.file.dto.FileBaseDTO;
import com.jmal.clouddisk.model.query.SearchDTO;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.FileServiceImpl;
import com.jmal.clouddisk.service.impl.TagService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ShortSignedIdUtil;
import com.jmal.clouddisk.util.TimeUntils;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SearchFileServiceTest {
    @Test
    void bothSearchRoutesUseTheLoginInsteadOfBoundIdentityFields() throws Exception {
        try (var f = new Fixture()) {
            f.add("self", "u", "/", "self", false, false, false, "hit");
            f.add("unrelated", "other", "/", "unrelated", false, false, false, "hit");
            FileServiceImpl files = mock(FileServiceImpl.class, CALLS_REAL_METHODS);
            ReflectionTestUtils.setField(files, "searchFileService", f.service);
            var mvc = MockMvcBuilders.standaloneSetup(new LuceneSearchController(f.service),
                    new FileController(files, null, null, null, f.login, null, null, null))
                    .setCustomHandlerMapping(() -> {
                        var mapping = new RequestMappingHandlerMapping();
                        mapping.setPathPrefixes(Map.of("/api", controller -> true));
                        return mapping;
                    }).build();

            for (String route : List.of("/api/search/", "/api/search-file")) {
                mvc.perform(get(route).accept(MediaType.APPLICATION_JSON).param("keyword", "hit").param("includeFileName", "true")
                                .param("userId", "other").param("mountUserId", "other").param("searchUserId", "other")
                                .param("id", "client-selected-history-id"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1))
                        .andExpect(jsonPath("$.data[0].id").value("self"));
            }
            verify(f.history, timeout(2000).atLeastOnce()).save(argThat(row -> "u".equals(row.getUserId()) && row.getId() == null));
        }
    }

    @Test
    void anonymousSearchDoesNotResolveMountsOrReadFiles() throws Exception {
        try (var f = new Fixture()) {
            when(f.login.getUserId()).thenReturn(null);
            assertResults(f.service.searchFile(dto().searchMount(true).folder("not-mine").build()), 0);
            verifyNoInteractions(f.files, f.fileQueries, f.shares, f.history);
        }
    }

    @Test
    void missingOrForeignFolderWithoutGrantDoesNotFallBackToBroaderSearch() throws Exception {
        try (var f = new Fixture()) {
            f.metadata("foreign-folder", "other", "/", "private", true);
            f.add("self", "u", "/", "self", false, false, false, "hit");
            f.add("foreign", "other", "/private/", "foreign", false, false, false, "hit");
            assertResults(f.service.searchFile(dto().folder("foreign-folder").currentDirectory("/").searchMount(true).build()), 0);
            assertResults(f.service.searchFile(dto().folder("missing").build()), 0);
            assertResults(f.service.searchFile(dto().folder("foreign-folder").searchOverall(true).build()), 1, "self");
            verify(f.files, never()).findMountFileBaseDTOByUserId(eq("other"));
        }
    }

    @Test
    void publicMountsRespectOwnerAndDirectoryBoundaryAndAllowSelectionByFolder() throws Exception {
        try (var f = new Fixture()) {
            f.mount("root-id", "other", "/", "grant");
            f.metadata("child-folder", "other", "/grant/", "child", true);
            f.metadata("sibling-folder", "other", "/", "grant-sibling", true);
            f.metadata("alias", "u", "/", "local-alias", true);
            f.aliases.put("alias", "root-id");
            f.metadata("foreign-alias", "third", "/", "foreign-alias", true);
            f.aliases.put("foreign-alias", "root-id");
            f.add("self", "u", "/", "self", false, false, false, "hit");
            f.add("root-match", "other", "/grant/", "root-match", false, false, false, "hit");
            f.add("child-match", "other", "/grant/child/", "child-match", false, false, false, "hit");
            f.add("prefix-match", "other", "/grant-sibling/", "prefix-match", false, false, false, "hit");
            f.add("wrong-owner", "third", "/grant/", "wrong-owner", false, false, false, "hit");
            f.add("traversal", "other", "/grant/../unshared/", "traversal", false, false, false, "hit");
            when(f.users.getUserNameById("other")).thenReturn("other-name");

            assertResults(f.service.searchFile(dto().searchMount(true).build()), 3, "self", "root-match", "child-match");
            assertResults(f.service.searchFile(dto().isMount(true).build()), 2, "root-match", "child-match");
            assertResults(f.service.searchFile(dto().isMount(true).folder("alias").build()), 2, "root-match", "child-match");
            var selected = f.service.searchFile(dto().folder("child-folder").currentDirectory("/grant-sibling/").build());
            assertResults(selected, 1, "child-match");
            assertThat(selected.getProps()).containsEntry("fileUsername", "other-name");
            assertResults(f.service.searchFile(dto().folder("sibling-folder").build()), 0);
            assertResults(f.service.searchFile(dto().folder("foreign-alias").build()), 0);
        }
    }

    @Test
    void revokedExpiredAndPrivateMountsWithoutMatchingTokenAreNotSearchable() throws Exception {
        try (var f = new Fixture()) {
            ShareDO share = f.mount("root-id", "other", "/", "grant");
            f.add("child", "other", "/grant/", "child", false, false, false, "hit");
            var query = dto().isMount(true).build();
            share.setIsPrivacy(true);
            share.setExtractionCode("abcd");
            assertResults(f.service.searchFile(query), 0);
            when(f.request.getHeader(Constants.SHARE_TOKEN)).thenReturn(ShortSignedIdUtil.generateToken("different", "abcd"));
            assertResults(f.service.searchFile(query), 0);
            when(f.request.getHeader(Constants.SHARE_TOKEN)).thenReturn(ShortSignedIdUtil.generateToken(share.getId(), "abcd"));
            assertResults(f.service.searchFile(query), 1, "child");
            share.setExtractionCode("changed");
            assertResults(f.service.searchFile(query), 0);
            share.setIsPrivacy(false);
            share.setExpireDate(LocalDateTime.now(TimeUntils.ZONE_ID).minusMinutes(1));
            assertResults(f.service.searchFile(query), 0);
            share.setExpireDate(null);
            share.setUserId("a-different-owner");
            assertResults(f.service.searchFile(query), 0);
            when(f.shares.findByFileId("root-id")).thenReturn(null);
            assertResults(f.service.searchFile(query), 0);
        }
    }

    @Test
    void inheritedMountCannotOutliveOrEscapeItsParentShare() throws Exception {
        try (var f = new Fixture()) {
            ShareDO child = f.mount("child-id", "other", "/parent/", "child");
            ShareDO parent = new ShareDO();
            parent.setId("parentshare");
            parent.setFileId("parent-id");
            parent.setUserId("other");
            parent.setIsFolder(true);
            child.setFatherShareId(parent.getId());
            FileBaseDTO parentFolder = f.metadata("parent-id", "other", "/", "parent", true);
            when(f.shares.findById(parent.getId())).thenReturn(parent);
            f.add("item", "other", "/parent/child/", "item", false, false, false, "hit");
            var query = dto().isMount(true).build();
            assertResults(f.service.searchFile(query), 1, "item");
            parent.setIsPrivacy(true);
            parent.setExtractionCode("abcd");
            assertResults(f.service.searchFile(query), 0);
            child.setIsPrivacy(true);
            child.setExtractionCode("abcd");
            when(f.request.getHeader(Constants.SHARE_TOKEN)).thenReturn(ShortSignedIdUtil.generateToken(child.getId(), "abcd"));
            assertResults(f.service.searchFile(query), 1, "item");
            parentFolder.setName("moved");
            assertResults(f.service.searchFile(query), 0);
        }
    }

    @Test
    void staleHitsAreRemovedBeforeCountingAndPagingAcrossLuceneBatches() throws Exception {
        try (var f = new Fixture()) {
            f.mount("root-id", "other", "/", "grant");
            for (int i = 0; i < 260; i++) {
                f.add("stale" + i, "other", "/grant/", "stale", false, false, false, "hit");
                f.metadata.get("stale" + i).setPath("/grant-sibling/");
            }
            f.add("first", "other", "/grant/", "first", false, false, false, "hit");
            f.add("stale-owner", "other", "/grant/", "stale-owner", false, false, false, "hit");
            f.metadata.get("stale-owner").setUserId("third");
            f.add("deleted", "other", "/grant/", "deleted", false, false, false, "hit");
            f.metadata.remove("deleted");
            f.add("second", "other", "/grant/deep/", "second", false, false, false, "hit");
            var query = dto().isMount(true).build();
            query.setSortProp("size");
            query.setSortOrder("ascending");
            query.setPageSize(1);
            assertResults(f.service.searchFile(query), 2, "first");
            query.setPage(2);
            assertResults(f.service.searchFile(query), 2, "second");
            query.setPage(3);
            assertResults(f.service.searchFile(query), 2);
            verify(f.fileQueries, never()).findAllFileIntroVOByIdIn(argThat(ids -> ids.stream().anyMatch(id -> id.startsWith("stale"))));
        }
    }

    @Test
    void hydrationDoesNotReturnRowsThatChangedOwnerOrPath() throws Exception {
        try (var f = new Fixture()) {
            f.mount("root-id", "other", "/", "grant");
            f.add("moved", "other", "/grant/", "moved", false, false, false, "hit");
            f.add("transferred", "other", "/grant/", "transferred", false, false, false, "hit");
            f.add("still-here", "other", "/grant/", "still-here", false, false, false, "hit");
            when(f.fileQueries.findAllFileIntroVOByIdIn(anyList())).thenReturn(List.of(
                    intro(new FileBaseDTO("moved", "moved", "/grant-sibling/", "other", false)),
                    intro(new FileBaseDTO("transferred", "transferred", "/grant/", "third", false)),
                    intro(f.metadata.get("still-here")),
                    intro(new FileBaseDTO("not-a-hit", "not-a-hit", "/grant/", "other", false))));
            assertResults(f.service.searchFile(dto().isMount(true).build()), 3, "still-here");
        }
    }

    @Test
    void historyDeletionIsScopedToLoggedInUser() throws Exception {
        try (var f = new Fixture()) {
            f.service.deleteSearchHistory("record-id");
            verify(f.history).removeByIdAndUserId("record-id", "u");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"tag", "MyTag", "项目资料", "project files"})
    void expandsTaggedAndFavoriteFoldersOnlyAtRoot(String tagName) throws Exception {
        try (var f = new Fixture()) {
            var tag = new TagDO();
            tag.setName(tagName);
            when(f.tags.getTagInfo("tag-id")).thenReturn(tag);
            f.add("folder", "u", "/", "marked", true, true, true, "other");
            f.add("child", "u", "/marked/", "child", false, false, false, "hit");
            f.add("deep", "u", "/marked/nested/", "deep", false, false, false, "hit");
            f.add("direct", "u", "/", "direct", false, true, true, "hit");
            f.add("sibling", "u", "/marked-other/", "sibling", false, false, false, "hit");
            f.add("wrongKeyword", "u", "/marked/", "wrong", false, false, false, "other");
            f.add("foreignFolder", "other", "/", "foreign", true, true, true, "other");
            f.add("foreignChild", "other", "/marked/", "child", false, false, false, "hit");
            f.add("samePath", "u", "/foreign/", "child", false, false, false, "hit");
            for (String root : new String[]{null, "", "/"}) {
                assertResults(f.service.searchFile(dto().currentDirectory(root).tagId("tag-id").build()), 3, "child", "deep", "direct");
                assertResults(f.service.searchFile(dto().currentDirectory(root).isFavorite(true).build()), 3, "child", "deep", "direct");
            }
            assertResults(f.service.searchFile(dto().currentDirectory("/marked").tagId("tag-id").isFavorite(true).build()),
                    2, "child", "deep");
            assertResults(f.service.searchFile(dto().isFavorite(false).build()), 4, "child", "deep", "sibling", "samePath");
            assertResults(f.service.searchFile(dto().tagId("tag-id").isFavorite(true).isFolder(true).build()), 0);
        }
    }

    private static SearchDTO.SearchDTOBuilder dto() {
        return SearchDTO.builder().keyword("hit").includeFileName(true);
    }

    private static void assertResults(ResponseResult<List<FileIntroVO>> result, long count, String... ids) {
        assertThat(result.getCount().longValue()).isEqualTo(count);
        assertThat(result.getData()).extracting(FileIntroVO::getId).containsExactlyInAnyOrder(ids);
    }

    private static FileIntroVO intro(FileBaseDTO file) {
        var vo = new FileIntroVO();
        vo.setId(file.getId());
        vo.setUserId(file.getUserId());
        vo.setPath(file.getPath());
        vo.setName(file.getName());
        return vo;
    }

    private static class Fixture implements AutoCloseable {
        final ByteBuffersDirectory directory = new ByteBuffersDirectory();
        final StandardAnalyzer analyzer = new StandardAnalyzer();
        final IndexWriter writer = new IndexWriter(directory, new IndexWriterConfig(analyzer));
        final SearcherManager searchers = new SearcherManager(writer, null);
        final UserLoginHolder login = mock(UserLoginHolder.class);
        final TagService tags = mock(TagService.class);
        final ISearchHistoryDAO history = mock(ISearchHistoryDAO.class);
        final IFileDAO files = mock(IFileDAO.class);
        final IFileQueryDAO fileQueries = mock(IFileQueryDAO.class);
        final CommonUserService users = mock(CommonUserService.class);
        final IShareDAO shares = mock(IShareDAO.class);
        final HttpServletRequest request = mock(HttpServletRequest.class);
        final SearchFileService service = new SearchFileService(new LuceneQueryService(searchers, analyzer, new FileProperties()),
                login, tags, history, files, fileQueries, users, shares, request);
        final Map<String, FileBaseDTO> metadata = new HashMap<>();
        final Map<String, String> aliases = new HashMap<>();
        private long order;

        Fixture() throws IOException {
            when(login.getUserId()).thenReturn("u");
            when(files.findAllFileBaseDTOByIdIn(anyList())).thenAnswer(invocation -> rows(invocation.getArgument(0)));
            when(files.findFileBaseDTOById(anyString())).thenAnswer(invocation -> metadata.get(invocation.getArgument(0)));
            when(fileQueries.findAllFileIntroVOByIdIn(anyList())).thenAnswer(invocation -> rows(invocation.getArgument(0)).stream()
                    .map(SearchFileServiceTest::intro).toList());
            when(fileQueries.findBaseFileDocumentById(anyString(), eq(true))).thenAnswer(invocation -> {
                String id = invocation.getArgument(0);
                FileBaseDTO row = metadata.get(id);
                if (row == null) {
                    return null;
                }
                FileDocument document = new FileDocument();
                document.setId(id);
                document.setName(row.getName());
                document.setPath(row.getPath());
                document.setUserId(row.getUserId());
                document.setIsFolder(row.getIsFolder());
                document.setMountFileId(aliases.get(id));
                return document;
            });
        }

        List<FileBaseDTO> rows(List<String> ids) {
            return ids.stream().map(metadata::get).filter(Objects::nonNull).toList();
        }

        FileBaseDTO metadata(String id, String userId, String path, String name, boolean folder) {
            FileBaseDTO row = new FileBaseDTO(id, name, path, userId, folder);
            metadata.put(id, row);
            return row;
        }

        ShareDO mount(String id, String owner, String path, String name) {
            when(files.findMountFileBaseDTOByUserId("u")).thenReturn(List.of(metadata(id, owner, path, name, true)));
            ShareDO share = new ShareDO();
            share.setId("mountshare");
            share.setFileId(id);
            share.setUserId(owner);
            share.setIsFolder(true);
            when(shares.findByFileId(id)).thenReturn(share);
            return share;
        }

        void add(String id, String userId, String path, String name, boolean folder, boolean tagged, boolean favorite,
                 String keyword) throws IOException {
            metadata(id, userId, path, name, folder);
            var document = new Document();
            document.add(new StringField("id", id, Field.Store.YES));
            document.add(new StringField("userId", userId, Field.Store.NO));
            document.add(new StringField("path", path, Field.Store.NO));
            document.add(new TextField(LuceneService.FIELD_FILENAME_FUZZY, keyword, Field.Store.NO));
            document.add(new IntPoint("isFolder", folder ? 1 : 0));
            document.add(new IntPoint("isFavorite", favorite ? 1 : 0));
            document.add(new NumericDocValuesField("is_folder_sort", folder ? 1 : 0));
            document.add(new NumericDocValuesField("size", order++));
            if (tagged) {
                document.add(new StringField(LuceneService.FIELD_TAG_ID, "tag-id", Field.Store.NO));
            }
            writer.addDocument(document);
        }

        @Override
        public void close() throws IOException {
            searchers.close();
            writer.close();
            analyzer.close();
            directory.close();
        }
    }
}
