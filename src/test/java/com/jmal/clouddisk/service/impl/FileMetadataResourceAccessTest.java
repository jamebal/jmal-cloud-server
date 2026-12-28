package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.controller.rest.TagController;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IFileQueryDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.dao.ITagDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.lucene.LuceneService;
import com.jmal.clouddisk.model.EditTagDTO;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.TagDTO;
import com.jmal.clouddisk.model.TagDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.rbac.UserLoginContext;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.ResponseResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class FileMetadataResourceAccessTest {

    private static final String ALICE_ID = "alice-id";
    private static final String BOB_ID = "bob-id";
    private static final String ALICE_FILE = "alice-file";
    private static final String BOB_FILE = "bob-file";
    private static final String ALICE_TAG = "alice-tag";
    private static final String BOB_TAG = "bob-tag";
    private static final String ALICE_SHARE = "alice-share";
    private static final String BOB_SHARE = "bob-share";
    private static final String COLOR = "#123456";

    @Mock private IFileDAO files;
    @Mock private IFileQueryDAO fileQuery;
    @Mock private ITagDAO tags;
    @Mock private IShareDAO shares;
    @Mock private CommonUserService users;
    @Mock private LuceneService index;
    @Mock private MessageService messages;
    @Mock private WebOssService oss;
    @Spy private UserLoginHolder login = new UserLoginHolder();
    @InjectMocks private FileService fileLookup;
    @InjectMocks private CommonFileService commonFiles;
    @InjectMocks private TagService tagService;
    @InjectMocks private FileServiceImpl fileService;
    @InjectMocks private ShareServiceImpl shareService;
    @InjectMocks private TagController tagController;

    @BeforeEach
    void setUp() {
        var actor = new UserLoginContext();
        actor.setUserId(ALICE_ID);
        actor.setUsername("alice");
        lenient().doReturn(actor).when(login).getCurrentUser();
        ReflectionTestUtils.setField(commonFiles, "fileService", fileLookup);
        ReflectionTestUtils.setField(fileService, "commonFileService", commonFiles);
        ReflectionTestUtils.setField(fileService, "tagService", tagService);
        ReflectionTestUtils.setField(shareService, "commonFileService", commonFiles);
        ReflectionTestUtils.setField(shareService, "fileService", fileService);
        ReflectionTestUtils.setField(tagController, "tagService", tagService);
    }

    @Test
    void ownerCanFavoriteAFile() {
        file(ALICE_FILE, ALICE_ID);

        assertEquals(0, fileService.favorite(List.of(ALICE_FILE)).getCode());

        verify(files).setIsFavoriteByIdIn(List.of(ALICE_FILE), true);
    }

    @Test
    void favoriteRejectsAForeignFileEvenWhenItIsSharedForReading() {
        FileDocument foreign = file(BOB_FILE, BOB_ID);
        foreign.setIsShare(true);
        foreign.setShareId(BOB_SHARE);
        share(BOB_SHARE, BOB_FILE, BOB_ID).setIsPrivacy(false);

        assertDenied(() -> fileService.favorite(List.of(BOB_FILE)));

        verify(files, never()).setIsFavoriteByIdIn(anyList(), anyBoolean());
        verifyNoInteractions(oss, index, messages);
    }

    @Test
    void favoritePreflightsTheBatchBeforeChangingAnOwnedOssEntry() {
        String bucketPath = "/alice/metadata-access-fixture";
        String ownedOssFile = bucketPath.substring(1) + "/notes.txt";
        file(ownedOssFile, ALICE_ID);
        file(BOB_FILE, BOB_ID);
        lenient().when(users.getUserIdByUserName("alice")).thenReturn(ALICE_ID);
        lenient().when(users.getUserNameById(ALICE_ID)).thenReturn("alice");
        CaffeineUtil.setOssDiameterPrefixCache(bucketPath, new BucketInfo());
        try {
            assertDenied(() -> fileService.favorite(List.of(ownedOssFile, BOB_FILE)));

            verify(files, never()).setIsFavoriteByIdIn(anyList(), anyBoolean());
            verify(files, never()).save(any());
            verify(files, never()).saveAll(anyList());
            verifyNoInteractions(oss, index, messages);
        } finally {
            CaffeineUtil.removeOssDiameterPrefixCache(bucketPath);
        }
    }

    @Test
    void ownerCanApplyAnOwnedTagAndNewTagsUseTheSessionOwner() {
        file(ALICE_FILE, ALICE_ID);
        TagDO owned = tag(ALICE_TAG, ALICE_ID, "personal");
        TagDTO requestForExistingTag = owned.toTagDTO();
        requestForExistingTag.setUserId(BOB_ID);

        var result = fileService.setTag(editTags(List.of(ALICE_FILE),
                List.of(requestForExistingTag, newTagWithClaimedOwner()), List.of()));

        assertEquals(0, result.getCode());
        verify(tags, atLeastOnce()).save(argThat(tag -> "new tag".equals(tag.getName())
                && ALICE_ID.equals(tag.getUserId())));
        verify(tags, never()).save(argThat(tag -> BOB_ID.equals(tag.getUserId())));
        verify(files).setTagsByIdIn(eq(List.of(ALICE_FILE)), argThat(applied ->
                applied.size() == 2 && applied.stream().anyMatch(tag -> ALICE_TAG.equals(tag.getTagId()))
                        && applied.stream().anyMatch(tag -> "new tag".equals(tag.getName()))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void setTagPreflightsAllFilesBeforeCreatingATag(boolean mixedFiles) {
        file(ALICE_FILE, ALICE_ID);
        file(BOB_FILE, BOB_ID);
        List<String> fileIds = mixedFiles ? List.of(ALICE_FILE, BOB_FILE) : List.of(BOB_FILE);

        assertDenied(() -> fileService.setTag(editTags(fileIds, List.of(newTagWithClaimedOwner()), List.of())));

        verifyNoTagChanges();
    }

    @Test
    void setTagPreflightsAssignedTagIdsAndIgnoresTheirClaimedOwner() {
        file(ALICE_FILE, ALICE_ID);
        TagDTO foreign = tag(BOB_TAG, BOB_ID, "private tag").toTagDTO();
        foreign.setUserId(ALICE_ID);

        assertDenied(() -> fileService.setTag(editTags(List.of(ALICE_FILE),
                List.of(newTagWithClaimedOwner(), foreign), List.of())));

        verifyNoTagChanges();
    }

    @Test
    void setTagPreflightsRemovedTagIdsBeforeApplyingOrRemovingAnyTags() {
        file(ALICE_FILE, ALICE_ID);
        tag(ALICE_TAG, ALICE_ID, "personal");
        tag(BOB_TAG, BOB_ID, "private tag");

        assertDenied(() -> fileService.setTag(editTags(List.of(ALICE_FILE),
                List.of(newTagWithClaimedOwner()), List.of(ALICE_TAG, BOB_TAG))));

        verifyNoTagChanges();
    }

    @Test
    void ownerCanUpdateATag() {
        file(ALICE_FILE, ALICE_ID);
        tag(ALICE_TAG, ALICE_ID, "personal");
        when(files.getFileIdListByTagId(ALICE_TAG)).thenReturn(List.of(ALICE_FILE));

        assertEquals(0, fileService.setTag(ALICE_TAG, "renamed", COLOR).getCode());

        verify(tags, atLeastOnce()).save(argThat(tag -> ALICE_TAG.equals(tag.getId())
                && ALICE_ID.equals(tag.getUserId()) && "renamed".equals(tag.getName()) && COLOR.equals(tag.getColor())));
        verify(files).updateTagInfoInFiles(ALICE_TAG, "renamed", COLOR);
    }

    @Test
    void updateTagRejectsAForeignTagWithoutWriting() {
        tag(BOB_TAG, BOB_ID, "private tag");

        assertDenied(() -> fileService.setTag(BOB_TAG, "renamed", COLOR));

        verifyNoTagChanges();
    }

    @Test
    void ownerCanDeleteATag() {
        tag(ALICE_TAG, ALICE_ID, "personal");

        assertEquals(0, fileService.deleteTag(ALICE_TAG).getCode());

        verify(tags).removeByIdIn(List.of(ALICE_TAG));
        verify(files).removeTagsByTagIdIn(List.of(ALICE_TAG));
    }

    @Test
    void deleteTagRejectsAForeignTagWithoutWriting() {
        tag(BOB_TAG, BOB_ID, "private tag");

        assertDenied(() -> fileService.deleteTag(BOB_TAG));

        verifyNoTagChanges();
    }

    @Test
    void updateAndDeletePreflightAnOwnedTagsLinkedFilesBeforeWriting() {
        file(ALICE_FILE, ALICE_ID);
        file(BOB_FILE, BOB_ID);
        tag(ALICE_TAG, ALICE_ID, "personal");
        when(files.getFileIdListByTagId(ALICE_TAG)).thenReturn(List.of(ALICE_FILE, BOB_FILE));

        assertAll(
                () -> assertDenied(() -> fileService.setTag(ALICE_TAG, "renamed", COLOR)),
                () -> assertDenied(() -> fileService.deleteTag(ALICE_TAG)),
                this::verifyNoTagChanges);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {ALICE_ID, BOB_ID})
    void tagListUsesTheCurrentUserEvenWhenTheRequestSuppliesAnId(String requestedUser) throws Exception {
        TagDO owned = tag(ALICE_TAG, ALICE_ID, "personal");
        TagDO foreign = tag(BOB_TAG, BOB_ID, "private tag");
        when(tags.findTags(ALICE_ID)).thenReturn(List.of(owned));
        lenient().when(tags.findTags(BOB_ID)).thenReturn(List.of(foreign));
        var request = get("/tag/list");
        if (requestedUser != null) {
            request.param("userId", requestedUser);
        }

        MockMvcBuilders.standaloneSetup(tagController).build().perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(ALICE_TAG));

        verify(tags, never()).findTags(BOB_ID);
        verify(tags, never()).findTags(isNull());
    }

    @Test
    void tagListRejectsAClaimedUserIdWithoutALoggedInUser() {
        doReturn(new UserLoginContext()).when(login).getCurrentUser();

        var error = assertThrows(CommonException.class, () -> tagController.list(ALICE_ID));

        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), error.getCode());
        verifyNoInteractions(tags);
    }

    @Test
    void ownerCanCancelAShareAndRemoveItsFileShareProperties() {
        FileDocument owned = file(ALICE_FILE, ALICE_ID);
        ShareDO share = share(ALICE_SHARE, ALICE_FILE, ALICE_ID);
        when(shares.findAllAndRemove(List.of(ALICE_SHARE))).thenReturn(List.of(share));

        assertEquals(0, shareService.cancelShare(new String[]{ALICE_SHARE}).getCode());

        verify(shares).findAllAndRemove(List.of(ALICE_SHARE));
        verify(files).unsetShareProps(owned, false);
        verify(files).removeByMountFileIdIn(List.of(ALICE_FILE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelSharePreflightsAllIdsBeforeRemovingAnyShare(boolean mixedShares) {
        file(ALICE_FILE, ALICE_ID);
        file(BOB_FILE, BOB_ID);
        share(ALICE_SHARE, ALICE_FILE, ALICE_ID);
        share(BOB_SHARE, BOB_FILE, BOB_ID);
        String[] ids = mixedShares ? new String[]{ALICE_SHARE, BOB_SHARE} : new String[]{BOB_SHARE};

        assertDenied(() -> shareService.cancelShare(ids));

        verifyNoShareChanges();
    }

    @Test
    void cancelShareRejectsAnOwnedShareIfItsFileNowHasAnotherOwner() {
        file(BOB_FILE, BOB_ID);
        share(ALICE_SHARE, BOB_FILE, ALICE_ID);

        assertDenied(() -> shareService.cancelShare(new String[]{ALICE_SHARE}));

        verifyNoShareChanges();
    }

    private void verifyNoShareChanges() {
        verify(shares, never()).findAllAndRemove(anyList());
        verify(shares, never()).removeByFatherShareId(anyString());
        verify(shares, never()).removeByFileIdIn(anyList());
        verify(files, never()).unsetShareProps(any(), anyBoolean());
        verify(files, never()).unsetSubShareByFileId(anyString());
        verify(files, never()).updateShareFirst(anyString(), nullable(String.class), any(), anyBoolean());
        verify(files, never()).removeByMountFileIdIn(anyList());
        verifyNoInteractions(oss, index, messages);
    }

    private FileDocument file(String id, String owner) {
        var file = new FileDocument();
        file.setId(id);
        file.setUserId(owner);
        file.setName("notes.txt");
        file.setPath("/");
        file.setIsFolder(false);
        lenient().when(fileQuery.findBaseFileDocumentById(eq(id), anyBoolean())).thenReturn(file);
        return file;
    }

    private TagDO tag(String id, String owner, String name) {
        var tag = new TagDO();
        tag.setId(id);
        tag.setUserId(owner);
        tag.setName(name);
        lenient().when(tags.findById(id)).thenReturn(tag);
        return tag;
    }

    private ShareDO share(String id, String fileId, String owner) {
        var share = new ShareDO();
        share.setId(id);
        share.setFileId(fileId);
        share.setUserId(owner);
        lenient().when(shares.findById(id)).thenReturn(share);
        return share;
    }

    private static TagDTO newTagWithClaimedOwner() {
        var tag = new TagDTO();
        tag.setName("new tag");
        tag.setUserId(BOB_ID);
        return tag;
    }

    private static EditTagDTO editTags(List<String> files, List<TagDTO> tags, List<String> removedTags) {
        var request = new EditTagDTO();
        request.setFileIds(files);
        request.setTagList(tags);
        request.setRemoveTagIds(removedTags);
        return request;
    }

    private void verifyNoTagChanges() {
        verify(tags, never()).save(any());
        verify(tags, never()).removeByIdIn(anyList());
        verify(files, never()).setTagsByIdIn(anyList(), anyList());
        verify(files, never()).removeTagsByTagIdIn(anyList());
        verify(files, never()).updateTagInfoInFiles(anyString(), any(), any());
        verifyNoInteractions(index, messages);
    }

    private static void assertDenied(Supplier<ResponseResult<Object>> action) {
        Integer code;
        try {
            code = action.get().getCode();
        } catch (CommonException exception) {
            code = exception.getCode();
        }
        assertTrue(code != null && (code == ExceptionType.PERMISSION_DENIED.getCode()
                || code == ExceptionType.FILE_NOT_FIND.getCode()), "Unexpected denial code: " + code);
    }
}
