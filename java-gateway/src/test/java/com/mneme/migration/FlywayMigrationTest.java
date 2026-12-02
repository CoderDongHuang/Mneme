package com.mneme.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.service.WorkspaceService;
import com.mneme.service.LearningAnalyticsService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class FlywayMigrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
        .withDatabaseName("mneme")
        .withUsername("mneme")
        .withPassword("mneme-test-password");

    @Test
    void concurrentTagEditsAvoidGapDeadlockAndKeepWholeTagSets() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration").load().migrate();
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var deleted = new CountDownLatch(2);
        var jdbc = new JdbcTemplate(source) {
            @Override public int update(String sql, Object... args) {
                int count = super.update(sql, args);
                if (sql.startsWith("DELETE FROM knowledge_document_tag")) {
                    deleted.countDown();
                    try {
                        if (!deleted.await(10, java.util.concurrent.TimeUnit.SECONDS))
                            throw new IllegalStateException("Concurrent tag edits did not reach the insert boundary");
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(error);
                    }
                }
                return count;
            }
        };
        jdbc.update("INSERT INTO user(username,password_hash) VALUES('tag-race-a','hash'),('tag-race-b','hash')");
        Long a = value(jdbc, "SELECT id FROM user WHERE username='tag-race-a'", Long.class);
        Long b = value(jdbc, "SELECT id FROM user WHERE username='tag-race-b'", Long.class);
        jdbc.update("INSERT INTO knowledge_base(user_id,name,status) VALUES(?,'tag-race-a','active'),(?,'tag-race-b','active')", a, b);
        Long ka = value(jdbc, "SELECT id FROM knowledge_base WHERE user_id=?", Long.class, a);
        Long kb = value(jdbc, "SELECT id FROM knowledge_base WHERE user_id=?", Long.class, b);
        jdbc.update("INSERT INTO knowledge_document(kb_id,file_name,file_path,status) VALUES(?,'tag-race-a','x','ready'),(?,'tag-race-b','x','ready')", ka, kb);
        Long da = value(jdbc, "SELECT id FROM knowledge_document WHERE kb_id=?", Long.class, ka);
        Long db = value(jdbc, "SELECT id FROM knowledge_document WHERE kb_id=?", Long.class, kb);
        var proxy = new org.springframework.aop.framework.ProxyFactory(new com.mneme.service.RetrievalScopeService(jdbc));
        proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
            new DataSourceTransactionManager(source), new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        var scope = (com.mneme.service.RetrievalScopeService) proxy.getProxy();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> scope.setTags(a, da, java.util.List.of("alpha", "beta")));
            var second = pool.submit(() -> scope.setTags(b, db, java.util.List.of("alpha", "beta")));
            assertThat(first.get(15, java.util.concurrent.TimeUnit.SECONDS)).containsExactly("alpha", "beta");
            assertThat(second.get(15, java.util.concurrent.TimeUnit.SECONDS)).containsExactly("alpha", "beta");
            var sameA = pool.submit(() -> scope.setTags(a, da, java.util.List.of("one", "two")));
            var sameB = pool.submit(() -> scope.setTags(a, da, java.util.List.of("red", "white")));
            sameA.get(15, java.util.concurrent.TimeUnit.SECONDS);
            sameB.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(scope.tags(a, da)).isIn(java.util.List.of("one", "two"), java.util.List.of("red", "white"));
            assertThatThrownBy(() -> scope.setTags(b, da, java.util.List.of("foreign"))).isInstanceOf(IllegalArgumentException.class);
            jdbc.update("UPDATE knowledge_base SET status='deleting' WHERE id=?", ka);
            assertThatThrownBy(() -> scope.tags(a, da)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> scope.setTags(a, da, java.util.List.of("deleted"))).isInstanceOf(IllegalArgumentException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void retrievalScopeIntersectsTenantDocumentsTagsDatesAndReadyState() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration").load().migrate();
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        jdbc.update("INSERT INTO user(username,password_hash) VALUES('scope-a','hash'),('scope-b','hash')");
        Long a = value(jdbc, "SELECT id FROM user WHERE username='scope-a'", Long.class);
        Long b = value(jdbc, "SELECT id FROM user WHERE username='scope-b'", Long.class);
        jdbc.update("INSERT INTO knowledge_base(user_id,name,status) VALUES(?,'scope','active'),(?,'scope','active')", a, b);
        Long ka = value(jdbc, "SELECT id FROM knowledge_base WHERE user_id=?", Long.class, a);
        Long kb = value(jdbc, "SELECT id FROM knowledge_base WHERE user_id=?", Long.class, b);
        jdbc.update("INSERT INTO knowledge_document(kb_id,file_name,file_path,status,created_at) VALUES(?,'scope-yes','x','ready','2026-10-27 12:00:00'),(?,'scope-foreign','x','ready','2026-10-27 12:00:00'),(?,'scope-old','x','ready','2026-10-26 12:00:00'),(?,'scope-running','x','parsing','2026-10-27 12:00:00')", ka, kb, ka, ka);
        Long yes = value(jdbc, "SELECT id FROM knowledge_document WHERE file_name='scope-yes'", Long.class);
        Long foreign = value(jdbc, "SELECT id FROM knowledge_document WHERE file_name='scope-foreign'", Long.class);
        var scope = new com.mneme.service.RetrievalScopeService(jdbc);
        scope.setTags(a, yes, java.util.List.of("课程", "重点"));
        scope.setTags(b, foreign, java.util.List.of("课程", "重点"));
        assertThat(scope.resolve(a, java.util.List.of(ka.toString(), kb.toString()), null,
            java.util.List.of("课程", "重点"), "2026-10-27", "2026-10-27")).containsExactly("doc_" + yes);
        assertThat(scope.resolve(a, java.util.List.of(ka.toString(), kb.toString()), java.util.List.of(foreign.toString()),
            null, null, null)).isEmpty();
        assertThat(scope.resolve(a, java.util.List.of(ka.toString()), null, java.util.List.of("不存在"), null, null)).isEmpty();
        assertThatThrownBy(() -> scope.tags(a, foreign)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scope.setTags(a, foreign, java.util.List.of("泄漏"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scope.resolve(a, java.util.List.of(ka.toString()), null, null, "bad", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void appliesAllMigrationsWhenAuxiliaryStateAlreadyExists() throws Exception {
        Flyway.configure()
            .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .cleanDisabled(false)
            .load()
            .clean();
        try (var connection = DriverManager.getConnection(
            MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()
        ); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE agent_trace (id BIGINT PRIMARY KEY)");
        }

        Flyway.configure()
            .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .load()
            .migrate();

        try (var connection = DriverManager.getConnection(
            MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()
        ); var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                 SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema = DATABASE()
                   AND table_name IN ('learning_plan', 'review_card', 'knowledge_quiz', 'quiz_attempt', 'chat_branch')
                 """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(5);
        }

        try (var connection = DriverManager.getConnection(
            MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()
        ); var statement = connection.createStatement();
             var columns = statement.executeQuery("""
                 SELECT COUNT(*) FROM information_schema.columns
                 WHERE table_schema = DATABASE()
                   AND table_name = 'user'
                   AND column_name IN ('nickname', 'email', 'avatar_path')
                 """)) {
            assertThat(columns.next()).isTrue();
            assertThat(columns.getInt(1)).isEqualTo(3);
        }

        try (var connection = DriverManager.getConnection(
            MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()
        ); var statement = connection.createStatement();
             var securityTables = statement.executeQuery("""
                 SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema = DATABASE()
                   AND table_name IN ('password_reset_token', 'audit_log')
                 """)) {
            assertThat(securityTables.next()).isTrue();
            assertThat(securityTables.getInt(1)).isEqualTo(2);
        }
    }

    @Test
    void exportsAndImportsAllWorkspaceRelationships() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration").load().migrate();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO user(username,password_hash) VALUES('export-user','hash'),('import-user','hash')");
        Long sourceUser = value(jdbc, "SELECT id FROM user WHERE username='export-user'", Long.class);
        Long targetUser = value(jdbc, "SELECT id FROM user WHERE username='import-user'", Long.class);
        jdbc.update("INSERT INTO knowledge_base(user_id,name,status) VALUES(?, '课程资料', 'active')", sourceUser);
        Long kb = value(jdbc, "SELECT id FROM knowledge_base WHERE user_id=? AND name='课程资料'", Long.class, sourceUser);
        jdbc.update("INSERT INTO chat_session(user_id,title) VALUES(?, '原会话'),(?, '分支会话')", sourceUser, sourceUser);
        var sessions = jdbc.query("SELECT id FROM chat_session WHERE user_id=? ORDER BY id",
            (rs, rowNum) -> rs.getLong(1), sourceUser);
        jdbc.update("INSERT INTO chat_message(session_id,role,content) VALUES(?, 'user', '解释链式法则')", sessions.get(0));
        Long message = value(jdbc, "SELECT id FROM chat_message WHERE session_id=?", Long.class, sessions.get(0));
        jdbc.update("INSERT INTO learning_plan(user_id,title,goal) VALUES(?, '学习计划', '掌握反向传播')", sourceUser);
        Long plan = value(jdbc, "SELECT id FROM learning_plan WHERE user_id=?", Long.class, sourceUser);
        jdbc.update("INSERT INTO review_card(user_id,plan_id,prompt,answer,origin) VALUES(?,?, '什么是链式法则', '复合函数求导规则', 'quiz_mistake')", sourceUser, plan);
        jdbc.update("INSERT INTO knowledge_quiz(user_id,kb_id,title,topic,questions_json) VALUES(?,?, '测验', '反向传播', JSON_ARRAY())", sourceUser, kb);
        Long quiz = value(jdbc, "SELECT id FROM knowledge_quiz WHERE user_id=?", Long.class, sourceUser);
        jdbc.update("INSERT INTO quiz_attempt(quiz_id,user_id,answers_json,score,feedback_json) VALUES(?,?,JSON_ARRAY(),80,JSON_ARRAY())", quiz, sourceUser);
        jdbc.update("INSERT INTO chat_branch(user_id,source_session_id,source_message_id,branch_session_id,label) VALUES(?,?,?,?, '另一种解释')",
            sourceUser, sessions.get(0), message, sessions.get(1));

        var mapper = new ObjectMapper().findAndRegisterModules();
        var service = new WorkspaceService(jdbc, mapper, new RestTemplate());
        // Exercise the real database quota guard inside the import transaction.
        var quota = new com.mneme.service.KnowledgeService(null, null, null, mapper, jdbc, null,
            new com.mneme.service.KnowledgeQuotaService(jdbc, 2048L, 100),
            new com.mneme.service.KnowledgeFileService(null, "./data/files"),
            new com.mneme.service.KnowledgeVersionService(jdbc, null));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "knowledgeService", quota);
        var exported = service.exportData(sourceUser);
        @SuppressWarnings("unchecked") var importPayload = mapper.readValue(mapper.writeValueAsBytes(exported), java.util.Map.class);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        @SuppressWarnings("unchecked") var result = transaction.execute(status -> {
            try {
                return service.importData(targetUser, importPayload);
            } catch (Exception error) {
                throw new RuntimeException(error);
            }
        });
        @SuppressWarnings("unchecked") var counts = (java.util.Map<String, Integer>) result.get("counts");

        assertThat(exported).containsEntry("schema", "mneme.workspace").containsEntry("version", 2);
        assertThat(counts).containsEntry("knowledge_bases", 1).containsEntry("sessions", 2)
            .containsEntry("messages", 1).containsEntry("plans", 1).containsEntry("reviews", 1)
            .containsEntry("quizzes", 1).containsEntry("quiz_attempts", 1).containsEntry("branches", 1);
        assertThat(value(jdbc, "SELECT COUNT(*) FROM chat_branch WHERE user_id=?", Integer.class, targetUser)).isEqualTo(1);
        assertThat(value(jdbc, "SELECT COUNT(*) FROM quiz_attempt WHERE user_id=?", Integer.class, targetUser)).isEqualTo(1);
        assertThat(value(jdbc, "SELECT origin FROM review_card WHERE user_id=?", String.class, targetUser))
            .isEqualTo("quiz_mistake");
    }

    @Test
    void onlyOneInstanceCanClaimTheSameRecoveryTask() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration").load().migrate();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO user(username,password_hash,status) VALUES('claim-user','hash','deleting')");
        Long userId = value(jdbc, "SELECT id FROM user WHERE username='claim-user'", Long.class);
        jdbc.update("""
            INSERT INTO account_deletion_task(operation_id,user_id,status,next_attempt_at)
            VALUES('claim-op',?,'pending',?)
            """, userId, LocalDateTime.now());
        Long taskId = value(jdbc,
            "SELECT id FROM account_deletion_task WHERE operation_id='claim-op'", Long.class);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> claim(jdbc, taskId, "instance-a", ready, start));
            var second = executor.submit(() -> claim(jdbc, taskId, "instance-b", ready, start));
            ready.await();
            start.countDown();
            assertThat(first.get() + second.get()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void chatRequestIdIsScopedToItsSession() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration").load().migrate();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO user(username,password_hash) VALUES('idempotency-user','hash')");
        Long userId = value(jdbc,
            "SELECT id FROM user WHERE username='idempotency-user'", Long.class);
        jdbc.update("INSERT INTO chat_session(user_id,title) VALUES(?, 'one'),(?, 'two')", userId, userId);
        var sessions = jdbc.query("SELECT id FROM chat_session WHERE user_id=? ORDER BY id",
            (rs, rowNum) -> rs.getLong(1), userId);

        jdbc.update("INSERT INTO chat_message(session_id,request_id,role,content) VALUES(?, 'same-id', 'user', 'one')", sessions.get(0));
        jdbc.update("INSERT INTO chat_message(session_id,request_id,role,content) VALUES(?, 'same-id', 'user', 'two')", sessions.get(1));

        assertThatThrownBy(() -> jdbc.update(
            "INSERT INTO chat_message(session_id,request_id,role,content) VALUES(?, 'same-id', 'user', 'duplicate')",
            sessions.get(0)
        )).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }

    @Test
    void migrationKeepsOneDeletionTaskWhenLegacyDataContainsDuplicates() {
        Flyway flyway = Flyway.configure()
            .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration")
            .cleanDisabled(false)
            .target("13")
            .load();
        flyway.clean();
        flyway.migrate();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO user(username,password_hash) VALUES('duplicate-delete-user','hash')");
        Long userId = value(jdbc,
            "SELECT id FROM user WHERE username='duplicate-delete-user'", Long.class);
        jdbc.update("""
            INSERT INTO account_deletion_task(operation_id,user_id,status,next_attempt_at)
            VALUES('delete-first',?,'pending',NOW()),('delete-second',?,'pending',NOW())
            """, userId, userId);

        Flyway.configure()
            .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration")
            .load()
            .migrate();

        assertThat(value(jdbc,
            "SELECT COUNT(*) FROM account_deletion_task WHERE user_id=?", Integer.class, userId))
            .isEqualTo(1);
        assertThat(value(jdbc,
            "SELECT operation_id FROM account_deletion_task WHERE user_id=?", String.class, userId))
            .isEqualTo("delete-first");
    }

    @Test
    void concurrentBranchesRemainIndependent() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration").load().migrate();
        var dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO user(username,password_hash) VALUES('branch-user','hash')");
        Long userId = value(jdbc, "SELECT id FROM user WHERE username='branch-user'", Long.class);
        jdbc.update("INSERT INTO chat_session(user_id,title) VALUES(?, 'source')", userId);
        Long sessionId = value(jdbc, "SELECT id FROM chat_session WHERE user_id=?", Long.class, userId);
        jdbc.update("INSERT INTO chat_message(session_id,role,content) VALUES(?, 'user', 'source question')", sessionId);
        jdbc.update("UPDATE chat_message SET sources_json=JSON_ARRAY(JSON_OBJECT('document_id','doc_42','chunk_content','source evidence')) WHERE session_id=?", sessionId);
        Long messageId = value(jdbc, "SELECT id FROM chat_message WHERE session_id=?", Long.class, sessionId);
        WorkspaceService service = new WorkspaceService(
            jdbc, new ObjectMapper().findAndRegisterModules(), new RestTemplate());
        var transactionManager = new DataSourceTransactionManager(dataSource);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                createBranch(service, transactionManager, userId, sessionId, messageId, "branch-a", ready, start);
                return null;
            });
            var second = executor.submit(() -> {
                createBranch(service, transactionManager, userId, sessionId, messageId, "branch-b", ready, start);
                return null;
            });
            ready.await();
            start.countDown();
            first.get();
            second.get();
            assertThat(value(jdbc,
                "SELECT COUNT(*) FROM chat_branch WHERE user_id=?", Integer.class, userId)).isEqualTo(2);
            assertThat(value(jdbc, """
                SELECT COUNT(*) FROM chat_message m JOIN chat_branch b ON b.branch_session_id=m.session_id
                WHERE b.user_id=? AND m.content='source question'
                """, Integer.class, userId)).isEqualTo(2);
            assertThat(value(jdbc, """
                SELECT COUNT(*) FROM chat_message m JOIN chat_branch b ON b.branch_session_id=m.session_id
                WHERE b.user_id=? AND JSON_UNQUOTE(JSON_EXTRACT(m.sources_json,'$[0].chunk_content'))='source evidence'
                """, Integer.class, userId)).isEqualTo(2);
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                try { service.importData(userId, service.exportData(userId)); }
                catch (Exception error) { throw new RuntimeException(error); }
            });
            assertThat(value(jdbc, """
                SELECT COUNT(*) FROM chat_message m JOIN chat_session s ON s.id=m.session_id
                WHERE s.user_id=? AND JSON_UNQUOTE(JSON_EXTRACT(m.sources_json,'$[0].original_document_id'))='doc_42'
                AND JSON_EXTRACT(m.sources_json,'$[0].document_id') IS NULL
                """, Integer.class, userId)).isEqualTo(3);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void feedbackIsOwnedIdempotentAndCascadesWithAnswerDeletion() {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
            .locations("classpath:db/migration").load().migrate();
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
            MYSQL.getJdbcUrl() + (MYSQL.getJdbcUrl().contains("?") ? "&" : "?") + "useAffectedRows=true",
            MYSQL.getUsername(), MYSQL.getPassword()));
        jdbc.update("INSERT INTO user(username,password_hash) VALUES('feedback-owner','hash'),('feedback-other','hash')");
        Long owner = value(jdbc, "SELECT id FROM user WHERE username='feedback-owner'", Long.class);
        Long other = value(jdbc, "SELECT id FROM user WHERE username='feedback-other'", Long.class);
        jdbc.update("INSERT INTO chat_session(user_id,title) VALUES(?,'quality')", owner);
        Long session = value(jdbc, "SELECT id FROM chat_session WHERE user_id=?", Long.class, owner);
        jdbc.update("INSERT INTO chat_message(session_id,role,content,status) VALUES(?,'assistant','answer','completed')", session);
        Long message = value(jdbc, "SELECT id FROM chat_message WHERE session_id=?", Long.class, session);
        var service = new LearningAnalyticsService(jdbc, new RestTemplate(), "http://unused");
        assertThatThrownBy(() -> service.feedback(other, message, "helpful", "correct", "none", ""))
            .isInstanceOf(IllegalArgumentException.class);
        service.feedback(owner, message, "helpful", "correct", "none", "");
        service.feedback(owner, message, "helpful", "correct", "none", "");
        service.feedback(owner, message, "incorrect", "incorrect", "irrelevant_sources", "check source");
        assertThat(value(jdbc, "SELECT COUNT(*) FROM rag_quality_feedback WHERE user_id=?", Integer.class, owner)).isEqualTo(1);
        Long feedback = value(jdbc, "SELECT id FROM rag_quality_feedback WHERE user_id=?", Long.class, owner);
        assertThatThrownBy(() -> service.deleteFeedback(other, feedback)).isInstanceOf(IllegalArgumentException.class);
        jdbc.update("DELETE FROM chat_message WHERE id=?", message);
        assertThat(value(jdbc, "SELECT COUNT(*) FROM rag_quality_feedback WHERE user_id=?", Integer.class, owner)).isZero();
    }

    private void createBranch(
        WorkspaceService service,
        DataSourceTransactionManager transactionManager,
        Long userId,
        Long sessionId,
        Long messageId,
        String label,
        CountDownLatch ready,
        CountDownLatch start
    ) throws Exception {
        ready.countDown();
        start.await();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> service.createBranch(userId, Map.of(
            "source_session_id", sessionId,
            "source_message_id", messageId,
            "label", label
        )));
    }

    private <T> T value(JdbcTemplate jdbc, String sql, Class<T> type, Object... args) {
        return jdbc.queryForObject(sql, (rs, rowNum) -> {
            Object value = type == Long.class ? rs.getLong(1)
                : type == Integer.class ? rs.getInt(1) : rs.getString(1);
            return rs.wasNull() ? null : type.cast(value);
        }, args);
    }

    private int claim(JdbcTemplate jdbc, Long taskId, String instance, CountDownLatch ready, CountDownLatch start)
        throws Exception {
        ready.countDown();
        start.await();
        return jdbc.update("""
            UPDATE account_deletion_task SET status='processing',locked_at=NOW(),locked_by=?
            WHERE id=? AND status IN ('pending','retry')
            """, instance, taskId);
    }
}
