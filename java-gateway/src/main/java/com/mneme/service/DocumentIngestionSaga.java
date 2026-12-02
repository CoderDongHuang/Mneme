package com.mneme.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.dto.internal.IngestionRequest;
import com.mneme.dto.internal.IngestionResult;
import com.mneme.entity.KnowledgeDocument;
import com.mneme.entity.ProcessingTask;
import com.mneme.mapper.KnowledgeDocumentMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

@Service
public class DocumentIngestionSaga {
    private final KnowledgeDocumentMapper documentMapper;
    private final ObjectMapper objectMapper;
    private final RestTemplate restTemplate;
    private final JdbcTemplate jdbc;
    private final ObjectStorageService storage;
    private final NotificationService notificationService;
    private final TaskLifecycleService lifecycle;
    private final String pythonAgentUrl;
    @Autowired(required = false)
    private org.springframework.data.redis.core.StringRedisTemplate cancellationRedis;

    public DocumentIngestionSaga(KnowledgeDocumentMapper documentMapper, ObjectMapper objectMapper,
        RestTemplate restTemplate, JdbcTemplate jdbc, ObjectStorageService storage,
        NotificationService notificationService, TaskLifecycleService lifecycle,
        @Value("${mneme.python-agent-url}") String pythonAgentUrl) {
        this.documentMapper = documentMapper;
        this.objectMapper = objectMapper;
        this.restTemplate = restTemplate;
        this.jdbc = jdbc;
        this.storage = storage;
        this.notificationService = notificationService;
        this.lifecycle = lifecycle;
        this.pythonAgentUrl = pythonAgentUrl;
    }

    public void ingest(ProcessingTask task, TaskLeaseService.Lease lease) throws Exception {
        JsonNode payload = objectMapper.readTree(task.getPayload());
        Path localFile = storage.materialize(payload.path("file_path").asText());
        lease.renew();
        Long generation = lease.write(row -> {
            // Cancellation preserves ownership. Hand it to cleanup instead of
            // abandoning this live owner until its five-minute lease expires.
            if ("cancelling".equals(row.get("status"))) return null;
            KnowledgeDocument document = documentMapper.selectForUpdate(task.getAggregateId());
            if (document == null || !java.util.Objects.equals(document.getParseTaskId(), task.getTaskId())
                || "deleting".equals(document.getStatus())) throw new IllegalStateException("文档已变更，拒绝解析");
            long next = Math.addExact(document.getIndexGeneration(), 1);
            if (documentMapper.advanceGeneration(task.getAggregateId(), document.getIndexGeneration()) != 1)
                throw new IllegalStateException("解析代已变化，拒绝分配");
            lifecycle.record(task, "source_ready", "processing", Map.of("index_generation", next), null);
            return next;
        });
        if (generation == null) {
            finishCancelled(task, lease);
            return;
        }
        IngestionRequest request = new IngestionRequest(
            payload.path("user_id").asText(),
            payload.path("kb_id").asText(),
            localFile.toString(),
            payload.path("document_id").asText(), task.getTaskId(), payload.path("source_name").asText(null), generation
        );
        IngestionResult result = restTemplate.postForObject(
            pythonAgentUrl + "/api/v1/knowledge/internal/ingest", request, IngestionResult.class
        );
        if (finishCancelled(task, lease)) return;
        if (result == null || !("done".equals(result.status()) || "partial".equals(result.status()))) {
            throw new IllegalStateException("Python Agent 未完成解析任务");
        }
        boolean persisted = lease.write(row -> {
            if (!"processing".equals(row.get("status"))) return false;
            try { persistIngestion(task, result, lease); }
            catch (TaskLeaseService.LostLease lost) { throw lost; }
            catch (Exception error) { throw new IllegalStateException(error); }
            return true;
        });
        if (!persisted) finishCancelled(task, lease);
    }

