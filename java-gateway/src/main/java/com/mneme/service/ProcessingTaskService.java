package com.mneme.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.entity.KnowledgeDocument;
import com.mneme.entity.ProcessingTask;
import com.mneme.mapper.KnowledgeDocumentMapper;
import com.mneme.mapper.ProcessingTaskMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestTemplate;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Service
public class ProcessingTaskService {
    private static final Logger log = LoggerFactory.getLogger(ProcessingTaskService.class);
    private final ProcessingTaskMapper taskMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final ObjectMapper objectMapper;
    private final RestTemplate restTemplate;
    private final MeterRegistry meterRegistry;
    private final NotificationService notificationService;
    private final JdbcTemplate jdbc;
    private final TaskLeaseService leases;
    private final PendingMemoryService pendingMemories;

    @Autowired(required = false)
    private UserSettingsService userSettings;

    @Value("${mneme.python-agent-url}")
    private String pythonAgentUrl;

    private final DocumentIngestionSaga documentIngestion;
    private final KnowledgeDeletionSaga knowledgeDeletion;
    private final TaskLifecycleService lifecycle;

    public ProcessingTaskService(
        ProcessingTaskMapper taskMapper,
        KnowledgeDocumentMapper documentMapper,
        ObjectMapper objectMapper,
        RestTemplate restTemplate,
        MeterRegistry meterRegistry,
        NotificationService notificationService,
        JdbcTemplate jdbc,
        TaskLeaseService leases,
        PendingMemoryService pendingMemories,
        DocumentIngestionSaga documentIngestion,
        KnowledgeDeletionSaga knowledgeDeletion,
        TaskLifecycleService lifecycle
    ) {
        this.taskMapper = taskMapper;
        this.documentMapper = documentMapper;
        this.objectMapper = objectMapper;
        this.restTemplate = restTemplate;
        this.meterRegistry = meterRegistry;
        this.notificationService = notificationService;
        this.jdbc = jdbc;
        this.leases = leases;
        this.pendingMemories = pendingMemories;
        this.documentIngestion = documentIngestion;
        this.knowledgeDeletion = knowledgeDeletion;
        this.lifecycle = lifecycle;
    }

    @Scheduled(fixedDelayString = "${mneme.task-poll-delay-ms:2000}")
    public void poll() {
        recoverAbandonedTasks();
        List<ProcessingTask> tasks = taskMapper.selectList(
            new LambdaQueryWrapper<ProcessingTask>()
                .in(ProcessingTask::getStatus, "pending", "retry")
                .le(ProcessingTask::getNextAttemptAt, LocalDateTime.now(java.time.ZoneOffset.UTC))
                .orderByAsc(ProcessingTask::getCreatedAt)
                .last("LIMIT 5")
        );
        for (ProcessingTask task : tasks) {
            run(task, false);
        }
    }

    private void run(ProcessingTask task, boolean cleanup) {
        if (List.of("document_ingest", "document_index_repair").contains(task.getTaskType()) && documentIngestion.ingestionActive(task)) return;
        var lease = leases.claim(TaskLeaseService.Queue.PROCESSING, task.getId(), cleanup);
        if (lease == null) return;
        try (lease) {
            lease.startHeartbeat();
            // Keep the claimed attempt, not a subsequent owner's mutable row snapshot.
            lease.write(row -> {
                task.setStatus(String.valueOf(row.get("status")));
                task.setAttemptCount(((Number) row.get("attempt_count")).intValue());
                lifecycle.record(task, "claim", task.getStatus(), Map.of("owner", lease.owner(), "fence", lease.fence()), null);
                notificationService.publish(task);
                return null;
            });
            if (cleanup) documentIngestion.finishCancelled(task, lease);
            else execute(task, lease);
        } catch (TaskLeaseService.LostLease lost) {
            log.info("任务执行权已转移: {}", task.getTaskId());
        } catch (Exception error) {
            log.warn("任务等待恢复清理: {}", task.getTaskId());
        }
    }

