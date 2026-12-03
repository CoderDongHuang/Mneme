package com.mneme.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@Testcontainers(disabledWithoutDocker = true)
class QuizTransactionIsolationTest {
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
        .withDatabaseName("mneme").withUsername("mneme").withPassword("quiz-transactions");
    static HikariDataSource source;
    static JdbcTemplate jdbc;
    static DataSourceTransactionManager manager;
    RestTemplate remote;
    WorkspaceService service;
    static final java.util.List<Long> saveTimes = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final ThreadLocal<Long> transactionStarted = new ThreadLocal<>();

    @BeforeAll static void database() {
        source = new HikariDataSource();
        source.setJdbcUrl(MYSQL.getJdbcUrl());
        source.setUsername(MYSQL.getUsername());
        source.setPassword(MYSQL.getPassword());
        source.setMaximumPoolSize(1);
        source.setMinimumIdle(0);
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(source);
        manager = new DataSourceTransactionManager(source) {
            @Override protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
                super.doBegin(transaction, definition);
                transactionStarted.set(System.nanoTime());
            }
            @Override protected void doCleanupAfterCompletion(Object transaction) {
                saveTimes.add(System.nanoTime() - transactionStarted.get());
                transactionStarted.remove();
                super.doCleanupAfterCompletion(transaction);
            }
        };
    }

    @AfterAll static void close() { source.close(); }

    @AfterEach void reportSaveDuration() {
        System.out.printf("quiz_save_transactions=%d max_save_ms=%.3f%n", saveTimes.size(),
            saveTimes.stream().mapToLong(Long::longValue).max().orElse(0) / 1_000_000.0);
    }

    @BeforeEach void setup() {
        saveTimes.clear();
        jdbc.update("DELETE FROM user");
        jdbc.update("INSERT INTO user(id,username,password_hash) VALUES(7,'quiz-transactions','unused')");
        jdbc.update("INSERT INTO knowledge_base(id,user_id,name,status) VALUES(4,7,'quiz library','active')");
        remote = mock(RestTemplate.class);
        var target = spy(new WorkspaceService(jdbc, new ObjectMapper().findAndRegisterModules(), remote));
        ReflectionTestUtils.setField(target, "pythonAgentUrl", "http://agent");
        ReflectionTestUtils.setField(target, "transactionManager", manager);
        doAnswer(invocation -> {
            jdbc.queryForList("SELECT id FROM knowledge_base WHERE id=4 AND user_id=7");
            return Map.of("chunks", List.of(Map.of("content", "链式法则计算复合函数导数", "metadata", Map.of())));
        }).when(target).debugRetrieval(7L, 4L, "导数", 3);
        var proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        service = (WorkspaceService) proxy.getProxy();
    }

    Map<String, Object> questions() {
        return Map.of("questions", List.of(Map.of("id", 1, "type", "choice", "prompt", "导数如何计算？",
            "options", List.of("链式法则", "忽略导数"), "answer", "0", "key_points", List.of("链式法则"), "evidence", "链式法则计算复合函数导数")));
    }

    @Test void remoteCallUsesNoConnectionOrTransaction() throws Exception {
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(source.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(source.getHikariPoolMXBean().getThreadsAwaitingConnection()).isZero();
            return questions();
        });
        var quiz = service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数"));
        assertThat(quiz.get("id")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_quiz", Integer.class)).isEqualTo(1);
    }

    @Test void deletionDuringRemoteWaitRejectsLateSaveWithoutHoldingPool() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenAnswer(invocation -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return questions();
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            var future = pool.submit(() -> service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数")));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(source.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(jdbc.update("UPDATE user SET status='deleting' WHERE id=7")).isEqualTo(1);
            release.countDown();
            assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalArgumentException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_quiz", Integer.class)).isZero();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test void deletedLibraryRejectsLateSave() throws Exception {
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenAnswer(invocation -> {
            jdbc.update("UPDATE knowledge_base SET status='deleting' WHERE id=4");
            return questions();
        });
        assertThatThrownBy(() -> service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_quiz", Integer.class)).isZero();
    }

    @Test void repeatedConcurrentGenerationSavesIndependentCompleteQuizzes() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenAnswer(invocation -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return questions();
        });
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数")));
            var second = pool.submit(() -> service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数")));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(source.getHikariPoolMXBean().getActiveConnections()).isZero();
            release.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).get("id"))
                .isNotEqualTo(second.get(10, TimeUnit.SECONDS).get("id"));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_quiz WHERE questions_json IS NOT NULL AND generation_json IS NOT NULL", Integer.class))
                .isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test void timeoutFallbackAlsoWaitsOutsideTransaction() throws Exception {
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(source.getHikariPoolMXBean().getActiveConnections()).isZero();
            throw new org.springframework.web.client.ResourceAccessException("timeout", new java.net.SocketTimeoutException());
        });
        service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数"));
        assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(generation_json,'$.error_code')) FROM knowledge_quiz", String.class))
            .isEqualTo("timeout");
    }

    @Test void failedSaveRollsBackInsertedQuiz() throws Exception {
        var failingJdbc = spy(jdbc);
        org.mockito.Mockito.doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new org.springframework.dao.DataAccessResourceFailureException("injected failure after insert");
        }).when(failingJdbc).update(org.mockito.ArgumentMatchers.startsWith("INSERT INTO knowledge_quiz"), any(Object[].class));
        WorkspaceService target = org.springframework.test.util.AopTestUtils.getTargetObject(service);
        ReflectionTestUtils.setField(target, "jdbc", failingJdbc);
        when(remote.postForObject(anyString(), any(), eq(Map.class))).thenReturn(questions());
        assertThatThrownBy(() -> service.generateQuiz(7L, Map.of("kb_id", 4, "topic", "导数")))
            .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_quiz", Integer.class)).isZero();
        assertThat(source.getHikariPoolMXBean().getActiveConnections()).isZero();
    }
}