    private void persistIngestion(ProcessingTask task, IngestionResult result, TaskLeaseService.Lease lease) throws Exception {
        KnowledgeDocument document = documentMapper.selectForUpdate(task.getAggregateId());
        if (document == null) throw new IllegalStateException("文档已删除，拒绝发布索引");
        if (!java.util.Objects.equals(document.getParseTaskId(), task.getTaskId()) || "deleting".equals(document.getStatus())
            || !("doc_" + task.getAggregateId()).equals(result.documentId())) {
            throw new IllegalStateException("文档已转入其他解析任务，拒绝覆盖结果");
        }
        Map<String, Object> report = result.report() == null ? Map.of() : result.report();
        Object rawGeneration = report.get("index_generation");
        if (!(rawGeneration instanceof Number) || new java.math.BigDecimal(rawGeneration.toString()).longValueExact() != document.getIndexGeneration())
            throw new IllegalStateException("解析代不匹配，拒绝旧 worker 结果");
        lifecycle.record(task, "index_ready", "processing", Map.of("chunks", result.chunks(), "index_generation", document.getIndexGeneration()), null);
        boolean indexPending = report.containsKey("vector_index_version") &&
            (!java.util.Objects.equals(report.get("vector_index_version"), report.get("lexical_index_version"))
            || !"ready".equals(report.get("index_status")));
        boolean partial = "partial".equals(result.status());
        document.setStatus(indexPending ? "index_pending" : partial ? "partial" : "ready");
        document.setChunkCount(result.chunks());
        document.setErrorMessage(indexPending ? "向量索引可用，词法索引待修复" : partial ? "部分页面或解析步骤未完成，请查看解析报告后重试" : null);
        document.setParseReport(objectMapper.writeValueAsString(report));
        documentMapper.updateById(document);
        Object hash = report.get("content_sha256");
        if (hash != null) jdbc.update("UPDATE knowledge_document_version SET parse_report=? WHERE document_id=? AND sha256=?",
            document.getParseReport(), document.getId(), String.valueOf(hash));
        // Publish document readiness and task completion under the same cancellation lock.
        lifecycle.completeLocked(task, lease);
    }

    public void repairIndex(ProcessingTask task, TaskLeaseService.Lease lease) throws Exception {
        JsonNode payload = objectMapper.readTree(task.getPayload());
        String expected = payload.path("expected_version").asText();
        IngestionResult result = restTemplate.postForObject(pythonAgentUrl + "/api/v1/knowledge/internal/reconcile-index",
            Map.of("user_id", payload.path("user_id").asText(), "kb_id", payload.path("kb_id").asText(),
                "document_id", payload.path("document_id").asText(), "task_id", task.getTaskId(), "expected_version", expected),
            IngestionResult.class);
        if (result == null || !"done".equals(result.status()) || result.report() == null
            || !expected.equals(result.report().get("vector_index_version"))
            || !expected.equals(result.report().get("lexical_index_version"))
            || !"ready".equals(result.report().get("index_status"))) {
            throw new IllegalStateException("词法索引修复未通过版本核验");
        }
        lease.write(row -> {
            if (!"processing".equals(row.get("status"))) throw new TaskLeaseService.LostLease();
            KnowledgeDocument document = documentMapper.selectById(task.getAggregateId());
            if (document == null || !task.getTaskId().equals(document.getParseTaskId()))
                throw new IllegalStateException("文档已变更，拒绝覆盖索引状态");
            try {
                var report = objectMapper.readValue(document.getParseReport(), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                if (!expected.equals(report.get("vector_index_version"))) throw new IllegalStateException("文档索引版本已变化");
                report.putAll(result.report());
                report.remove("index_error");
                boolean partial = report.get("warnings") instanceof List<?> warnings && !warnings.isEmpty();
                report.put("status", partial ? "partial" : "done");
                persistIngestion(task, new IngestionResult(partial ? "partial" : "done", result.documentId(), result.chunks(), report), lease);
            } catch (TaskLeaseService.LostLease lost) { throw lost; }
            catch (Exception error) { throw new IllegalStateException(error); }
            return null;
        });
    }

    public boolean finishCancelled(ProcessingTask task, TaskLeaseService.Lease lease) {
        if (!"document_ingest".equals(task.getTaskType()) || task.getTaskId() == null) return false;
        String status = lease.write(row -> String.valueOf(row.get("status")));
        if (!"cancelling".equals(status)) return false;
        task.setStatus("cancelling");
        if (ingestionActive(task)) {
            // Python still owns its writes. Keep cancelling, but allow the next
            // scheduler tick to acquire cleanup as soon as Python drains.
            lease.deferCancellation();
            return true;
        }
        try {
            JsonNode payload = objectMapper.readTree(task.getPayload());
            restTemplate.delete(pythonAgentUrl + "/api/v1/knowledge/internal/cancelled-documents/" + payload.path("document_id").asText()
                + "?user_id=" + payload.path("user_id").asText() + "&kb_id=" + payload.path("kb_id").asText());
            lease.write(row -> {
                jdbc.update("UPDATE knowledge_document SET status='failed',chunk_count=0,error_message='任务已由用户取消' WHERE id=? AND parse_task_id=?", task.getAggregateId(), task.getTaskId());
                lease.finish("cancelled", null);
                lifecycle.record(task, "cancel", "cancelled", Map.of(), null);
                task.setStatus("cancelled");
                notificationService.publish(task);
                return null;
            });
            task.setStatus("cancelled");
            return true;
        } catch (TaskLeaseService.LostLease lost) { throw lost;
        } catch (Exception error) {
            throw new IllegalStateException("取消后的索引清理尚未完成", error);
        }
    }

    public boolean ingestionActive(ProcessingTask task) {
        return cancellationRedis != null && Boolean.TRUE.equals(cancellationRedis.hasKey(
            "mneme:ingestion:active:" + task.getUserId() + ":" + task.getTaskId()));
    }

}