    private void execute(ProcessingTask task, TaskLeaseService.Lease lease) {
        try {
            lease.renew();
            if ("document_ingest".equals(task.getTaskType())) {
                documentIngestion.ingest(task, lease);
            } else if ("document_index_repair".equals(task.getTaskType())) {
                documentIngestion.repairIndex(task, lease);
            } else if ("document_delete".equals(task.getTaskType())) {
                knowledgeDeletion.deleteDocument(task, lease);
            } else if ("knowledge_base_delete".equals(task.getTaskType())) {
                knowledgeDeletion.deleteKnowledgeBase(task, lease);
            } else if ("memory_candidates".equals(task.getTaskType())) {
                storeMemoryCandidates(task, lease);
            } else if ("memory_completion".equals(task.getTaskType())) {
                completeMemory(task, lease);
            } else if ("session_delete".equals(task.getTaskType())) {
                deleteSession(task, lease);
            } else {
                throw new IllegalArgumentException("未知任务类型: " + task.getTaskType());
            }
            if ("cancelled".equals(task.getStatus()) || "cancelling".equals(task.getStatus())) return;
            if (!"completed".equals(task.getStatus()) && documentIngestion.finishCancelled(task, lease)) return;
            if ("completed".equals(task.getStatus())) {
                lifecycle.record(task, "complete", "completed", Map.of(), null);
                meterRegistry.counter("mneme.processing.tasks", "type", task.getTaskType(), "outcome", "completed").increment();
            }
        } catch (TaskLeaseService.LostLease lost) {
            log.info("任务结果因执行权转移而丢弃: {}", task.getTaskId());
        } catch (Exception error) {
            try { retryOrFail(task, lease, error); }
            catch (Exception cleanupError) { log.warn("任务等待恢复清理: {}", task.getTaskId(), cleanupError); }
        }
    }

    private void storeMemoryCandidates(ProcessingTask task, TaskLeaseService.Lease lease) {
        lease.write(row -> {
            // Every side effect is local SQL in this fenced transaction. Lock the
            // active account and canonical session so deletion cannot be undone.
            var users = jdbc.queryForList("SELECT status FROM user WHERE id=? FOR UPDATE", task.getUserId());
            var messages = users.isEmpty() || !"active".equals(users.get(0).get("status")) ? List.<Map<String, Object>>of()
                : jdbc.queryForList("""
                    SELECT m.session_id FROM chat_session s JOIN chat_message m ON m.session_id=s.id
                    WHERE s.user_id=? AND s.deletion_status='active' AND m.id=? AND m.role='assistant' AND m.status='completed' FOR UPDATE
                    """, task.getUserId(), task.getAggregateId());
            if (messages.isEmpty()) {
                jdbc.update("UPDATE processing_task SET payload=JSON_ARRAY(),error_code=NULL WHERE id=?", task.getId());
                lease.finish("cancelled", null);
                task.setStatus("cancelled");
                notificationService.publish(task);
                return null;
            }
            try {
                List<com.mneme.dto.ChatResponse.PendingMemory> candidates = objectMapper.readValue(String.valueOf(row.get("payload")),
                    objectMapper.getTypeFactory().constructCollectionType(List.class, com.mneme.dto.ChatResponse.PendingMemory.class));
                pendingMemories.store(task.getUserId(), ((Number) messages.get(0).get("session_id")).longValue(),
                    task.getAggregateId(), candidates);
            } catch (Exception error) { throw new IllegalStateException("候选记忆保存失败", error); }
            jdbc.update("UPDATE processing_task SET payload=JSON_ARRAY() WHERE id=?", task.getId());
            lifecycle.completeLocked(task, lease);
            return null;
        });
    }

    private void completeMemory(ProcessingTask task, TaskLeaseService.Lease lease) throws Exception {
        JsonNode payload = objectMapper.readTree(task.getPayload());
        com.mneme.dto.ChatStreamContract.validate("completion", objectMapper.valueToTree(Map.of("input", payload)), true);
        if (!String.valueOf(task.getUserId()).equals(payload.path("user_id").asText()))
            throw new IllegalStateException("记忆任务来源不匹配");
        if (!lease.write(row -> activeMemorySource(task, payload))) {
            cancelMemory(task, lease);
            return;
        }
        var headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        // Scheduler threads have no Servlet request context. Resolve this
        // account's current encrypted configuration, never persist its key.
        if (userSettings != null) {
            String model = userSettings.modelHeader(task.getUserId());
            if (!model.isEmpty()) headers.set("X-Mneme-Model", model);
        }
        var receipt = restTemplate.postForObject(pythonAgentUrl + "/api/v1/chat/memory/complete",
            new org.springframework.http.HttpEntity<>(payload, headers), JsonNode.class);
        if (receipt == null || !receipt.path("completed").isBoolean() || !receipt.path("completed").asBoolean()
            || !payload.path("delivery_id").asText().equals(receipt.path("delivery_id").asText())
            || !receipt.path("pending_memories").isArray())
            throw new IllegalStateException("记忆任务未通过完成核验");
        com.mneme.dto.ChatStreamContract.validate("memory", objectMapper.valueToTree(Map.of("pending", receipt.path("pending_memories"))), true);
        var candidates = objectMapper.<List<com.mneme.dto.ChatResponse.PendingMemory>>convertValue(receipt.path("pending_memories"),
            objectMapper.getTypeFactory().constructCollectionType(List.class, com.mneme.dto.ChatResponse.PendingMemory.class));
        lease.write(row -> {
            if (!activeMemorySource(task, payload) || "cancelling".equals(row.get("status"))) {
                cancelMemoryLocked(task, lease);
                return null;
            }
            pendingMemories.store(task.getUserId(), Long.valueOf(payload.path("session_id").asText()), task.getAggregateId(), candidates);
            jdbc.update("UPDATE processing_task SET payload=JSON_OBJECT() WHERE id=?", task.getId());
            lifecycle.completeLocked(task, lease);
            return null;
        });
    }

