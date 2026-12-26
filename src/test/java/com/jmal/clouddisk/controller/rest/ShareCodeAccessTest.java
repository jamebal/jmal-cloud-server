package com.jmal.clouddisk.controller.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.IShareDAO;
import com.jmal.clouddisk.dao.IWebsiteSettingDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.ShareServiceImpl;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Page;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShareCodeAccessTest {
    private final IShareDAO dao = mock(IShareDAO.class);
    private final CommonUserService users = mock(CommonUserService.class);
    private final UserLoginHolder login = mock(UserLoginHolder.class);
    private final IFileDAO files = mock(IFileDAO.class);
    private final CommonFileService commonFiles = mock(CommonFileService.class);
    private final ShareServiceImpl service = new ShareServiceImpl(null, dao, files, commonFiles,
            mock(IWebsiteSettingDAO.class), users, null, login, null);
    private final ShareController controller = new ShareController(service, null, null, null, null, login);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private ShareDO share;

    @BeforeEach
    void setUp() {
        share = new ShareDO();
        share.setId("507f1f77bcf86cd799439011");
        share.setShortId("test-link");
        share.setFileId("file-id");
        share.setUserId("owner");
        share.setIsPrivacy(true);
        share.setExtractionCode("abcd");
        when(dao.findById(share.getId())).thenReturn(share);
        when(dao.findByShortId(share.getShortId())).thenReturn(share);
        when(dao.findByFileId(share.getFileId())).thenReturn(share);
        ConsumerDO owner = new ConsumerDO();
        owner.setUsername("owner");
        owner.setShowName("Owner");
        when(users.getUserInfoById("owner")).thenReturn(owner);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"other-user", ""})
    void nonOwnersCannotReadCodeViaEitherIdentifier(String caller) {
        when(login.getUserId()).thenReturn(caller);
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(),
                assertThrows(CommonException.class, () -> controller.getShare(share.getId())).getCode());
        assertThrows(CommonException.class, () -> controller.getShare(share.getShortId()));
        assertThrows(CommonException.class, () -> controller.getShareByFileId(share.getFileId()));
    }

    @Test
    void ownerCanStillRetrieveExtractionCode() throws Exception {
        when(login.getUserId()).thenReturn("owner");
        assertEquals("abcd", mapper.valueToTree(controller.getShare(share.getId())).at("/data/extractionCode").asText());
        assertSame(share, controller.getShareByFileId(share.getFileId()).getData());
    }

    @Test
    void publicSharerDtoDoesNotExposeCodeAndValidCodeExchangeStillWorks() throws Exception {
        String publicJson = mapper.writeValueAsString(controller.getSharer("test-link"));
        assertFalse(publicJson.contains("extractionCode"));
        assertFalse(publicJson.contains("abcd"));
        assertEquals(share.getId(), controller.getSharer("test-link").getData().getShareId());
        assertNull(controller.validShareCode(Map.of("shareId", share.getId(), "shareCode", "wrong")).getData());
        Object token = controller.validShareCode(Map.of("shareId", share.getId(), "shareCode", "abcd")).getData();
        assertNotNull(token);
        assertDoesNotThrow(() -> service.validShare(token.toString(), share.getId()));
    }

    @Test
    void equivalentLookupIdsShareABudgetAndTokensUseTheCanonicalId() {
        String alias = "507F1F77BCF86CD799439011";
        when(dao.findById(alias)).thenReturn(share);
        Object token = service.validShareCode(alias, "abcd").getData();
        assertNotNull(token);
        assertDoesNotThrow(() -> service.validShare(token.toString(), share.getId()));

        for (String id : List.of(alias, share.getId(), alias, share.getId(), alias)) {
            assertWrongCode(id, "wrong");
        }
        assertWrongCode(share.getId(), "abcd");
        assertWrongCode(alias, "abcd");
        assertDoesNotThrow(() -> service.validShare(token.toString(), share.getId()));
    }

    @Test
    void inheritedSharesShareAnAncestorBudgetAndKeepTheirOwnTokens() {
        ShareDO child = subShare("507f1f77bcf86cd799439012", share.getId(), "abcd");
        ShareDO sibling = subShare("507f1f77bcf86cd799439013", share.getId(), "abcd");
        ShareDO nested = subShare("507f1f77bcf86cd799439014", child.getId(), "abcd");

        Object token = service.validShareCode(nested.getId(), "abcd").getData();
        assertNotNull(token);
        assertDoesNotThrow(() -> service.validShare(token.toString(), nested.getId()));
        assertThrows(CommonException.class, () -> service.validShare(token.toString(), share.getId()));

        for (ShareDO target : List.of(share, child, sibling, nested, child)) {
            assertWrongCode(target.getId(), "wrong");
        }
        for (ShareDO target : List.of(share, child, sibling, nested)) {
            assertWrongCode(target.getId(), "abcd");
        }
    }

    @Test
    void childWithADifferentCodeOrMissingParentHasItsOwnBudget() {
        String missingParent = "507f1f77bcf86cd799439015";
        ShareDO differentCode = subShare("507f1f77bcf86cd799439016", share.getId(), "efgh");
        ShareDO missing = subShare("507f1f77bcf86cd799439017", missingParent, "abcd");
        for (int i = 0; i < 5; i++) {
            assertWrongCode(share.getId(), "wrong");
        }
        assertNotNull(service.validShareCode(differentCode.getId(), "efgh").getData());
        assertNotNull(service.validShareCode(missing.getId(), "abcd").getData());
        for (int i = 0; i < 5; i++) {
            assertWrongCode(missing.getId(), "wrong");
        }
        assertWrongCode(missing.getId(), "abcd");
        assertEquals(Constants.LINK_FAILED, service.validShareCode(missingParent, "abcd").getMessage());
    }

    private ShareDO subShare(String id, String parentId, String code) {
        ShareDO child = new ShareDO();
        child.setId(id);
        child.setFatherShareId(parentId);
        child.setIsPrivacy(true);
        child.setExtractionCode(code);
        when(dao.findById(id)).thenReturn(child);
        return child;
    }

    private void assertWrongCode(String id, String code) {
        var result = service.validShareCode(id, code);
        assertEquals(ExceptionType.WARNING.getCode(), result.getCode());
        assertEquals("提取码有误", result.getMessage());
        assertNull(result.getData());
    }

    @Test
    void ownerCanIssueTokenButAMountAloneDoesNotGrantIssuance() {
        FileDocument shared = new FileDocument();
        shared.setUserId("owner");
        shared.setShareId(share.getId());
        when(commonFiles.getById(share.getFileId())).thenReturn(shared);
        when(files.existsByUserIdAndMountFileId("other-user", share.getFileId())).thenReturn(true);

        when(login.getUserId()).thenReturn("other-user");
        var denied = controller.generateShareToken(share.getFileId());
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(), denied.getCode());
        assertNull(denied.getData());
        verifyNoInteractions(files);

        when(login.getUserId()).thenReturn("owner");
        Object token = controller.generateShareToken(share.getFileId()).getData();
        assertNotNull(token);
        assertDoesNotThrow(() -> service.validShare(token.toString(), share.getId()));
    }

    @Test
    void listIgnoresForgedOwnerAndScopesDaoQueryToCaller() {
        when(login.getUserId()).thenReturn("other-user");
        UploadApiParamDTO upload = new UploadApiParamDTO();
        upload.setUserId("owner");
        when(dao.findShareList(upload)).thenAnswer(invocation -> {
            assertEquals("other-user", upload.getUserId());
            return Page.empty();
        });
        controller.shareList(upload);
        verify(dao).findShareList(upload);
    }

    @Test
    void listWithoutCallerFailsBeforeQueryingDao() {
        assertThrows(CommonException.class, () -> controller.shareList(new UploadApiParamDTO()));
        verify(dao, never()).findShareList(any());
    }
}
