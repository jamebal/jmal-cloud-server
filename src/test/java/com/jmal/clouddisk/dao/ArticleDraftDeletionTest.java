package com.jmal.clouddisk.dao;

import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.dao.impl.jpa.ArticleDAOJpaImpl;
import com.jmal.clouddisk.dao.impl.jpa.FilePersistenceService;
import com.jmal.clouddisk.dao.impl.jpa.repository.ArticleRepository;
import com.jmal.clouddisk.dao.impl.jpa.write.IWriteService;
import com.jmal.clouddisk.dao.impl.jpa.write.article.ArticleOperation;
import com.jmal.clouddisk.dao.impl.jpa.write.article.UpdateHasDraftByIdHandler;
import com.jmal.clouddisk.dao.impl.mongodb.ArticleDAOImpl;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.file.ArticleDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.FileMetadataDO;
import com.jmal.clouddisk.model.file.FilePropsDO;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.util.JacksonUtil;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArticleDraftDeletionTest {
    private static final String ORIGINAL = "已发布正文";
    private static final String COLLECTION = CommonFileService.COLLECTION_NAME;
    @TempDir static Path databaseDir;
    @TempDir Path root;
    private static SessionFactory sessions;

    enum Backend { SQLITE, MONGODB }

    @BeforeAll
    static void openDatabase() {
        sessions = new Configuration()
                .addAnnotatedClass(ArticleDO.class)
                .addAnnotatedClass(FileMetadataDO.class)
                .addAnnotatedClass(FilePropsDO.class)
                .setProperty("hibernate.connection.url", "jdbc:sqlite:" + databaseDir.resolve("articles.db"))
                .setProperty("hibernate.dialect", "org.hibernate.community.dialect.SQLiteDialect")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop")
                .buildSessionFactory();
    }

    @AfterAll
    static void closeDatabase() {
        if (sessions != null) {
            sessions.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void restoresPublishedTextAndRemovesTheSeparateDraft(Backend backend) throws IOException {
        FileDocument article = article(ORIGINAL);
        Path draft = write("alice/drafts/draft.md", "draft");
        Path published = write("alice/notes/note.md", "longer content to replace fully");
        Path other = write("bob/notes/note.md", "private");

        withBackend(backend, article, file("/drafts/", "draft.md"), (dao, assertDraft) -> {
            dao.deleteDraft(article.getId(), "alice");
            assertDraft.accept(false);
            dao.deleteDraft(article.getId(), "alice");
        });

        assertFalse(Files.exists(draft));
        assertEquals(ORIGINAL, Files.readString(published));
        assertEquals("private", Files.readString(other));
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void restoresPublishedTextInPlaceWhenBothPathsMatch(Backend backend) throws IOException {
        FileDocument article = article(ORIGINAL);
        Path note = write("alice/notes/note.md", "unpublished changes");

        withBackend(backend, article, file("/notes/", "note.md"), (dao, assertDraft) -> {
            dao.deleteDraft(article.getId(), "alice");
            assertDraft.accept(false);
        });

        assertEquals(ORIGINAL, Files.readString(note));
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void deletesAnUnpublishedDraftWithoutCreatingPublishedText(Backend backend) throws IOException {
        FileDocument article = article(null);
        Path draft = write("alice/notes/note.md", "draft");

        withBackend(backend, article, file("/notes/", "note.md"), (dao, assertDraft) -> {
            dao.deleteDraft(article.getId(), "alice");
            assertDraft.accept(false);
        });

        assertFalse(Files.exists(draft));
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void restoresPublishedTextAndClearsNullOrBlankDraftMetadata(Backend backend) throws IOException {
        for (String draftJson : new String[]{"null", " \n\t "}) {
            Path published = write("alice/notes/note.md", "unpublished changes");
            FileDocument article = article(ORIGINAL);
            withStoredDraft(backend, article, draftJson, (dao, assertDraft) -> {
                assertDraft.accept(true);
                dao.deleteDraft(article.getId(), "alice");
                assertDraft.accept(false);
            });
            assertEquals(ORIGINAL, Files.readString(published));
        }
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void rejectsUnsafeUsernamesAndStoredPathsBeforeChangingFiles(Backend backend) throws IOException {
        Path other = write("bob/notes/note.md", "private");
        Path draft = write("alice/drafts/draft.md", "draft");
        Path published = write("alice/notes/note.md", "untouched");
        FileDocument article = article(ORIGINAL);
        withBackend(backend, article, file("/drafts/", "draft.md"), (dao, assertDraft) -> {
            assertInvalidPath(() -> dao.deleteDraft(article.getId(), "../bob"));
            assertDraft.accept(true);
        });
        FileDocument invalidArticle = article(ORIGINAL);
        invalidArticle.setPath("/../bob/notes/");
        withBackend(backend, invalidArticle, file("/drafts/", "draft.md"), (dao, assertDraft) -> {
            assertInvalidPath(() -> dao.deleteDraft(invalidArticle.getId(), "alice"));
            assertDraft.accept(true);
        });
        FileDocument validArticle = article(ORIGINAL);
        withBackend(backend, validArticle, file("/drafts/", "../notes/note.md"), (dao, assertDraft) -> {
            assertInvalidPath(() -> dao.deleteDraft(validArticle.getId(), "alice"));
            assertDraft.accept(true);
        });

        assertEquals("draft", Files.readString(draft));
        assertEquals("untouched", Files.readString(published));
        assertEquals("private", Files.readString(other));
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void rejectsSymlinkedDraftAndParentAndDoesNotDeleteDirectories(Backend backend) throws IOException {
        Path other = write("bob/notes/note.md", "private");
        Path notes = Files.createDirectories(root.resolve("alice/notes"));
        Path published = Files.writeString(notes.resolve("note.md"), "untouched");
        Path link = Files.createSymbolicLink(notes.resolve("link.md"), other);
        Files.createSymbolicLink(root.resolve("alice/linked"), other.getParent());
        Path folder = Files.createDirectory(notes.resolve("folder.md"));

        for (FileDocument draft : new FileDocument[]{
                file("/notes/", "link.md"), file("/linked/", "note.md"), file("/notes/", "folder.md")}) {
            FileDocument article = article(ORIGINAL);
            withBackend(backend, article, draft, (dao, assertDraft) -> {
                assertInvalidPath(() -> dao.deleteDraft(article.getId(), "alice"));
                assertDraft.accept(true);
            });
        }

        assertEquals("untouched", Files.readString(published));
        assertEquals("private", Files.readString(other));
        assertTrue(Files.isSymbolicLink(link));
        assertTrue(Files.isDirectory(folder));
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    void rejectsSymlinkedPublishedDestinationBeforeDeletingTheDraft(Backend backend) throws IOException {
        Path other = write("bob/notes/note.md", "private");
        Path draft = write("alice/drafts/draft.md", "draft");
        Path notes = Files.createDirectories(root.resolve("alice/notes"));
        Path link = Files.createSymbolicLink(notes.resolve("note.md"), other);
        FileDocument article = article(ORIGINAL);

        withBackend(backend, article, file("/drafts/", "draft.md"), (dao, assertDraft) -> {
            assertInvalidPath(() -> dao.deleteDraft(article.getId(), "alice"));
            assertDraft.accept(true);
        });

        assertEquals("private", Files.readString(other));
        assertEquals("draft", Files.readString(draft));
        assertTrue(Files.isSymbolicLink(link));
    }

    private void withBackend(Backend backend, FileDocument document, FileDocument draft,
                             BiConsumer<IArticleDAO, Consumer<Boolean>> test) {
        withStoredDraft(backend, document, JacksonUtil.toJSONString(draft), test);
    }

    private void withStoredDraft(Backend backend, FileDocument document, String draftJson,
                                 BiConsumer<IArticleDAO, Consumer<Boolean>> test) {
        FileProperties properties = new FileProperties();
        properties.setRootDir(root.toString());
        document.setDraft(draftJson);
        if (backend == Backend.SQLITE) {
            var persistence = new FilePersistenceService(properties);
            persistence.persistContents(document);
            if (draftJson.isBlank()) {
                Path sidecar = persistence.buildFilePathForRead(document.getId(), Constants.CONTENT_DRAFT, document.getId()).toPath();
                try {
                    Files.createDirectories(sidecar.getParent());
                    Files.writeString(sidecar, draftJson);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            sessions.inTransaction(session -> {
                ArticleRepository repository = new JpaRepositoryFactory(session).getRepository(ArticleRepository.class);
                var article = new ArticleDO(document);
                article.setHasDraft(true);
                article.setFileMetadata(new FileMetadataDO(document));
                session.persist(article);
                session.flush();
                session.clear();
                var writer = mock(IWriteService.class);
                var handler = new UpdateHasDraftByIdHandler(repository);
                when(writer.submit(any(ArticleOperation.updateHasDraftById.class))).thenAnswer(call -> {
                    handler.handle(call.getArgument(0));
                    session.clear();
                    return CompletableFuture.completedFuture(null);
                });
                var dao = new ArticleDAOJpaImpl(null, null, repository, persistence, properties, null, writer);
                test.accept(dao, expected -> {
                    assertEquals(expected, repository.findMarkdownByFileId(document.getId()).orElseThrow().getHasDraft());
                    try (var storedDraft = persistence.readContent(document.getId(), Constants.CONTENT_DRAFT).orElse(null)) {
                        assertEquals(expected, storedDraft != null);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            });
        } else {
            MongoTemplate mongo = mock(MongoTemplate.class);
            when(mongo.findOne(any(Query.class), eq(FileDocument.class), eq(COLLECTION))).thenReturn(document);
            when(mongo.updateFirst(any(Query.class), any(Update.class), eq(FileDocument.class), eq(COLLECTION)))
                    .thenAnswer(call -> {
                        Query query = call.getArgument(0);
                        Update update = call.getArgument(1);
                        assertEquals(document.getId(), query.getQueryObject().get("_id"));
                        assertEquals(new Document(Constants.CONTENT_DRAFT, 1), update.getUpdateObject().get("$unset"));
                        document.setDraft(null);
                        return UpdateResult.acknowledged(1, 1L, null);
                    });
            var dao = new ArticleDAOImpl(mongo, null, null, null, properties, null);
            test.accept(dao, expected -> {
                assertEquals(expected, document.getDraft() != null);
                verify(mongo, times(expected ? 0 : 1))
                        .updateFirst(any(Query.class), any(Update.class), eq(FileDocument.class), eq(COLLECTION));
            });
            verify(mongo, never()).upsert(any(Query.class), any(Update.class), eq(COLLECTION));
        }
    }

    private static void assertInvalidPath(org.junit.jupiter.api.function.Executable delete) {
        assertEquals(ExceptionType.PARAMETERS_VALUE.getCode(), assertThrows(CommonException.class, delete).getCode());
    }

    private Path write(String relativePath, String content) throws IOException {
        Path path = root.resolve(relativePath);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    private static FileDocument article(String content) {
        FileDocument document = file("/notes/", "note.md");
        document.setId(new ObjectId().toHexString());
        document.setUserId("alice-id");
        document.setIsFolder(false);
        document.setContentText(content);
        document.setUploadDate(LocalDateTime.now());
        document.setUpdateDate(document.getUploadDate());
        return document;
    }

    private static FileDocument file(String directory, String name) {
        FileDocument document = new FileDocument();
        document.setPath(directory);
        document.setName(name);
        return document;
    }
}