    private boolean activeMemorySource(ProcessingTask task, JsonNode payload) {
        var users = jdbc.queryForList("SELECT status FROM user WHERE id=? FOR UPDATE", task.getUserId());
        if (users.isEmpty() || !"active".equals(users.get(0).get("status"))) return false;
        return !jdbc.queryForList("""
            SELECT m.id FROM chat_session s JOIN chat_message m ON m.session_id=s.id
            WHERE s.user_id=? AND s.id=? AND s.deletion_status='active' AND m.id=?
              AND m.request_id=? AND m.content=? AND m.role='assistant' AND m.status='completed' FOR UPDATE
            """, task.getUserId(), payload.path("session_id").asText(), task.getAggregateId(), payload.path("delivery_id").asText(), payload.path("answer").asText()).isEmpty();
    }

    private void cancelMemory(ProcessingTask task, TaskLeaseService.Lease lease) {
        lease.write(row -> {
            cancelMemoryLocked(task, lease);
            return null;
        });
    }

    private void cancelMemoryLocked(ProcessingTask task, TaskLeaseService.Lease lease) {
        jdbc.update("UPDATE processing_task SET payload=JSON_OBJECT(),error_code=NULL WHERE id=?", task.getId());
        lease.finish("cancelled", null);
        task.setStatus("cancelled");
        notificationService.publish(task);
    }

    private void deleteSession(ProcessingTask task, TaskLeaseService.Lease lease) {
        // No SQL transaction spans network IO. Agent commits a permanent fence
        // before cache cleanup, so a lost lease or response is safe to replay.
        var receipt = restTemplate.exchange(pythonAgentUrl + "/api/v1/session/" + task.getAggregateId()
            + "?user_id=" + task.getUserId(), org.springframework.http.HttpMethod.DELETE, null, Map.class).getBody();
        if (receipt == null || !Boolean.TRUE.equals(receipt.get("deleted"))
            || !String.valueOf(task.getAggregateId()).equals(receipt.get("session_id")))
            throw new IllegalStateException("会话缓存清理未通过核验");
        lease.write(row -> {
            jdbc.queryForList("SELECT id FROM user WHERE id=? FOR UPDATE", Long.class, task.getUserId());
            var sessions = jdbc.queryForList("SELECT deletion_status FROM chat_session WHERE id=? AND user_id=? FOR UPDATE",
                task.getAggregateId(), task.getUserId());
            if (!sessions.isEmpty() && !"delete_pending".equals(sessions.get(0).get("deletion_status")))
                throw new IllegalStateException("会话未进入删除状态");
            jdbc.update("""
                DELETE t FROM processing_task t JOIN chat_message m ON m.id=t.aggregate_id
                JOIN chat_session s ON s.id=m.session_id
                WHERE t.task_type IN ('memory_candidates','memory_completion') AND t.user_id=? AND s.id=? AND s.user_id=?
                """, task.getUserId(), task.getAggregateId(), task.getUserId());
            Long candidates = jdbc.queryForObject("""
                SELECT COUNT(*) FROM processing_task t JOIN chat_message m ON m.id=t.aggregate_id
                WHERE t.task_type IN ('memory_candidates','memory_completion') AND t.user_id=? AND m.session_id=?
                """, Long.class, task.getUserId(), task.getAggregateId());
            if (candidates == null || candidates != 0) throw new IllegalStateException("会话候选任务仍有残留");
            jdbc.update("DELETE FROM pending_memory WHERE user_id=? AND session_id=?", task.getUserId(), task.getAggregateId());
            jdbc.update("DELETE m FROM chat_message m JOIN chat_session s ON s.id=m.session_id WHERE s.id=? AND s.user_id=?",
                task.getAggregateId(), task.getUserId());
            jdbc.update("DELETE FROM chat_session WHERE id=? AND user_id=? AND deletion_status='delete_pending'",
                task.getAggregateId(), task.getUserId());
            Long remaining = jdbc.queryForObject("SELECT COUNT(*) FROM chat_session WHERE id=? AND user_id=?", Long.class,
                task.getAggregateId(), task.getUserId());
            if (remaining == null || remaining != 0) throw new IllegalStateException("会话清理后仍有残留");
            Long messages = jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE session_id=?", Long.class, task.getAggregateId());
            Long pending = jdbc.queryForObject("SELECT COUNT(*) FROM pending_memory WHERE user_id=? AND session_id=?", Long.class,
                task.getUserId(), task.getAggregateId());
            if (messages == null || messages != 0 || pending == null || pending != 0)
                throw new IllegalStateException("会话消息或候选记忆仍有残留");
            lifecycle.completeLocked(task, lease);
            return null;
        });
    }

