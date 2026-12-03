package com.mneme.migration;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.entity.KnowledgeDocument;
import com.mneme.entity.ProcessingTask;
import com.mneme.mapper.KnowledgeBaseMapper;
import com.mneme.mapper.KnowledgeDocumentMapper;
import com.mneme.mapper.ProcessingTaskMapper;
import com.mneme.service.KnowledgeService;
import com.mneme.service.KnowledgeQuotaService;
import com.mneme.service.ObjectStorageService;
import com.mneme.service.StorageRetention;
import com.mneme.service.WorkspaceService;
import com.mneme.service.UploadSubmissionService;
import com.mneme.exception.RequestInProgressException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.client.RestTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Testcontainers(disabledWithoutDocker = true)
class KnowledgeQuotaConcurrencyTest {
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
        .withDatabaseName("mneme").withUsername("mneme").withPassword("mneme-test-password");
    static DriverManagerDataSource source;
    static JdbcTemplate jdbc;
    @TempDir Path root;

    @BeforeAll static void database() {
        source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
    }

    @Test void twoKnowledgeBasesCannotBothConsumeTheSameRemainingBytesEvenWithOldSnapshots() throws Exception {
        long user = user();
        var first = service(null, 10);
        var second = service(null, 10);
        long a = first.createKb(user, "A", "").getId();
        long b = first.createKb(user, "B", "").getId();
        var results = concurrentlyWithExistingSnapshots(
            () -> first.uploadDocument(user, a, file(600 * 1024)),
            () -> second.uploadDocument(user, b, file(600 * 1024)));
        assertThat(results).containsExactlyInAnyOrder(true, false);
        assertThat(used(user)).isEqualTo(600L * 1024);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM processing_task WHERE user_id=?", Long.class, user)).isEqualTo(1);
        try (var paths = Files.walk(root)) { assertThat(paths.filter(Files::isRegularFile).count()).isEqualTo(1); }
    }

