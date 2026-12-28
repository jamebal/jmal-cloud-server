package com.jmal.clouddisk.jpa;

import com.jmal.clouddisk.dao.impl.jpa.write.consumer.UpdateExistingHandler;
import com.jmal.clouddisk.dao.impl.jpa.write.consumer.UserOperation;
import com.jmal.clouddisk.dao.util.MyUpdate;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UserUpdateExistingTest {
    @TempDir Path databaseDir;

    @Test
    void sqliteUpdatesOnlyExistingRowsAndAtomicallyChecksPreviousPassword() {
        String id = "test-user";
        try (var sessions = new Configuration()
                .addAnnotatedClass(ConsumerDO.class)
                .setProperty("hibernate.connection.url", "jdbc:sqlite:" + databaseDir.resolve("users.db"))
                .setProperty("hibernate.dialect", "org.hibernate.community.dialect.SQLiteDialect")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop")
                .buildSessionFactory()) {
            sessions.inTransaction(session -> {
                ConsumerDO user = new ConsumerDO();
                user.setId(id);
                user.setUsername("sqlite-update-test");
                user.setPassword("stored-hash");
                user.setIntroduction("preserve this");
                session.persist(user);
            });
            sessions.inTransaction(session -> {
                var handler = new UpdateExistingHandler(session);
                var passwordUpdate = new MyUpdate().set("password", "new-hash").set("updatedTime", Instant.now());
                assertFalse(handler.handle(new UserOperation.UpdateExisting("missing-user", null, passwordUpdate)));
                assertFalse(handler.handle(new UserOperation.UpdateExisting(id, "stale-hash", passwordUpdate)));
                assertTrue(handler.handle(new UserOperation.UpdateExisting(id, "stored-hash", passwordUpdate)));
                assertTrue(handler.handle(new UserOperation.UpdateExisting(id, null, new MyUpdate()
                        .set("roles", List.of("new-role")).set("groups", List.of("new-group")).set("quota", 50))));
                ConsumerDO updated = session.find(ConsumerDO.class, id);
                assertEquals("new-hash", updated.getPassword());
                assertEquals("preserve this", updated.getIntroduction());
                assertEquals(List.of("new-role"), updated.getRoles());
                assertEquals(List.of("new-group"), updated.getGroups());
                assertEquals(50, updated.getQuota());
                assertNull(session.find(ConsumerDO.class, "missing-user"));
            });
        }
    }
}
