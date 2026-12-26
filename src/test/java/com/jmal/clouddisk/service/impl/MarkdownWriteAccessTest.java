package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.IArticleDAO;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.lucene.LuceneService;
import com.jmal.clouddisk.model.ArticleParamDTO;
import com.jmal.clouddisk.model.UploadImageDTO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.dto.FileBaseDTO;
import com.jmal.clouddisk.model.rbac.UserLoginContext;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.util.ResponseResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MarkdownWriteAccessTest {
    private static final String NOTE = "note.md";
    private static final String NOTE_ID = "note-id";
    private static final String NOTES = "/notes/";
    private static final byte[] WEBP = Base64.getDecoder().decode(
            "UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoDAAIAAgA0JaACdLoB+AADsAD+8MQL/yC5YXXI1/8gP+QH/ID/+PIAAAA=");

    @Mock private IArticleDAO articles;
    @Mock private IFileDAO files;
    @Mock private CommonFileService common;
    @Mock private CommonUserFileService storage;
    @Mock private TagService tags;
    @Mock private LuceneService index;
    @Spy private FileProperties properties = new FileProperties();
    @Spy private UserLoginHolder login = new UserLoginHolder();
    @InjectMocks private MarkdownServiceImpl service;
    @TempDir Path root;

    @BeforeEach
    void setUp() {
        properties.setRootDir(root.toString());
        var user = new UserLoginContext();
        user.setUsername("alice");
        user.setUserId("alice-id");
        lenient().doReturn(user).when(login).getCurrentUser();
        lenient().when(common.getUserDirectory(NOTES)).thenReturn(NOTES);
    }

    @Test
    void ownerEditsTheirNoteUsingTheSessionIdentity() throws Exception {
        Path own = writeNote("alice");
        Path other = writeNote("bob");
        when(articles.findByFileId(eq(NOTE_ID), any(String[].class))).thenReturn(note("alice-id"));
        when(tags.getTagIdsByNames(any(String[].class))).thenReturn(new String[0]);

        assertEquals(0, service.editMarkdown(edit(NOTE_ID, NOTES)).getCode());

        assertEquals("updated", Files.readString(own));
        assertEquals("original", Files.readString(other));
        var saved = ArgumentCaptor.forClass(FileDocument.class);
        verify(articles).upsert(any(ArticleParamDTO.class), eq(true), saved.capture());
        assertEquals(NOTE_ID, saved.getValue().getId());
        assertEquals("alice-id", saved.getValue().getUserId());
    }

    @Test
    void cannotEditAnotherUsersNoteWithTheirDtoIdentity() throws Exception {
        Path other = writeNote("bob");
        lenient().when(articles.findByFileId(eq(NOTE_ID), any(String[].class))).thenReturn(note("bob-id"));

        assertRejected(() -> service.editMarkdown(edit(NOTE_ID, NOTES)));

        assertEquals("original", Files.readString(other));
        assertFalse(Files.exists(root.resolve("alice/notes/" + NOTE)));
    }

    @Test
    void cannotEditOutsideTheUserDirectory() throws Exception {
        Path other = writeNote("bob");
        Files.createDirectory(root.resolve("alice"));

        assertRejected(() -> service.editMarkdown(edit(null, "../bob/notes/")));

        assertEquals("original", Files.readString(other));
        assertFalse(Files.exists(root.resolve("alice/notes/" + NOTE)));
    }

    @Test
    void cannotEditThroughAFileSymlinkOutsideTheUserDirectory() throws Exception {
        Path other = writeNote("bob");
        Path linkedNote = root.resolve("alice/notes/" + NOTE);
        Files.createDirectories(linkedNote.getParent());
        Files.createSymbolicLink(linkedNote, other);
        lenient().when(articles.findByFileId(eq(NOTE_ID), any(String[].class))).thenReturn(note("alice-id"));

        assertRejected(() -> service.editMarkdown(edit(NOTE_ID, NOTES)));

        assertEquals("original", Files.readString(other));
        assertTrue(Files.isSymbolicLink(linkedNote));
    }

    @Test
    void ownerUploadsAnImageBesideTheirNoteUsingTheSessionIdentity() throws Exception {
        Path directory = writeNote("alice").getParent();
        when(common.getById(NOTE_ID)).thenReturn(note("alice-id"));
        when(storage.createFileWithConversion(anyString(), eq("alice"), any(Path.class), any(InputStream.class)))
                .thenAnswer(call -> {
                    Path target = Path.of(root.toString(), call.getArgument(1, String.class),
                            call.getArgument(2, Path.class).toString(), call.getArgument(0, String.class));
                    Files.copy(call.getArgument(3, InputStream.class), target);
                    return target.toFile();
                });
        when(storage.createFile(eq("alice"), any(File.class), eq("alice-id"), eq(true))).thenReturn("image-id");

        assertEquals(0, service.uploadMarkdownImage(image()).getCode());

        var saved = ArgumentCaptor.forClass(File.class);
        verify(storage).createFile(eq("alice"), saved.capture(), eq("alice-id"), eq(true));
        assertEquals(directory.toRealPath(), saved.getValue().toPath().getParent().toRealPath());
        assertArrayEquals(WEBP, Files.readAllBytes(saved.getValue().toPath()));
        assertFalse(Files.exists(root.resolve("bob")));
    }

    @Test
    void cannotUploadBesideAnotherUsersNoteWithTheirDtoIdentity() throws Exception {
        Path other = writeNote("bob");
        lenient().when(common.getById(NOTE_ID)).thenReturn(note("bob-id"));

        assertRejected(() -> service.uploadMarkdownImage(image()));

        assertEquals("original", Files.readString(other));
        try (var entries = Files.list(other.getParent())) {
            assertEquals(1, entries.count());
        }
        assertFalse(Files.exists(root.resolve("alice")));
    }

    @Test
    void cannotUploadThroughADirectorySymlinkOutsideTheUserDirectory() throws Exception {
        Path other = writeNote("bob");
        Files.createDirectory(root.resolve("alice"));
        Files.createSymbolicLink(root.resolve("alice/notes"), other.getParent());
        lenient().when(common.getById(NOTE_ID)).thenReturn(note("alice-id"));

        assertRejected(() -> service.uploadMarkdownImage(image()));

        try (var entries = Files.list(other.getParent())) {
            assertEquals(1, entries.count());
        }
    }

    @Test
    void dtoIdentityDoesNotAuthorizeWritesWithoutALogin() {
        doReturn(new UserLoginContext()).when(login).getCurrentUser();
        UploadImageDTO upload = image();
        upload.setFileId(null);

        assertRejected(() -> service.editMarkdown(edit(null, NOTES)));
        assertRejected(() -> service.uploadMarkdownImage(upload));
        assertFalse(Files.exists(root.resolve("bob")));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"bob", "../outside"})
    void deletesOwnedDraftUsingOnlyTheSessionUsername(String suppliedUsername) {
        when(articles.findByFileId(NOTE_ID, Constants.CONTENT_TEXT, Constants.CONTENT_DRAFT, Constants.CONTENT_HTML))
                .thenReturn(note("alice-id"));

        assertEquals(0, service.deleteDraft(NOTE_ID, suppliedUsername).getCode());

        verify(articles).deleteDraft(NOTE_ID, "alice");
    }

    @ParameterizedTest
    @ValueSource(strings = {"foreign", "missing", "mount", "folder"})
    void rejectsUnauthorizedDraftDeletionAndWholeSortBatch(String entry) {
        FileDocument inaccessible = switch (entry) {
            case "foreign" -> note("bob-id");
            case "mount" -> {
                FileDocument document = note("alice-id");
                document.setMountFileId("mount-id");
                yield document;
            }
            case "folder" -> {
                FileDocument document = note("alice-id");
                document.setIsFolder(true);
                yield document;
            }
            default -> null;
        };
        when(articles.findByFileId(eq(NOTE_ID), any(String[].class))).thenReturn(note("alice-id"));
        when(articles.findByFileId(eq(entry), any(String[].class))).thenReturn(inaccessible);

        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(),
                assertThrows(CommonException.class, () -> service.deleteDraft(entry, "bob")).getCode());
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(),
                assertThrows(CommonException.class, () -> service.sortMarkdown(List.of(NOTE_ID, entry))).getCode());
        verify(articles, never()).deleteDraft(any(), any());
        verify(articles, never()).updatePageSort(any());
    }

    @Test
    void preservesLockedDraft() {
        FileDocument document = note("alice-id");
        when(articles.findByFileId(eq(NOTE_ID), any(String[].class))).thenReturn(document);
        FileBaseDTO lock = new FileBaseDTO(document);
        CommonFileService.lockFile(lock);
        try {
            assertEquals(ExceptionType.LOCKED_RESOURCES.getCode(),
                    assertThrows(CommonException.class, () -> service.deleteDraft(NOTE_ID, "alice")).getCode());
            verify(articles, never()).deleteDraft(any(), any());
        } finally {
            CommonFileService.unLockFile(lock);
        }
    }

    @Test
    void rejectsDraftDeletionAndSortingWithoutALogin() {
        doReturn(new UserLoginContext()).when(login).getCurrentUser();

        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(),
                assertThrows(CommonException.class, () -> service.deleteDraft(NOTE_ID, "alice")).getCode());
        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(),
                assertThrows(CommonException.class, () -> service.sortMarkdown(List.of(NOTE_ID))).getCode());
        verifyNoInteractions(articles);
    }

    @Test
    void sortsAllOwnedDocumentsInRequestOrder() {
        FileDocument second = note("alice-id");
        second.setId("second");
        when(articles.findByFileId(eq("second"), any(String[].class))).thenReturn(second);
        when(articles.findByFileId(eq(NOTE_ID), any(String[].class))).thenReturn(note("alice-id"));
        assertEquals(0, service.sortMarkdown(List.of("second", NOTE_ID)).getCode());

        var calls = inOrder(articles);
        calls.verify(articles).findByFileId("second", Constants.CONTENT_TEXT, Constants.CONTENT_DRAFT, Constants.CONTENT_HTML);
        calls.verify(articles).findByFileId(NOTE_ID, Constants.CONTENT_TEXT, Constants.CONTENT_DRAFT, Constants.CONTENT_HTML);
        verify(articles).updatePageSort(argThat(documents -> documents.stream().map(FileDocument::getId).toList()
                .equals(List.of("second", NOTE_ID)) && documents.stream().map(FileDocument::getPageSort).toList()
                .equals(List.of(0, 1))));
    }

    @Test
    void sortsRepeatedIdsAndAliasesOnceInFirstOccurrenceOrder() {
        FileDocument second = note("alice-id");
        second.setId("second");
        when(articles.findByFileId(eq("second"), any(String[].class))).thenReturn(second);
        when(articles.findByFileId(eq(NOTE_ID), any(String[].class))).thenReturn(note("alice-id"));
        when(articles.findByFileId(eq("alias"), any(String[].class))).thenReturn(second);

        assertEquals(0, service.sortMarkdown(List.of("second", NOTE_ID, "alias", "second", NOTE_ID)).getCode());

        verify(articles, times(1)).findByFileId(eq("second"), any(String[].class));
        verify(articles, times(1)).findByFileId(eq(NOTE_ID), any(String[].class));
        verify(articles).updatePageSort(argThat(documents -> documents.stream().map(FileDocument::getId).toList()
                .equals(List.of("second", NOTE_ID)) && documents.stream().map(FileDocument::getPageSort).toList()
                .equals(List.of(0, 1))));
    }

    @ParameterizedTest
    @NullAndEmptySource
    void rejectsTheEntireSortWhenAnIdIsNullOrEmpty(String invalidId) {
        when(articles.findByFileId(eq(NOTE_ID), any(String[].class))).thenReturn(note("alice-id"));

        assertEquals(ExceptionType.PERMISSION_DENIED.getCode(),
                assertThrows(CommonException.class, () -> service.sortMarkdown(Arrays.asList(NOTE_ID, invalidId))).getCode());

        verify(articles).findByFileId(eq(NOTE_ID), any(String[].class));
        verifyNoMoreInteractions(articles);
    }

    @Test
    void treatsAnEmptySortAsANoOp() {
        assertEquals(0, service.sortMarkdown(List.of()).getCode());
        assertEquals(0, service.sortMarkdown(null).getCode());
        verifyNoInteractions(articles);
    }

    private void assertRejected(Supplier<ResponseResult<Object>> action) {
        try {
            Integer code = action.get().getCode();
            assertNotNull(code);
            assertNotEquals(0, code);
        } catch (CommonException error) {
            assertNotEquals(0, error.getCode());
        }
        verify(articles, never()).upsert(any(), anyBoolean(), any());
        verify(articles, never()).newArticle(any());
        verifyNoInteractions(storage, index, tags);
    }

    private Path writeNote(String username) throws IOException {
        Path path = root.resolve(username).resolve("notes").resolve(NOTE);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, "original");
    }

    private static FileDocument note(String owner) {
        var note = new FileDocument();
        note.setId(NOTE_ID);
        note.setUserId(owner);
        note.setName(NOTE);
        note.setPath(NOTES);
        note.setSuffix("md");
        note.setIsFolder(false);
        return note;
    }

    private static ArticleParamDTO edit(String id, String directory) {
        var dto = new ArticleParamDTO();
        dto.setUsername("bob");
        dto.setUserId("bob-id");
        dto.setFilename(NOTE);
        dto.setFileId(id);
        dto.setCurrentDirectory(directory);
        dto.setContentText("updated");
        dto.setCategoryIds(new String[0]);
        dto.setTagNames(new String[0]);
        return dto;
    }

    private static UploadImageDTO image() {
        var dto = new UploadImageDTO();
        dto.setUsername("bob");
        dto.setUserId("bob-id");
        dto.setFileId(NOTE_ID);
        dto.setFiles(new MultipartFile[]{new MockMultipartFile("files", "image.webp", "image/webp", WEBP)});
        return dto;
    }
}