    private void retryOrFail(ProcessingTask task, TaskLeaseService.Lease lease, Exception error) {
        if (documentIngestion.finishCancelled(task, lease)) return;
        boolean updated = lease.write(row -> {
            if (!"processing".equals(row.get("status"))) return false;
            retryOrFailLocked(task, lease, error);
            return true;
        });
        if (!updated) documentIngestion.finishCancelled(task, lease);
    }

    private void retryOrFailLocked(ProcessingTask task, TaskLeaseService.Lease lease, Exception error) {
        var retry = TaskRetryPolicy.decide(error, task.getAttemptCount() == null ? 0 : task.getAttemptCount(),
            task.getMaxAttempts() == null ? 3 : task.getMaxAttempts(), 300, java.time.Instant.now());
        // SQL exceptions may embed bound memory text; persist only a fixed diagnosis.
        if ("memory_candidates".equals(task.getTaskType())) error = new IllegalStateException("候选记忆保存失败，请重试任务");
        if ("memory_completion".equals(task.getTaskType())) error = new IllegalStateException("记忆处理失败，回答已保留；请检查服务配置后重试任务");
        if ("session_delete".equals(task.getTaskType())) error = new IllegalStateException("会话清理未完成，请修复服务后重试任务");
        if (retry.rateLimited()) error = new IllegalStateException(TaskRetryPolicy.RATE_LIMIT_MESSAGE);
        int attempts = retry.attempts();
        boolean exhausted = retry.exhausted();
        task.setAttemptCount(attempts);
        task.setStatus(exhausted ? "failed" : "retry");
        task.setNextAttemptAt(LocalDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(retry.delaySeconds()));
        task.setLockedAt(null);
        task.setLockedBy(null);
        task.setErrorCode(retry.rateLimited() ? "RATE_LIMITED" : error.getClass().getSimpleName());
        task.setErrorMessage(error.getMessage());
        jdbc.update("UPDATE processing_task SET attempt_count=?,next_attempt_at=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(6)),error_code=?"
            + " WHERE id=? AND owner_token=? AND lease_fence=?", attempts, retry.delaySeconds(),
            task.getErrorCode(), task.getId(), lease.owner(), lease.fence());
        lease.finish(task.getStatus(), error.getMessage());
        lifecycle.record(task, "retry_or_fail", task.getStatus(), Map.of("attempts", attempts), error);
        meterRegistry.counter(
            "mneme.processing.tasks", "type", task.getTaskType(), "outcome", exhausted ? "failed" : "retry"
        ).increment();
        if ("document_ingest".equals(task.getTaskType())) {
            KnowledgeDocument document = documentMapper.selectById(task.getAggregateId());
            if (document != null && task.getTaskId().equals(document.getParseTaskId())) {
                document.setStatus(exhausted ? "failed" : "parsing");
                document.setErrorMessage(error.getMessage());
                documentMapper.updateById(document);
            }
        }
        if ("document_delete".equals(task.getTaskType())) {
            KnowledgeDocument document = documentMapper.selectById(task.getAggregateId());
            if (document != null) {
                document.setStatus("delete_failed");
                document.setErrorMessage(error.getMessage());
                documentMapper.updateById(document);
            }
        }
        if ("document_index_repair".equals(task.getTaskType())) {
            KnowledgeDocument document = documentMapper.selectById(task.getAggregateId());
            if (document != null && task.getTaskId().equals(document.getParseTaskId())) {
                document.setStatus("index_pending");
                document.setErrorMessage("向量索引可用，词法索引待修复；请在任务中心重试");
                documentMapper.updateById(document);
            }
        }
        if (retry.rateLimited()) log.info("任务等待限流恢复: taskId={}, delaySeconds={}", task.getTaskId(), retry.delaySeconds());
        else log.warn("任务执行失败: taskId={}, attempt={}/{}", task.getTaskId(), attempts, task.getMaxAttempts(), error);
        notificationService.publish(task);
    }

    private void recoverAbandonedTasks() {
        leases.recover(TaskLeaseService.Queue.PROCESSING);
        List<ProcessingTask> cancelled = taskMapper.selectList(new LambdaQueryWrapper<ProcessingTask>()
            .eq(ProcessingTask::getStatus, "cancelling")
            .last("AND (owner_token IS NULL OR lease_until<=UTC_TIMESTAMP(6)) LIMIT 10"));
        for (ProcessingTask task : cancelled) {
            run(task, true);
        }
    }

}