    @Test void quotaBoundaryRequiresTheCallersTransaction() {
        long user = user();
        var quotas = quotas(1);
        assertThatThrownBy(() -> quotas.lockActiveOwner(user))
            .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> quotas.requireKnowledgeBaseCapacity(user, 1))
            .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> quotas.requireStorageCapacity(user, 1))
            .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
            quotas.lockActiveOwner(user);
            quotas.requireKnowledgeBaseCapacity(user, 1);
            quotas.requireStorageCapacity(user, 1);
        });
    }

    @Test void differentOwnersUploadConcurrentlyWithoutLockingOtherTenantsVersions() throws Exception {
        long firstUser = user();
        long secondUser = user();
        var first = service(null, 10);
        var second = service(null, 10);
        long firstKb = first.createKb(firstUser, "First owner", "").getId();
        long secondKb = second.createKb(secondUser, "Second owner", "").getId();
        var ready = new CountDownLatch(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var firstResult = pool.submit(() -> {
                ready.countDown();
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                return first.uploadDocument(firstUser, firstKb, file(600 * 1024));
            });
            var secondResult = pool.submit(() -> {
                ready.countDown();
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                return second.uploadDocument(secondUser, secondKb, file(600 * 1024));
            });
            assertThat(firstResult.get(30, TimeUnit.SECONDS)).isNotNull();
            assertThat(secondResult.get(30, TimeUnit.SECONDS)).isNotNull();
        } finally {
            pool.shutdownNow();
        }
        assertThat(used(firstUser)).isEqualTo(600L * 1024);
        assertThat(used(secondUser)).isEqualTo(600L * 1024);
    }

    @Test void knowledgeBaseCountIsAtomicAcrossInstancesAndDeletingUsersCannotAllocate() throws Exception {
        long user = user();
        var first = service(null, 1);
        var second = service(null, 1);
        var results = concurrentlyWithExistingSnapshots(
            () -> first.createKb(user, "A", ""), () -> second.createKb(user, "B", ""));
        assertThat(results).containsExactlyInAnyOrder(true, false);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_base WHERE user_id=?", Long.class, user)).isEqualTo(1);
        jdbc.update("UPDATE user SET status='deleting' WHERE id=?", user);
        assertThatThrownBy(() -> service(null, 10).createKb(user, "C", ""))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("正在删除");
    }

    @Test void allRetainedVersionsCountAndRestoringAnExistingVersionDoesNotAllocateAgain() throws Exception {
        long user = user();
        var service = service(null, 10);
        long kb = service.createKb(user, "History", "").getId();
        var document = service.uploadDocument(user, kb, file(400 * 1024));
        finish(document);
        service.replaceDocument(user, document.getId(), file(400 * 1024));
        finish(document);
        assertThat(used(user)).isEqualTo(800L * 1024);
        assertThatThrownBy(() -> service.replaceDocument(user, document.getId(), file(400 * 1024)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("配额");
        service.restoreDocumentVersion(user, document.getId(), 1);
        assertThat(used(user)).isEqualTo(800L * 1024);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document_version WHERE document_id=?", Long.class, document.getId())).isEqualTo(2);
        long other = service.createKb(user, "Other", "").getId();
        assertThatThrownBy(() -> service.uploadDocument(user, other, file(300 * 1024)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("配额");
    }

    @Test void archiveAndNormalCreationShareTheSameQuotaAndOldSnapshotProtection() throws Exception {
        long user = user();
        var knowledge = service(null, 1);
        var workspace = workspace(knowledge);
        var results = concurrentlyWithExistingSnapshots(
            () -> importKnowledgeBases(workspace, user, 1), () -> knowledge.createKb(user, "Concurrent", ""));
        assertThat(results).containsExactlyInAnyOrder(true, false);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_base WHERE user_id=?", Long.class, user)).isEqualTo(1);
    }

    @Test void batchImportRejectsBeforeInsertAndOuterRollbackReleasesTheCapacity() throws Exception {
        long user = user();
        var workspace = workspace(service(null, 1));
        assertThatThrownBy(() -> importKnowledgeBases(workspace, user, 2))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("配额");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_base WHERE user_id=?", Long.class, user)).isZero();
        assertThatThrownBy(() -> new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
            importKnowledgeBases(workspace, user, 1);
            throw new IllegalStateException("injected failure after archive import");
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("injected failure");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_base WHERE user_id=?", Long.class, user)).isZero();
        importKnowledgeBases(workspace, user, 1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_base WHERE user_id=?", Long.class, user)).isEqualTo(1);
    }

    @Test void restoreWaitsForOwnerLockAndRejectsAccountDeletionAfterTheWait() throws Exception {
        long user = user();
        var service = service(null, 10);
        long kb = service.createKb(user, "Restore fencing", "").getId();
        var document = service.uploadDocument(user, kb, file(512));
        finish(document);
        var started = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var future = new TransactionTemplate(new DataSourceTransactionManager(source)).execute(status -> {
                jdbc.queryForObject("SELECT id FROM user WHERE id=? FOR UPDATE", Long.class, user);
                var waiting = pool.submit(() -> {
                    started.countDown();
                    return service.restoreDocumentVersion(user, document.getId(), 1);
                });
                try {
                    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() -> waiting.get(300, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
                jdbc.update("UPDATE user SET status='deleting' WHERE id=?", user);
                return waiting;
            });
            assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IllegalArgumentException.class);
            assertThat(jdbc.queryForObject("SELECT status FROM knowledge_document WHERE id=?", String.class, document.getId())).isEqualTo("ready");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM processing_task WHERE user_id=?", Long.class, user)).isEqualTo(1);
        } finally { pool.shutdownNow(); }
    }

    private WorkspaceService workspace(KnowledgeService knowledge) {
        var target = new WorkspaceService(jdbc, new ObjectMapper(), new RestTemplate());
        ReflectionTestUtils.setField(target, "knowledgeService", knowledge);
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        return (WorkspaceService) proxy.getProxy();
    }

    @Test void cancelledReceiptRejectsLateMultipartWithoutCreatingFilesOrTasks() throws Exception {
        long user = user();
        var knowledge = service(null, 10);
        long kb = knowledge.createKb(user, "Cancellation", "").getId();
        String request = UUID.randomUUID().toString();
        var first = uploads(knowledge);
        var second = uploads(service(null, 10));
        assertThat(first.cancel(user, kb, request)).containsEntry("status", "cancelled");
        assertThatThrownBy(() -> second.upload(user, kb, request, file(1024)))
            .isInstanceOf(RequestInProgressException.class);
        assertThat(second.cancel(user, kb, request)).containsEntry("status", "cancelled");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM processing_task WHERE user_id=?", Long.class, user)).isZero();
        assertThat(Files.exists(root.resolve(Long.toString(user)))).isFalse();
    }

    @Test void cancelAfterCommitPreservesDocumentAndTaskAndReplayDoesNotDuplicate() throws Exception {
        long user = user();
        var knowledge = service(null, 10);
        long kb = knowledge.createKb(user, "Committed", "").getId();
        String request = UUID.randomUUID().toString();
        var first = uploads(knowledge);
        var second = uploads(service(null, 10));
        var document = first.upload(user, kb, request, file(1024));
        assertThat(second.cancel(user, kb, request)).containsEntry("status", "submitted")
            .containsEntry("document_id", document.getId()).containsEntry("task_id", document.getParseTaskId());
        assertThat(second.upload(user, kb, request, file(2048)).getId()).isEqualTo(document.getId());
        assertThat(used(user)).isEqualTo(1024);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM processing_task WHERE user_id=?", Long.class, user)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM processing_task WHERE task_id=?", String.class, document.getParseTaskId())).isEqualTo("pending");
    }

    @Test void simultaneousUploadReplayAcrossInstancesCreatesOnlyOneDocument() throws Exception {
        long user = user();
        var knowledge = service(null, 10);
        long kb = knowledge.createKb(user, "Concurrent", "").getId();
        String request = UUID.randomUUID().toString();
        var first = uploads(knowledge);
        var second = uploads(service(null, 10));
        concurrentlyWithExistingSnapshots(() -> first.upload(user, kb, request, file(1024)),
            () -> second.upload(user, kb, request, file(1024)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document WHERE kb_id=?", Long.class, kb)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM upload_submission WHERE user_id=?", Long.class, user)).isEqualTo(1);
    }

    @Test void cancellationIsVisibleEvenWithAnOlderOuterTransactionSnapshot() throws Exception {
        long user = user();
        var knowledge = service(null, 10);
        long kb = knowledge.createKb(user, "Snapshot", "").getId();
        String request = UUID.randomUUID().toString();
        var first = uploads(knowledge);
        var second = uploads(service(null, 10));
        var executor = Executors.newSingleThreadExecutor();
        try {
            assertThatThrownBy(() -> new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT COUNT(*) FROM upload_submission", Long.class);
                try { executor.submit(() -> first.cancel(user, kb, request)).get(10, TimeUnit.SECONDS); }
                catch (Exception error) { throw new IllegalStateException(error); }
                second.upload(user, kb, request, file(1024));
            })).isInstanceOf(RequestInProgressException.class);
        } finally { executor.shutdownNow(); }
    }

    @Test void receiptRequiresCorrectUserLibraryAndCanonicalRequestId() throws Exception {
        long user = user(); long other = user();
        var knowledge = service(null, 10);
        long kb = knowledge.createKb(user, "Owner", "").getId();
        long anotherKb = knowledge.createKb(user, "Other library", "").getId();
        var uploads = uploads(knowledge);
        String request = UUID.randomUUID().toString();
        assertThatThrownBy(() -> uploads.cancel(other, kb, request)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uploads.cancel(user, kb, "not-a-uuid")).isInstanceOf(IllegalArgumentException.class);
        uploads.cancel(user, kb, request);
        assertThatThrownBy(() -> uploads.cancel(user, anotherKb, request)).isInstanceOf(IllegalArgumentException.class);
        jdbc.update("DELETE FROM user WHERE id=?", user);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM upload_submission WHERE user_id=?", Long.class, user)).isZero();
    }

    @Test void failedSubmissionRollsBackReceiptAndCanBeConfirmedCancelled() throws Exception {
        long user = user();
        var tasks = mock(ProcessingTaskMapper.class);
        doThrow(new IllegalStateException("injected task failure")).when(tasks).insert(any(ProcessingTask.class));
        var failing = service(tasks, 10);
        long kb = failing.createKb(user, "Failure", "").getId();
        String request = UUID.randomUUID().toString();
        assertThatThrownBy(() -> uploads(failing).upload(user, kb, request, file(1024))).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM upload_submission WHERE user_id=?", Long.class, user)).isZero();
        assertThat(uploads(service(null, 10)).cancel(user, kb, request)).containsEntry("status", "cancelled");
        assertThat(used(user)).isZero();
    }

    private UploadSubmissionService uploads(KnowledgeService knowledge) {
        var proxy = new ProxyFactory(new UploadSubmissionService(jdbc, knowledge));
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        return (UploadSubmissionService) proxy.getProxy();
    }

    @Test void offlineRetentionAfterTenReplacementsProtectsActiveRetryPinnedAndHighestVersions() throws Exception {
        checkRetention(new ObjectStorageService("local", root.toString(), "", "", "", "mneme"), false);
    }

    @Test void realS3RetentionAndRecoveryAfterTenReplacements() throws Exception {
        try (var s3 = new org.testcontainers.containers.GenericContainer<>("ghcr.io/rustfs/rustfs:1.0.0")
                .withEnv("RUSTFS_ACCESS_KEY", "retention-test").withEnv("RUSTFS_SECRET_KEY", "retention-test-secret")
                .withEnv("RUSTFS_VOLUMES", "/data").withEnv("RUSTFS_ADDRESS", "0.0.0.0:9000")
                .withEnv("RUSTFS_UNSAFE_BYPASS_DISK_CHECK", "true").withExposedPorts(9000)
                .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forHttp("/health").forPort(9000))) {
            s3.start();
            var storage = new ObjectStorageService("s3", root.toString(),
                "http://" + s3.getHost() + ":" + s3.getMappedPort(9000), "retention-test", "retention-test-secret", "mneme", false);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (!storage.ready()) {
                if (System.nanoTime() >= deadline) {
                    // Bucket absence is a successful S3/IAM response too.
                    throw new IllegalStateException("S3 readiness failed");
                }
                try {
                    var client = io.minio.MinioClient.builder().endpoint("http://" + s3.getHost() + ":" + s3.getMappedPort(9000))
                        .credentials("retention-test", "retention-test-secret").build();
                    client.makeBucket(io.minio.MakeBucketArgs.builder().bucket("mneme").build());
                } catch (io.minio.errors.InvalidResponseException initializing) {
                    if (!initializing.getMessage().contains("503")) throw initializing;
                    Thread.sleep(200);
                }
            }
            checkRetention(storage, true);
        }
    }

    private void checkRetention(ObjectStorageService storage, boolean remote) throws Exception {
        long user = user();
        var service = service(null, 10, storage);
        long kb = service.createKb(user, "Retention", "").getId();
        var document = service.uploadDocument(user, kb, file(100));
        finish(document);
        for (int i = 0; i < 10; i++) {
            service.replaceDocument(user, document.getId(), file(100));
            finish(document);
        }
        var locations = jdbc.queryForList("SELECT file_path FROM knowledge_document_version WHERE document_id=? ORDER BY version_number", String.class, document.getId());
        if (!remote) for (String location : locations) Files.setLastModifiedTime(Path.of(location),
            java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2020-01-01T00:00:00Z")));
        service.restoreDocumentVersion(user, document.getId(), 1);
        finish(document);
        jdbc.update("UPDATE knowledge_document_version SET created_at='2020-01-01' WHERE document_id=?", document.getId());
        jdbc.update("UPDATE processing_task SET updated_at='2020-01-01' WHERE user_id=?", user);
        String retryId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO processing_task(task_id,task_type,user_id,aggregate_id,idempotency_key,status,payload,updated_at) VALUES(?,'document_ingest',?,?,?,'failed',?,'2020-01-01')",
            retryId, user, document.getId(), retryId, new ObjectMapper().writeValueAsString(Map.of("file_path", locations.get(1))));
        Path oldOrphan = root.resolve(user + "/" + kb + "/" + UUID.randomUUID() + "-failed-upload.txt");
        Path freshOrphan = root.resolve(user + "/" + kb + "/" + UUID.randomUUID() + "-active-staging.txt");
        Files.writeString(oldOrphan, "failed upload");
        Files.setLastModifiedTime(oldOrphan, java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2020-01-01T00:00:00Z")));
        Files.writeString(freshOrphan, "still within grace");
        var now = java.time.Instant.now().plus(java.time.Duration.ofDays(remote ? 365 : 0));
        Files.setLastModifiedTime(freshOrphan, java.nio.file.attribute.FileTime.from(now));
        String orphanLocation = remote ? storage.persist(oldOrphan, user, kb, oldOrphan.getFileName().toString()) : oldOrphan.toString();
        Path unknown = root.resolve("operator-notes.txt");
        Files.writeString(unknown, "never manage unknown files");
        Path cache = root.resolve(".object-cache/" + "a".repeat(24) + "-copy.txt");
        Files.createDirectories(cache.getParent());
        Files.writeString(cache, "derived cache");
        var retention = new StorageRetention(jdbc, storage);
        var policy = new StorageRetention.Policy(2, 30, 30, 24, 24, 0, java.util.Set.of(locations.get(2)));
        Path recovery = Files.createDirectory(root.resolve("recovery"));
        var recoveryService = new com.mneme.service.StorageRecovery(storage);
        recoveryService.run("export", recovery);
        recoveryService.run("verify", recovery);
        var plan = retention.run(policy, false, now);
        assertThat(plan.status()).isEqualTo("planned");
        assertThat(plan.versions()).isEqualTo(6);
        assertThat(Files.exists(oldOrphan)).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document_version WHERE document_id=?", Long.class, document.getId())).isEqualTo(11);
        var failing = spy(storage);
        doThrow(new IllegalStateException("injected delete failure")).when(failing).deleteRetentionObject(any());
        assertThatThrownBy(() -> new StorageRetention(jdbc, failing).run(policy, true, now)).isInstanceOf(IllegalStateException.class);
        // Metadata committed before the failed external delete. Rerun discovers the orphan.
        var receipt = retention.run(policy, true, now);
        assertThat(receipt.versions()).isZero();
        assertThat(receipt.caches()).isGreaterThanOrEqualTo(1);
        assertThat(Files.exists(oldOrphan)).isFalse();
        assertThat(storage.originalExists(orphanLocation)).isFalse();
        assertThat(Files.exists(cache)).isFalse();
        assertThat(Files.exists(freshOrphan)).isTrue();
        assertThat(Files.readString(unknown)).isEqualTo("never manage unknown files");
        assertThat(jdbc.queryForList("SELECT version_number FROM knowledge_document_version WHERE document_id=? ORDER BY version_number", Integer.class, document.getId())).containsExactly(1, 2, 3, 10, 11);
        for (int i : List.of(0, 1, 2, 9, 10)) assertThat(storage.originalExists(locations.get(i))).isTrue();
        for (int i = 3; i < 9; i++) assertThat(storage.originalExists(locations.get(i))).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM processing_task WHERE task_id=?", String.class, retryId)).isEqualTo("failed");
        assertThat(retention.run(policy, true, now).objects()).isZero();
        recoveryService.run("restore", recovery);
        recoveryService.run("restore", recovery);
        for (String location : locations) assertThat(storage.originalExists(location)).isTrue();
        service.replaceDocument(user, document.getId(), file(100));
        assertThat(jdbc.queryForObject("SELECT MAX(version_number) FROM knowledge_document_version WHERE document_id=?", Integer.class, document.getId())).isEqualTo(12);
    }

    @Test void failedInventoryPreventsEvenMetadataPruningAndDeletedDocumentsBecomeOrphans() throws Exception {
        long user = user();
        var service = service(null, 10);
        long kb = service.createKb(user, "Deleted", "").getId();
        var document = service.uploadDocument(user, kb, file(100));
        finish(document);
        String location = jdbc.queryForObject("SELECT file_path FROM knowledge_document WHERE id=?", String.class, document.getId());
        Files.setLastModifiedTime(Path.of(location), java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2020-01-01T00:00:00Z")));
        jdbc.update("DELETE FROM knowledge_document WHERE id=?", document.getId());
        jdbc.update("UPDATE processing_task SET updated_at='2020-01-01' WHERE user_id=?", user);
        var policy = new StorageRetention.Policy(1, 1, 1, 1, 1, 1000, java.util.Set.of());
        var storage = spy(new ObjectStorageService("local", root.toString(), "", "", "", "mneme"));
        doThrow(new java.io.IOException("listing interrupted")).when(storage).retentionInventory();
        assertThatThrownBy(() -> new StorageRetention(jdbc, storage).run(policy, true, java.time.Instant.now())).isInstanceOf(java.io.IOException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM processing_task WHERE user_id=?", Long.class, user)).isEqualTo(1);
        assertThat(Files.exists(Path.of(location))).isTrue();
        var actual = new ObjectStorageService("local", root.toString(), "", "", "", "mneme");
        var receipt = new StorageRetention(jdbc, actual).run(policy, true, java.time.Instant.now());
        assertThat(receipt.objects()).isEqualTo(1);
        assertThat(receipt.tasks()).isGreaterThanOrEqualTo(1);
        assertThat(Files.exists(Path.of(location))).isFalse();
    }

    private void importKnowledgeBases(WorkspaceService workspace, long user, int count) {
        try {
            workspace.importData(user, Map.of("knowledge_bases", java.util.stream.IntStream.range(0, count)
                .mapToObj(i -> Map.of("id", i + 1, "name", "Imported " + i)).toList()));
        } catch (RuntimeException error) { throw error; }
        catch (Exception error) { throw new IllegalStateException(error); }
    }

    @Test void failureAfterVersionInsertRollsBackBytesAndRemovesFileBeforeRetry() throws Exception {
        long user = user();
        var tasks = mock(ProcessingTaskMapper.class);
        doThrow(new IllegalStateException("injected task persistence failure")).when(tasks).insert(any(ProcessingTask.class));
        var failing = service(tasks, 10);
        long kb = failing.createKb(user, "Rollback", "").getId();
        assertThatThrownBy(() -> failing.uploadDocument(user, kb, file(600 * 1024))).isInstanceOf(IllegalStateException.class);
        assertThat(used(user)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document WHERE kb_id=?", Long.class, kb)).isZero();
        try (var paths = Files.walk(root)) { assertThat(paths.filter(Files::isRegularFile).count()).isZero(); }
        service(null, 10).uploadDocument(user, kb, file(600 * 1024));
        assertThat(used(user)).isEqualTo(600L * 1024);
    }

    private List<Boolean> concurrentlyWithExistingSnapshots(Runnable first, Runnable second) throws Exception {
        var ready = new CountDownLatch(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var futures = java.util.stream.Stream.of(first, second).map(action -> pool.submit(() -> {
                try {
                    new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
                        // Deliberately establish an old MySQL RR snapshot before
                        // either request acquires the shared quota-owner lock.
                        jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document_version", Long.class);
                        ready.countDown();
                        try { assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue(); }
                        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
                        action.run();
                    });
                    return true;
                } catch (IllegalArgumentException error) {
                    assertThat(error).hasMessageContaining("配额");
                    return false;
                }
            })).toList();
            return List.of(futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
    }

    private KnowledgeService service(ProcessingTaskMapper tasks, int kbLimit) throws Exception {
        return service(tasks, kbLimit, new ObjectStorageService("local", root.toString(), "", "", "", "mneme"));
    }

    private KnowledgeService service(ProcessingTaskMapper tasks, int kbLimit, ObjectStorageService storage) throws Exception {
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(KnowledgeBaseMapper.class);
        configuration.addMapper(KnowledgeDocumentMapper.class);
        configuration.addMapper(ProcessingTaskMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var session = new SqlSessionTemplate(factory.getObject());
        var target = new KnowledgeService(session.getMapper(KnowledgeBaseMapper.class),
            session.getMapper(KnowledgeDocumentMapper.class), tasks == null ? session.getMapper(ProcessingTaskMapper.class) : tasks,
            new ObjectMapper(), jdbc, storage, quotas(kbLimit),
            new com.mneme.service.KnowledgeFileService(storage, root.toString()),
            versions(storage));
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        return (KnowledgeService) proxy.getProxy();
    }

    private com.mneme.service.KnowledgeVersionService versions(ObjectStorageService storage) {
        var target = new com.mneme.service.KnowledgeVersionService(jdbc, storage);
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        return (com.mneme.service.KnowledgeVersionService) proxy.getProxy();
    }

    @Test void versionBoundaryRequiresTheCatalogTransaction() {
        var versions = versions(mock(ObjectStorageService.class));
        var document = new KnowledgeDocument();
        document.setId(1L);
        assertThatThrownBy(() -> versions.saveVersion(document, "source", root.resolve("source")))
            .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> versions.activate(document, 1))
            .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
    }

    private KnowledgeQuotaService quotas(int kbLimit) {
        var proxy = new ProxyFactory(new KnowledgeQuotaService(jdbc, 1L, kbLimit));
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        return (KnowledgeQuotaService) proxy.getProxy();
    }

    private long user() {
        String username = "quota_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("INSERT INTO user(username,password_hash) VALUES(?, 'hash')", username);
        return jdbc.queryForObject("SELECT id FROM user WHERE username=?", Long.class, username);
    }
    private long used(long user) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(v.size_bytes),0) FROM knowledge_document_version v JOIN knowledge_document d ON d.id=v.document_id JOIN knowledge_base k ON k.id=d.kb_id WHERE k.user_id=?", Long.class, user);
    }
    private MockMultipartFile file(int bytes) {
        byte[] content = new byte[bytes]; java.util.Arrays.fill(content, (byte) 'a');
        return new MockMultipartFile("file", "notes.txt", "text/plain", content);
    }
    private void finish(KnowledgeDocument document) {
        jdbc.update("UPDATE processing_task SET status='completed' WHERE aggregate_id=? AND task_type='document_ingest'", document.getId());
        jdbc.update("UPDATE knowledge_document SET status='ready' WHERE id=?", document.getId());
    }
}
