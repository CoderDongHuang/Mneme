package com.mneme.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mneme.entity.KnowledgeDocument;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class WorkspaceService {
    private static final int IMPORT_MAX_ITEMS = 10_000;
    private static final int IMPORT_MAX_TEXT_LENGTH = 1_000_000;
    private static final long ARCHIVE_MAX_BYTES = ArchiveWorkspace.MAX_COMPRESSED_BYTES;
    private static final int ARCHIVE_MAX_ENTRIES = 500;
    private static final long ARCHIVE_MAX_UNCOMPRESSED_BYTES = 200L * 1024 * 1024;
    private static final int ARCHIVE_MAX_ENTRY_BYTES = 20 * 1024 * 1024;
    private static final Pattern KEY_POINT_SPLIT = Pattern.compile("[。！？!?；;\\n]");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RestTemplate restTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private OperationLogService operationLog;

    @Autowired(required = false)
    private ObjectStorageService objectStorage;

    @Autowired(required = false)
    private KnowledgeService knowledgeService;
    @Autowired(required = false)
    private org.springframework.data.redis.core.StringRedisTemplate cancellationRedis;

    @Value("${mneme.file-storage-path:./data/files}")
    private String fileStoragePath;

    @Value("${mneme.python-agent-url}")
    private String pythonAgentUrl;

    public WorkspaceService(JdbcTemplate jdbc, ObjectMapper mapper, RestTemplate restTemplate) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.restTemplate = restTemplate;
    }

    public Map<String, Object> preview(Long userId, Long documentId) throws Exception {
        return preview(userId, documentId, null);
    }

    public Map<String, Object> preview(Long userId, Long documentId, String sha256) throws Exception {
        Map<String, Object> document = one("""
            SELECT d.id,d.kb_id,d.file_name,d.file_path,d.status,d.chunk_count,d.parse_report
            FROM knowledge_document d JOIN knowledge_base k ON k.id=d.kb_id
            WHERE d.id=? AND k.user_id=? AND k.status='active'
            """, documentId, userId);
        requireReadable(document);
        applyVersion(document, documentId, sha256);
        Path path = checkedDocumentPath(document);
        String fileName = String.valueOf(document.get("file_name"));
        String extension = fileName.contains(".") ? fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase() : "";
        String content;
        if (List.of("txt", "md", "csv", "html").contains(extension) && Files.isRegularFile(path)) {
            byte[] bytes = Files.readAllBytes(path);
            content = new String(bytes, 0, Math.min(bytes.length, 250_000), StandardCharsets.UTF_8);
        } else {
            content = "该格式使用语义片段定位。请从回答引用或检索调试器查看对应页码、章节和片段。";
        }
        Map<String, Object> publicDocument = new LinkedHashMap<>(document);
        publicDocument.remove("file_path");
        publicDocument.remove("parse_report");
        return Map.of(
            "document", publicDocument,
            "content", content,
            "extension", extension,
            "parse_report", parseReport(userId, document)
        );
    }

    private Object parseReport(Long userId, Map<String, Object> document) {
        try {
            if (document.get("parse_report") != null) {
                return mapper.readValue(String.valueOf(document.get("parse_report")), Map.class);
            }
            if (document.containsKey("sha256")) return Map.of("pages", List.of(), "status", "historical_report_unavailable");
            String documentId = "doc_" + document.get("id");
            String url = UriComponentsBuilder.fromUriString(pythonAgentUrl + "/api/v1/knowledge/admin/documents/" + documentId + "/report")
                .queryParam("user_id", userId)
                .queryParam("kb_id", document.get("kb_id"))
                .build().encode().toUriString();
            @SuppressWarnings("unchecked") Map<String, Object> result = restTemplate.getForObject(url, Map.class);
            return result == null ? Map.of("pages", List.of()) : result;
        } catch (Exception ignored) {
            return Map.of("pages", List.of(), "status", "unavailable");
        }
    }

    public Path documentPath(Long userId, Long documentId) {
        return documentPath(userId, documentId, null);
    }

    public Path documentPath(Long userId, Long documentId, String sha256) {
        Map<String, Object> document = one("""
            SELECT d.file_path,d.status FROM knowledge_document d JOIN knowledge_base k ON k.id=d.kb_id
            WHERE d.id=? AND k.user_id=? AND k.status='active'
            """, documentId, userId);
        requireReadable(document);
        applyVersion(document, documentId, sha256);
        return checkedDocumentPath(document);
    }

    private void requireReadable(Map<String, Object> document) {
        if (List.of("deleting", "delete_failed").contains(String.valueOf(document.get("status"))))
            throw new IllegalArgumentException("文档已删除或正在删除，原文不可访问");
    }

    private void applyVersion(Map<String, Object> document, Long id, String sha256) {
        if (sha256 == null || sha256.isBlank()) return;
        if (!sha256.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("文档版本哈希无效");
        List<Map<String, Object>> versions = rows("SELECT file_name,file_path,sha256,version_number,parse_report FROM knowledge_document_version WHERE document_id=? AND sha256=? ORDER BY version_number DESC LIMIT 1", id, sha256);
        if (versions.isEmpty()) throw new IllegalArgumentException("引用对应的历史版本已不可用");
        document.putAll(versions.get(0));
    }

    public byte[] pageImage(Long userId, Long id, String sha256, int page) {
        if (page < 1 || page > 10000) throw new IllegalArgumentException("页码无效");
        Path path = documentPath(userId, id, sha256);
        if (!path.getFileName().toString().toLowerCase().endsWith(".pdf")) throw new IllegalArgumentException("区域预览仅适用于 PDF");
        return restTemplate.postForObject(pythonAgentUrl + "/api/v1/knowledge/internal/page-image",
            Map.of("file_path", path.toString(), "page", page), byte[].class);
    }

    private Path checkedDocumentPath(Map<String, Object> document) {
        return checkedStoragePath(String.valueOf(document.get("file_path")), true);
    }

    private Path checkedStoragePath(String rawPath, boolean requireRegularFile) {
        if (rawPath.startsWith("s3://")) {
            if (objectStorage == null) throw new IllegalArgumentException("对象存储服务不可用");
            return objectStorage.materialize(rawPath);
        }
        Path root = Path.of(fileStoragePath).toAbsolutePath().normalize();
        Path path = Path.of(rawPath).toAbsolutePath().normalize();
        if (!path.startsWith(root)
            || (requireRegularFile && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
            throw new IllegalArgumentException("文档原文件不存在或路径无效");
        }
        Path current = root;
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("文档原文件不存在或路径无效");
            }
        }
        return path;
    }

    public List<Map<String, Object>> tasks(Long userId) {
        return rows("""
            SELECT t.id,t.task_id,t.task_type,t.aggregate_id,t.status,t.attempt_count,t.max_attempts,
                   t.error_code,t.error_message,t.created_at,t.updated_at,t.next_attempt_at,t.cleanup_report,d.file_name
            FROM processing_task t LEFT JOIN knowledge_document d ON d.id=t.aggregate_id
              AND t.task_type IN ('document_ingest','document_delete','document_index_repair')
            WHERE t.user_id=? ORDER BY t.created_at DESC LIMIT 100
            """, userId);
    }

    @Transactional
    public Map<String, Object> retryTask(Long userId, String taskId) {
        List<Map<String, Object>> owned = rows("SELECT status,task_type,aggregate_id FROM processing_task WHERE user_id=? AND task_id=? FOR UPDATE", userId, taskId);
        if (owned.isEmpty() || !List.of("failed", "retry", "cancelled").contains(String.valueOf(owned.get(0).get("status")))) {
            throw new IllegalArgumentException("任务不存在或当前状态不可重试");
        }
        if (List.of("memory_candidates", "memory_completion").contains(String.valueOf(owned.get(0).get("task_type")))) {
            if ("cancelled".equals(owned.get(0).get("status")) || rows("""
                SELECT m.id FROM user u JOIN chat_session s ON s.user_id=u.id JOIN chat_message m ON m.session_id=s.id
                WHERE u.id=? AND u.status='active' AND s.deletion_status='active' AND m.id=? AND m.status='completed' FOR UPDATE
                """, userId, owned.get(0).get("aggregate_id")).isEmpty())
                throw new IllegalArgumentException("来源会话或账号已不可用，不能重试记忆任务");
        }
        if ("session_delete".equals(owned.get(0).get("task_type"))) {
            if ("cancelled".equals(owned.get(0).get("status")) || rows("""
                SELECT s.id FROM user u JOIN chat_session s ON s.user_id=u.id
                WHERE u.id=? AND u.status='active' AND s.id=? AND s.deletion_status='delete_pending' FOR UPDATE
                """, userId, owned.get(0).get("aggregate_id")).isEmpty())
                throw new IllegalArgumentException("账号或删除中的会话已不可用，不能重试清理任务");
        }
        if (cancellationRedis != null && Boolean.TRUE.equals(cancellationRedis.hasKey("mneme:ingestion:active:" + userId + ":" + taskId))) {
            throw new IllegalArgumentException("上一次解析尚未退出，请稍后重试");
        }
        if (List.of("document_ingest", "document_index_repair").contains(String.valueOf(owned.get(0).get("task_type")))) {
            List<Map<String, Object>> parents = rows("SELECT k.id,k.status FROM knowledge_base k JOIN knowledge_document d ON d.kb_id=k.id WHERE d.id=? AND k.user_id=? FOR UPDATE", owned.get(0).get("aggregate_id"), userId);
            if (parents.isEmpty() || !"active".equals(parents.get(0).get("status"))) throw new IllegalArgumentException("知识库正在删除或不可用");
            List<Map<String, Object>> documents = rows("SELECT parse_task_id,status FROM knowledge_document WHERE id=? FOR UPDATE", owned.get(0).get("aggregate_id"));
            if (documents.isEmpty() || !taskId.equals(documents.get(0).get("parse_task_id"))
                || List.of("deleting", "delete_failed").contains(String.valueOf(documents.get(0).get("status")))) {
                throw new IllegalArgumentException("文档已变更，不能重试旧解析任务");
            }
        }
        if ("cancelled".equals(owned.get(0).get("status"))) {
            // A cancelled worker may still arrive late. Keep its cancellation tombstone
            // and give the retry a new identity so it can never resume that request.
            String nextId = "task_" + java.util.UUID.randomUUID().toString().replace("-", "");
            jdbc.update("""
                INSERT INTO processing_task(task_id,user_id,task_type,aggregate_id,idempotency_key,payload,status,attempt_count,max_attempts,next_attempt_at)
                SELECT ?,user_id,task_type,aggregate_id,?,payload,'retry',0,max_attempts,NOW()
                FROM processing_task WHERE user_id=? AND task_id=?
                """, nextId, "retry:" + nextId, userId, taskId);
            jdbc.update("UPDATE knowledge_document SET parse_task_id=?,status='parsing',error_message=NULL WHERE id=? AND parse_task_id=?",
                nextId, owned.get(0).get("aggregate_id"), taskId);
            return Map.of("task_id", nextId, "status", "retry");
        }
        int updated = jdbc.update("""
            UPDATE processing_task SET status='retry',attempt_count=0,next_attempt_at=NOW(),
              locked_at=NULL,locked_by=NULL,error_code=NULL,error_message=NULL
            WHERE user_id=? AND task_id=? AND status IN ('failed','retry','cancelled')
            """, userId, taskId);
        if (updated == 0) throw new IllegalArgumentException("任务不存在或当前状态不可重试");
        jdbc.update("""
            UPDATE knowledge_document d JOIN processing_task t ON t.aggregate_id=d.id
            SET d.status=CASE WHEN t.task_type='document_delete' THEN 'deleting'
                WHEN t.task_type='document_index_repair' THEN 'index_repairing' ELSE 'parsing' END,
                d.error_message=NULL WHERE t.user_id=? AND t.task_id=?
                AND t.task_type IN ('document_ingest','document_index_repair','document_delete')
            """, userId, taskId);
        return Map.of("task_id", taskId, "status", "retry");
    }

    @Transactional
    public Map<String, Object> cancelTask(Long userId, String taskId) {
        // Lock the same row used by worker completion: cancellation cannot race a completed commit.
        List<Map<String, Object>> owned = rows("SELECT status FROM processing_task WHERE user_id=? AND task_id=? AND task_type='document_ingest' FOR UPDATE", userId, taskId);
        if (owned.isEmpty()) throw new IllegalArgumentException("解析任务不存在");
        String status = String.valueOf(owned.get(0).get("status"));
        if (List.of("cancelling", "cancelled").contains(status)) return Map.of("task_id", taskId, "status", status);
        if (!List.of("pending", "retry", "processing").contains(status)) throw new IllegalArgumentException("任务已经完成，不能再取消");
        if (cancellationRedis == null) throw new IllegalStateException("取消服务不可用，请稍后重试");
        cancellationRedis.opsForValue().set("mneme:ingestion:cancel:" + userId + ":" + taskId, "1", java.time.Duration.ofDays(7));
        if ("processing".equals(status) || Boolean.TRUE.equals(cancellationRedis.hasKey("mneme:ingestion:active:" + userId + ":" + taskId))) {
            if (cancellationRedis == null) throw new IllegalStateException("取消服务不可用，请稍后重试");
            jdbc.update("UPDATE processing_task SET status='cancelling' WHERE user_id=? AND task_id=? AND status IN ('pending','retry','processing')", userId, taskId);
            return Map.of("task_id", taskId, "status", "cancelling");
        }
        int updated = jdbc.update("""
            UPDATE processing_task SET status='cancelled',locked_at=NULL,locked_by=NULL
            WHERE user_id=? AND task_id=? AND task_type='document_ingest'
              AND status IN ('pending','retry')
            """, userId, taskId);
        if (updated != 1) throw new IllegalArgumentException("任务已经完成，不能再取消");
        jdbc.update("""
            UPDATE knowledge_document d JOIN processing_task t ON t.aggregate_id=d.id
            JOIN knowledge_base k ON k.id=d.kb_id
            SET d.status='failed',d.error_message='任务已由用户取消'
            WHERE t.user_id=? AND t.task_id=? AND k.user_id=? AND d.parse_task_id=t.task_id
            """, userId, taskId, userId);
        return Map.of("task_id", taskId, "status", "cancelled");
    }

    public Map<String, Object> debugRetrieval(Long userId, Long kbId, String query, int topK) {
        return debugRetrieval(userId, kbId, query, topK, null);
    }

    public Map<String, Object> debugRetrieval(Long userId, Long kbId, String query, int topK, List<String> scope) {
        requireKb(userId, kbId);
        if (scope != null && scope.isEmpty()) return Map.of("query", query, "chunks", List.of(), "document_ids", scope);
        var builder = UriComponentsBuilder.fromUriString(pythonAgentUrl + "/api/v1/knowledge/search")
            .queryParam("user_id", userId).queryParam("kb_id", kbId)
            .queryParam("query", query).queryParam("top_k", Math.max(1, Math.min(topK, 20)));
        if (scope != null) builder.queryParam("document_ids", scope.toArray());
        String url = builder.build().encode().toUriString();
        @SuppressWarnings("unchecked") Map<String, Object> result = restTemplate.getForObject(url, Map.class);
        return result == null ? Map.of("query", query, "chunks", List.of()) : result;
    }

    public List<Map<String, Object>> plans(Long userId) {
        return rows("SELECT * FROM learning_plan WHERE user_id=? ORDER BY status,created_at DESC", userId);
    }

    public Map<String, Object> metrics(Long userId) {
        long planTotal = count("SELECT COUNT(*) FROM learning_plan WHERE user_id=?", userId);
        long planCompleted = count(
            "SELECT COUNT(*) FROM learning_plan WHERE user_id=? AND status='completed'", userId);
        long reviewTotal = count("SELECT COUNT(*) FROM review_card WHERE user_id=?", userId);
        long reviewCompleted = count(
            "SELECT COUNT(*) FROM review_card WHERE user_id=? AND review_count>0", userId);
        long reviewDue = count(
            "SELECT COUNT(*) FROM review_card WHERE user_id=? AND due_at<=NOW()", userId);
        long quizTotal = count("SELECT COUNT(*) FROM knowledge_quiz WHERE user_id=?", userId);
        long attemptTotal = count("SELECT COUNT(*) FROM quiz_attempt WHERE user_id=?", userId);
        long mistakeCards = count(
            "SELECT COUNT(*) FROM review_card WHERE user_id=? AND origin='quiz_mistake'", userId);
        long pendingWeakPoints = count(
            "SELECT COUNT(*) FROM pending_memory WHERE user_id=? AND category='weak_point' AND status='pending'",
            userId);
        Map<String, Object> planMetrics = new LinkedHashMap<>();
        planMetrics.put("total", planTotal);
        planMetrics.put("completed", planCompleted);
        planMetrics.put("completion_rate", ratio(planCompleted, planTotal));
        Map<String, Object> reviewMetrics = new LinkedHashMap<>();
        reviewMetrics.put("total", reviewTotal);
        reviewMetrics.put("reviewed", reviewCompleted);
        reviewMetrics.put("due", reviewDue);
        reviewMetrics.put("average_interval_days", average(
            "SELECT AVG(interval_days) FROM review_card WHERE user_id=?", userId));
        Map<String, Object> quizMetrics = new LinkedHashMap<>();
        quizMetrics.put("total", quizTotal);
        quizMetrics.put("attempts", attemptTotal);
        quizMetrics.put("average_score", average(
            "SELECT AVG(score) FROM quiz_attempt WHERE user_id=?", userId));
        Map<String, Object> mistakeMetrics = new LinkedHashMap<>();
        mistakeMetrics.put("cards_created", mistakeCards);
        mistakeMetrics.put("conversion_rate_proxy", ratio(mistakeCards, attemptTotal));
        mistakeMetrics.put("pending_weak_points", pendingWeakPoints);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("plans", planMetrics);
        result.put("reviews", reviewMetrics);
        result.put("quizzes", quizMetrics);
        result.put("mistakes", mistakeMetrics);
        result.put("learning_effect", learningEffectMetrics(userId));
        saveMetricSnapshot(userId, planMetrics, reviewMetrics, quizMetrics, mistakeMetrics);
        result.put("history", metricHistory(userId, 30));
        return result;
    }

    public List<Map<String, Object>> learningOutcomes(Long userId, int limit) {
        return rows("SELECT id,event_type,topic,score,success,source_id,created_at FROM learning_outcome_event WHERE user_id=? ORDER BY created_at DESC LIMIT ?", userId, Math.max(1, Math.min(limit, 200)));
    }

    private Map<String, Object> learningEffectMetrics(Long userId) {
        List<Map<String, Object>> events = new ArrayList<>(rows("""
            SELECT score,success,created_at FROM learning_outcome_event FORCE INDEX (idx_learning_outcome_user_time)
            WHERE user_id=? AND created_at>=DATE_SUB(NOW(), INTERVAL 90 DAY)
            ORDER BY created_at DESC,id DESC LIMIT 10001
            """, userId));
        boolean sampleLimited = events.size() > 10000;
        if (sampleLimited) events.remove(events.size() - 1);
        java.util.Collections.reverse(events);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("window_days", 90);
        result.put("sample_limit", 10000);
        result.put("sample_limited", sampleLimited);
        if (events.isEmpty()) {
            result.putAll(Map.of("observations", 0, "status", "insufficient_data", "signal", "observed_outcome"));
            return result;
        }
        double average = events.stream().mapToDouble(item -> ((Number) item.get("score")).doubleValue()).average().orElse(0);
        int split = Math.max(1, events.size() / 2);
        double early = events.subList(0, split).stream().mapToDouble(item -> ((Number) item.get("score")).doubleValue()).average().orElse(0);
        double recent = events.subList(split, events.size()).stream().mapToDouble(item -> ((Number) item.get("score")).doubleValue()).average().orElse(early);
        long successful = events.stream().filter(item -> Boolean.TRUE.equals(item.get("success")) || "1".equals(String.valueOf(item.get("success")))).count();
        double retention = successful / (double) events.size();
        double multiplier = retention < 0.6 ? 0.8 : retention > 0.85 ? 1.15 : 1.0;
        result.putAll(Map.of(
            "observations", events.size(),
            "average_score", Math.round(average * 100.0) / 100.0,
            "early_score", Math.round(early * 100.0) / 100.0,
            "recent_score", Math.round(recent * 100.0) / 100.0,
            "score_delta", Math.round((recent - early) * 100.0) / 100.0,
            "retention_rate", Math.round(retention * 10000.0) / 10000.0,
            "review_interval_multiplier", multiplier,
            "signal", "observed_outcome",
            "status", events.size() < 4 ? "early_signal" : "calibrated"
        ));
        return result;
    }

    public List<Map<String, Object>> metricHistory(Long userId, int days) {
        int window = Math.max(7, Math.min(days, 365));
        return rows("""
            SELECT snapshot_date,plan_completion_rate,review_due,reviewed_total,
                   average_interval_days,quiz_average_score,quiz_attempts,
                   mistake_cards,pending_weak_points
            FROM learning_metric_snapshot
            WHERE user_id=? AND snapshot_date>=DATE_SUB(CURRENT_DATE, INTERVAL ? DAY)
            ORDER BY snapshot_date ASC
            """, userId, window - 1);
    }

    private void saveMetricSnapshot(
        Long userId,
        Map<String, Object> plans,
        Map<String, Object> reviews,
        Map<String, Object> quizzes,
        Map<String, Object> mistakes
    ) {
        if (count("""
            SELECT COUNT(*) FROM learning_metric_snapshot
            WHERE user_id=? AND snapshot_date=CURRENT_DATE
              AND updated_at>DATE_SUB(NOW(), INTERVAL 5 MINUTE)
            """, userId) > 0) return;
        jdbc.update("""
            INSERT INTO learning_metric_snapshot(
              user_id,snapshot_date,plan_completion_rate,review_due,reviewed_total,
              average_interval_days,quiz_average_score,quiz_attempts,mistake_cards,pending_weak_points)
            VALUES(?,CURRENT_DATE,?,?,?,?,?,?,?,?)
            ON DUPLICATE KEY UPDATE
              plan_completion_rate=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),VALUES(plan_completion_rate),plan_completion_rate),
              review_due=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),VALUES(review_due),review_due),
              reviewed_total=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),VALUES(reviewed_total),reviewed_total),
              average_interval_days=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),VALUES(average_interval_days),average_interval_days),
              quiz_average_score=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),VALUES(quiz_average_score),quiz_average_score),
              quiz_attempts=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),VALUES(quiz_attempts),quiz_attempts),
              mistake_cards=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),VALUES(mistake_cards),mistake_cards),
              pending_weak_points=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),VALUES(pending_weak_points),pending_weak_points),
              updated_at=IF(updated_at<=DATE_SUB(NOW(), INTERVAL 5 MINUTE),NOW(),updated_at)
            """,
            userId,
            plans.get("completion_rate"), reviews.get("due"), reviews.get("reviewed"),
            reviews.get("average_interval_days"), quizzes.get("average_score"), quizzes.get("attempts"),
            mistakes.get("cards_created"), mistakes.get("pending_weak_points"));
    }

    @Transactional
    public Map<String, Object> createPlan(Long userId, Map<String, Object> body) {
        String title = required(body, "title");
        String goal = required(body, "goal");
        List<Map<String,Object>> cards = mapper.convertValue(body.getOrDefault("cards", List.of()), new TypeReference<>() {});
        if (cards.size() > 100) throw new IllegalArgumentException("一次最多添加 100 张复习卡");
        for (var card : cards) {
            if (required(card, "prompt").length() > 10000 || required(card, "answer").length() > 10000)
                throw new IllegalArgumentException("复习卡内容过长");
        }
        LocalDate target = body.get("target_date") == null || String.valueOf(body.get("target_date")).isBlank()
            ? null : LocalDate.parse(String.valueOf(body.get("target_date")));
        jdbc.update("INSERT INTO learning_plan(user_id,title,goal,target_date) VALUES(?,?,?,?)",
            userId, title, goal, target == null ? null : Date.valueOf(target));
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        for (var card : cards) {
            jdbc.update("INSERT INTO review_card(user_id,plan_id,prompt,answer,due_at,origin,topic) VALUES(?,?,?,?,?,?,?)",
                userId, id, required(card, "prompt"), required(card, "answer"),
                Timestamp.from(java.time.Instant.now()), "user", abbreviate(goal, 200));
        }
        return one("SELECT * FROM learning_plan WHERE id=? AND user_id=?", id, userId);
    }

    public List<Map<String, Object>> reviews(Long userId) {
        return rows("SELECT * FROM review_card WHERE user_id=? ORDER BY due_at ASC", userId);
    }

    @Transactional
    public Map<String, Object> review(Long userId, Long cardId, int rating) {
        Map<String, Object> card = one("SELECT * FROM review_card WHERE id=? AND user_id=?", cardId, userId);
        int oldInterval = ((Number) card.get("interval_days")).intValue();
        double oldEase = ((Number) card.get("ease_factor")).doubleValue();
        int normalized = Math.max(0, Math.min(rating, 5));
        String topic = String.valueOf(card.getOrDefault("topic", ""));
        double outcomeMultiplier = reviewIntervalMultiplier(userId, topic);
        int interval = normalized < 3 ? 1 : Math.max(1, (int) Math.round(oldInterval * oldEase * outcomeMultiplier));
        double ease = Math.max(1.3, oldEase + (0.1 - (5 - normalized) * (0.08 + (5 - normalized) * 0.02)));
        jdbc.update("""
            UPDATE review_card SET interval_days=?,ease_factor=?,due_at=?,last_rating=?,review_count=review_count+1
            WHERE id=? AND user_id=?
            """, interval, ease, Timestamp.from(java.time.Instant.now().plus(interval, java.time.temporal.ChronoUnit.DAYS)), normalized, cardId, userId);
        jdbc.update("INSERT INTO learning_outcome_event(user_id,event_type,topic,score,success,source_id) SELECT ?,?,?,?,?,id FROM review_card WHERE id=? AND user_id=?",
            userId, "review", topic, normalized * 20.0, normalized >= 3, cardId, userId);
        return one("SELECT * FROM review_card WHERE id=?", cardId);
    }

    public List<Map<String, Object>> quizzes(Long userId) {
        return rows("SELECT id,kb_id,title,topic,questions_json,generation_json,created_at FROM knowledge_quiz WHERE user_id=? ORDER BY created_at DESC", userId)
            .stream().map(this::publicQuiz).toList();
    }

    private Map<String, Object> publicQuiz(Map<String, Object> quiz) {
        var result = new LinkedHashMap<>(quiz);
        try {
            result.remove("generation_json");
            result.put("generation", quizGeneration(quiz.get("generation_json")));
            List<Map<String,Object>> questions = mapper.readValue(jsonText(quiz.get("questions_json")), new TypeReference<>() {});
            List<Map<String,Object>> publicQuestions = new ArrayList<>();
            for (var question : questions) {
                var item = new LinkedHashMap<String,Object>();
                for (String field : List.of("id", "type", "prompt", "options", "hint")) {
                    if (question.containsKey(field)) item.put(field, question.get(field));
                }
                publicQuestions.add(item);
            }
            result.put("questions_json", mapper.writeValueAsString(publicQuestions));
        } catch (Exception error) { throw new IllegalStateException("测验题目无法读取"); }
        return result;
    }

    public Map<String,Object> quizDraft(Long userId, Long quizId) {
        one("SELECT id FROM knowledge_quiz WHERE id=? AND user_id=?", quizId, userId);
        var drafts = rows("SELECT answers_json,current_question,updated_at FROM quiz_draft WHERE user_id=? AND quiz_id=?", userId, quizId);
        return drafts.isEmpty() ? Map.of("answers_json", "[]", "current_question", 0) : drafts.get(0);
    }

    public Map<String,Object> saveQuizDraft(Long userId, Long quizId, Map<String,Object> body) throws Exception {
        var quiz = one("SELECT questions_json FROM knowledge_quiz WHERE id=? AND user_id=?", quizId, userId);
        int count = mapper.readTree(jsonText(quiz.get("questions_json"))).size();
        List<String> answers = mapper.convertValue(body.getOrDefault("answers", List.of()), new TypeReference<>() {});
        int current = Integer.parseInt(String.valueOf(body.getOrDefault("current_question", 0)));
        if (answers.size() > count || answers.stream().anyMatch(answer -> answer == null || answer.length() > 10000)
            || current < 0 || current >= Math.max(1, count)) throw new IllegalArgumentException("测验草稿无效");
        jdbc.update("INSERT INTO quiz_draft(user_id,quiz_id,answers_json,current_question) VALUES(?,?,CAST(? AS JSON),?) ON DUPLICATE KEY UPDATE answers_json=VALUES(answers_json),current_question=VALUES(current_question)", userId, quizId, mapper.writeValueAsString(answers), current);
        return quizDraft(userId, quizId);
    }

    public List<Map<String,Object>> quizAttempts(Long userId, Long quizId) {
        one("SELECT id FROM knowledge_quiz WHERE id=? AND user_id=?", quizId, userId);
        return rows("SELECT id,answers_json,score,raw_score,feedback_json,created_at FROM quiz_attempt WHERE user_id=? AND quiz_id=? ORDER BY created_at DESC LIMIT 50", userId, quizId);
    }

    public Map<String,Object> reportQuestion(Long userId, Long quizId, Map<String,Object> body) throws Exception {
        var quiz = one("SELECT questions_json FROM knowledge_quiz WHERE id=? AND user_id=?", quizId, userId);
        int count = mapper.readTree(jsonText(quiz.get("questions_json"))).size();
        int question = Integer.parseInt(String.valueOf(body.getOrDefault("question", -1)));
        String reason = required(body, "reason");
        if (question < 0 || question >= count || reason.length() > 2000) throw new IllegalArgumentException("题目反馈无效");
        jdbc.update("INSERT INTO quiz_question_report(user_id,quiz_id,question_number,reason) VALUES(?,?,?,?)", userId, quizId, question, reason);
        return Map.of("status", "recorded");
    }

    public Map<String, Object> generateQuiz(Long userId, Map<String, Object> body) throws Exception {
        Long kbId = Long.valueOf(String.valueOf(body.get("kb_id")));
        String topic = required(body, "topic");
        Map<String, Object> result = debugRetrieval(userId, kbId, topic, 3);
        List<Map<String, Object>> chunks = mapper.convertValue(result.getOrDefault("chunks", List.of()), new TypeReference<>() {});
        if (chunks.isEmpty()) {
            List<Map<String, Object>> documents = rows("""
                SELECT d.id FROM knowledge_document d JOIN knowledge_base k ON k.id=d.kb_id
                WHERE d.kb_id=? AND k.user_id=? AND d.status='ready' ORDER BY d.created_at DESC LIMIT 1
                """, kbId, userId);
            if (documents.isEmpty()) throw new IllegalArgumentException("该资料库暂无可用于生成测验的内容");
            Map<String, Object> fallback = preview(userId, ((Number) documents.get(0).get("id")).longValue());
            String content = String.valueOf(fallback.getOrDefault("content", "")).trim();
            if (content.isBlank()) throw new IllegalArgumentException("该资料库暂无可用于生成测验的文本内容");
            @SuppressWarnings("unchecked") Map<String, Object> document = (Map<String, Object>) fallback.get("document");
            chunks = List.of(Map.of(
                "content", content,
                "score", 0,
                "metadata", Map.of("source", document.get("file_name"), "page", 1, "section", "原文回退")
            ));
        }
        QuizGeneration generated = generateQuestions(userId, topic, chunks);
        String title = topic + " · 知识测验";
        String questionsJson = mapper.writeValueAsString(generated.questions());
        String generationJson = mapper.writeValueAsString(generationMetadata(generated.source(), generated.errorCode()));
        Map<String, Object> saved = new TransactionTemplate(transactionManager).execute(status -> {
            one("SELECT id FROM user WHERE id=? AND status='active' FOR UPDATE", userId);
            one("SELECT id FROM knowledge_base WHERE id=? AND user_id=? AND status='active' FOR UPDATE", kbId, userId);
            jdbc.update("INSERT INTO knowledge_quiz(user_id,kb_id,title,topic,questions_json,generation_json) VALUES(?,?,?,?,CAST(? AS JSON),CAST(? AS JSON))",
                userId, kbId, title, topic, questionsJson, generationJson);
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            return one("SELECT * FROM knowledge_quiz WHERE id=? AND user_id=?", id, userId);
        });
        return publicQuiz(saved);
    }

    @Transactional
    public Map<String, Object> submitQuiz(Long userId, Long quizId, Map<String, Object> body) throws Exception {
        Map<String, Object> quiz = one("SELECT * FROM knowledge_quiz WHERE id=? AND user_id=? FOR UPDATE", quizId, userId);
        String requestId = String.valueOf(body.getOrDefault("request_id", UUID.randomUUID().toString()));
        if (!requestId.matches("[A-Za-z0-9_-]{8,64}")) throw new IllegalArgumentException("无效提交编号");
        var previous = rows("SELECT answers_json,score,raw_score,feedback_json FROM quiz_attempt WHERE user_id=? AND quiz_id=? AND request_id=?", userId, quizId, requestId);
        if (!previous.isEmpty()) {
            var attempt = previous.get(0);
            String answersJson = mapper.writeValueAsString(body.getOrDefault("answers", List.of()));
            if (!mapper.readTree(jsonText(attempt.get("answers_json"))).equals(mapper.readTree(answersJson)))
                throw new IllegalArgumentException("提交编号已用于不同答案");
            return Map.of("score", attempt.get("score"), "raw_score", attempt.get("raw_score"),
                "feedback", mapper.readValue(jsonText(attempt.get("feedback_json")), List.class));
        }
        List<Map<String, Object>> questions = mapper.readValue(jsonText(quiz.get("questions_json")), new TypeReference<>() {});
        List<String> answers = mapper.convertValue(body.getOrDefault("answers", List.of()), new TypeReference<>() {});
        if (answers.size() > questions.size() || answers.stream().anyMatch(answer -> answer == null || answer.length() > 10000))
            throw new IllegalArgumentException("测验答案无效");
        List<Map<String, Object>> feedback = new ArrayList<>();
        int correct = 0;
        for (int index = 0; index < questions.size(); index++) {
            String expected = String.valueOf(questions.get(index).get("answer"));
            String actual = index < answers.size() ? answers.get(index).trim() : "";
            Map<String, Object> question = questions.get(index);
            List<String> keyPoints = stringList(question.get("key_points"));
            int covered = "short".equals(question.get("type")) ? countCoveredKeyPoints(actual, keyPoints) : 0;
            boolean ok = "short".equals(question.get("type"))
                ? !keyPoints.isEmpty() && covered >= Math.max(1, (keyPoints.size() + 1) / 2)
                : expected.equals(actual);
            if (ok) correct++;
            Map<String, Object> itemFeedback = new LinkedHashMap<>();
            itemFeedback.put("question_id", index + 1);
            itemFeedback.put("correct", ok);
            List<String> options = stringList(question.get("options"));
            String displayAnswer = expected;
            if ("choice".equals(question.get("type")) && expected.matches("\\d+") && Integer.parseInt(expected) < options.size())
                displayAnswer = options.get(Integer.parseInt(expected));
            itemFeedback.put("expected", displayAnswer);
            itemFeedback.put("covered_key_points", covered);
            itemFeedback.put("key_point_count", keyPoints.size());
            itemFeedback.put("evidence", question.getOrDefault("evidence", expected));
            itemFeedback.put("source", question.getOrDefault("source", Map.of()));
            feedback.add(itemFeedback);
            if (!ok) createMistakeReview(userId, String.valueOf(question.get("prompt")), displayAnswer, String.valueOf(quiz.get("topic")));
        }
        int score = questions.isEmpty() ? 0 : correct * 100 / questions.size();
        int calibratedScore = Math.max(0, Math.min(100, (int) Math.round(score + quizCalibrationBias(userId, String.valueOf(quiz.get("topic"))))));
        jdbc.update("INSERT INTO quiz_attempt(quiz_id,user_id,answers_json,score,feedback_json,request_id,raw_score) VALUES(?,?,CAST(? AS JSON),?,CAST(? AS JSON),?,?)",
            quizId, userId, mapper.writeValueAsString(answers), calibratedScore, mapper.writeValueAsString(feedback), requestId, score);
        jdbc.update("INSERT INTO learning_outcome_event(user_id,event_type,topic,score,success,source_id) VALUES(?,?,?,?,?,?)",
            userId, "quiz", String.valueOf(quiz.get("topic")), score, score >= 70, quizId);
        jdbc.update("DELETE FROM quiz_draft WHERE user_id=? AND quiz_id=?", userId, quizId);
        return Map.of("score", calibratedScore, "raw_score", score, "feedback", feedback);
    }

    public List<Map<String, Object>> branches(Long userId) {
        return rows("""
            SELECT b.*,s.title AS source_title,bs.title AS branch_title FROM chat_branch b
            JOIN chat_session s ON s.id=b.source_session_id JOIN chat_session bs ON bs.id=b.branch_session_id
            WHERE b.user_id=? ORDER BY b.created_at DESC
            """, userId);
    }

    @Transactional
    public Map<String, Object> createBranch(Long userId, Map<String, Object> body) {
        Long sourceSessionId = Long.valueOf(String.valueOf(body.get("source_session_id")));
        Long sourceMessageId = body.get("source_message_id") == null ? null : Long.valueOf(String.valueOf(body.get("source_message_id")));
        String label = required(body, "label");
        // Serialize snapshots of one source session to avoid MySQL INSERT ... SELECT deadlocks.
        one("SELECT id FROM chat_session WHERE id=? AND user_id=? FOR UPDATE", sourceSessionId, userId);
        if (sourceMessageId != null) {
            one("SELECT id FROM chat_message WHERE id=? AND session_id=?", sourceMessageId, sourceSessionId);
        }
        jdbc.update("INSERT INTO chat_session(user_id,title) VALUES(?,?)", userId, label);
        Long branchSessionId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        String copySql = """
            INSERT INTO chat_message(session_id,request_id,role,content,status,error_code,sources_json,created_at)
            SELECT ?,NULL,role,content,status,error_code,sources_json,created_at FROM chat_message
            WHERE session_id=? %s ORDER BY created_at
            """.formatted(sourceMessageId == null ? "" : "AND id <= ?");
        if (sourceMessageId == null) jdbc.update(copySql, branchSessionId, sourceSessionId);
        else jdbc.update(copySql, branchSessionId, sourceSessionId, sourceMessageId);
        jdbc.update("INSERT INTO chat_branch(user_id,source_session_id,source_message_id,branch_session_id,label) VALUES(?,?,?,?,?)",
            userId, sourceSessionId, sourceMessageId, branchSessionId, label);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return one("SELECT * FROM chat_branch WHERE id=?", id);
    }

    public Map<String, Object> compareBranch(Long userId, Long branchId) {
        Map<String, Object> branch = one("SELECT * FROM chat_branch WHERE id=? AND user_id=?", branchId, userId);
        return Map.of(
            "branch", branch,
            "source_messages", rows("SELECT id,role,content,created_at FROM chat_message WHERE session_id=? ORDER BY created_at", branch.get("source_session_id")),
            "branch_messages", rows("SELECT id,role,content,created_at FROM chat_message WHERE session_id=? ORDER BY created_at", branch.get("branch_session_id"))
        );
    }

    public Map<String, Object> exportData(Long userId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("schema", "mneme.workspace");
        data.put("version", 2);
        data.put("exported_at", LocalDateTime.now(java.time.ZoneOffset.UTC).toString());
        data.put("knowledge_bases", rows("SELECT id,name,description,status,created_at FROM knowledge_base WHERE user_id=?", userId));
        data.put("sessions", rows("SELECT id,title,created_at,updated_at FROM chat_session WHERE user_id=?", userId));
        data.put("messages", rows("SELECT m.id,m.session_id,m.role,m.content,m.status,m.sources_json,m.created_at FROM chat_message m JOIN chat_session s ON s.id=m.session_id WHERE s.user_id=?", userId));
        data.put("plans", plans(userId));
        data.put("reviews", reviews(userId));
        data.put("quizzes", rows("SELECT id,kb_id,title,topic,questions_json,generation_json,created_at FROM knowledge_quiz WHERE user_id=? ORDER BY created_at DESC", userId));
        data.put("quiz_attempts", rows("SELECT a.id,a.quiz_id,a.answers_json,a.score,a.feedback_json,a.created_at FROM quiz_attempt a WHERE a.user_id=? ORDER BY a.created_at", userId));
        data.put("learning_outcomes", rows("SELECT event_type,topic,score,success,created_at FROM learning_outcome_event WHERE user_id=? ORDER BY created_at", userId));
        data.put("rag_feedback", rows("SELECT message_id,outcome,citation_rating,reason,note,updated_at FROM rag_quality_feedback WHERE user_id=? ORDER BY updated_at", userId));
        data.put("branches", branches(userId));
        data.put("scope", Map.of("relational_data", true, "original_files", false, "vector_index", false));
        return data;
    }

    public byte[] exportArchive(Long userId) throws Exception {
        try (ArchiveWorkspace archive = prepareArchive(userId)) {
            return Files.readAllBytes(archive.archivePath());
        }
    }

    public ArchiveWorkspace prepareArchive(Long userId) throws Exception {
        String operationId = operationId();
        ArchiveWorkspace archive = ArchiveWorkspace.open();
        try {
            record(operationId, userId, "workspace_archive_export", null, "start", "started", Map.of(), null);
            buildArchive(userId, operationId, archive);
            return archive;
        } catch (Exception error) {
            try { archive.close(); } catch (Exception cleanup) { error.addSuppressed(cleanup); }
            record(operationId, userId, "workspace_archive_export", null, "complete", "failed", Map.of(), error);
            throw error;
        }
    }

    private void buildArchive(Long userId, String operationId, ArchiveWorkspace archive) throws Exception {
        Map<String, Object> workspace = exportData(userId);
        workspace.put("documents", rows("""
            SELECT d.id,d.kb_id,d.file_name,d.file_path,d.status,d.chunk_count,d.created_at,d.updated_at
            FROM knowledge_document d JOIN knowledge_base k ON k.id=d.kb_id WHERE k.user_id=?
            """, userId));
        @SuppressWarnings("unchecked") List<Map<String, Object>> documents = (List<Map<String, Object>>) workspace.get("documents");
        List<Map<String, Object>> manifestDocuments = new ArrayList<>();
        workspace.put("documents", manifestDocuments);
        workspace.put("scope", Map.of("relational_data", true, "original_files", true, "vector_index", false));
        if (documents.size() + 1 > ARCHIVE_MAX_ENTRIES) {
            throw new IllegalArgumentException("归档包文件数量超限");
        }
        try (ZipOutputStream zip = new ZipOutputStream(archive.archiveOutput())) {
            long total = 0;
            for (Map<String, Object> document : documents) {
                String name = safeArchiveName(String.valueOf(document.get("file_name")));
                zip.putNextEntry(new ZipEntry("files/" + document.get("id") + "/" + name));
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long fileSize = 0;
                String location = String.valueOf(document.getOrDefault("file_path", ""));
                try (var input = archiveOriginal(location, document.get("id"), name)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                        fileSize += read;
                        total += read;
                        if (fileSize > ARCHIVE_MAX_ENTRY_BYTES) {
                            throw new IllegalArgumentException("归档文件超过单文件大小限制: " + name);
                        }
                        if (total > ARCHIVE_MAX_UNCOMPRESSED_BYTES) {
                            throw new IllegalArgumentException("归档包解压大小超限");
                        }
                        digest.update(buffer, 0, read);
                        zip.write(buffer, 0, read);
                    }
                } catch (IllegalArgumentException error) {
                    throw error;
                } catch (Exception error) {
                    throw new IllegalArgumentException("归档原文件读取失败（文档 " + document.get("id") + "）: " + name, error);
                }
                zip.closeEntry();
                Map<String, Object> manifest = new LinkedHashMap<>(document);
                manifest.remove("file_path");
                manifest.put("sha256", java.util.HexFormat.of().formatHex(digest.digest()));
                manifestDocuments.add(manifest);
            }
            byte[] workspaceJson = mapper.writeValueAsBytes(workspace);
            if (workspaceJson.length > ARCHIVE_MAX_ENTRY_BYTES) {
                throw new IllegalArgumentException("工作区数据超过归档单文件大小限制");
            }
            if (total + workspaceJson.length > ARCHIVE_MAX_UNCOMPRESSED_BYTES) {
                throw new IllegalArgumentException("归档包解压大小超限");
            }
            zip.putNextEntry(new ZipEntry("workspace.json"));
            zip.write(workspaceJson);
            zip.closeEntry();
        }
        record(operationId, userId, "workspace_archive_export", null, "complete", "completed",
            Map.of("bytes", Files.size(archive.archivePath()), "documents", manifestDocuments.size()), null);
    }

    private java.io.InputStream archiveOriginal(String location, Object documentId, String name) {
        try {
            if (location.startsWith("s3://")) {
                if (objectStorage == null) throw new IllegalArgumentException("对象存储服务不可用");
                return objectStorage.openOriginal(location);
            }
            return Files.newInputStream(checkedStoragePath(location, true));
        } catch (Exception error) {
            throw new IllegalArgumentException("归档原文件读取失败（文档 " + documentId + "）: " + name, error);
        }
    }

    private record VerifiedArchive(Map<String, Object> workspace, Map<String, Path> files, int entries) { }

    private VerifiedArchive verifyPersonalArchive(ArchiveWorkspace archive) throws Exception {
        if (Files.size(archive.archivePath()) == 0 || Files.size(archive.archivePath()) > ARCHIVE_MAX_BYTES) {
            throw new IllegalArgumentException("归档包大小必须在 1B 至 50MB 之间");
        }
        try (var input = Files.newInputStream(archive.archivePath())) {
            if (input.read() != 'P' || input.read() != 'K' || Files.size(archive.archivePath()) < 4) {
                throw new IllegalArgumentException("归档包不是有效的 ZIP 文件");
            }
        }
        byte[] workspaceJson = null;
        Map<String, Path> archivedFiles = new LinkedHashMap<>();
        int entries = 0;
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive.archivePath()))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > ARCHIVE_MAX_ENTRIES) throw new IllegalArgumentException("归档包文件数量超限");
                validateArchiveEntry(entry);
                Path content = archive.newEntry();
                byte[] buffer = new byte[8192];
                int read;
                long entryTotal = 0;
                try (var output = Files.newOutputStream(content)) {
                    while ((read = zip.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                        entryTotal += read;
                        total += read;
                        if (entryTotal > ARCHIVE_MAX_ENTRY_BYTES || total > ARCHIVE_MAX_UNCOMPRESSED_BYTES) {
                            throw new IllegalArgumentException("归档包解压大小超限");
                        }
                        output.write(buffer, 0, read);
                    }
                }
                if ("workspace.json".equals(entry.getName())) {
                    if (workspaceJson != null) throw new IllegalArgumentException("归档包包含重复的 workspace.json");
                    workspaceJson = Files.readAllBytes(content);
                } else if (archivedFiles.put(entry.getName(), content) != null) {
                    throw new IllegalArgumentException("归档包包含重复文件: " + entry.getName());
                }
                zip.closeEntry();
            }
        } catch (java.util.zip.ZipException error) {
            throw new IllegalArgumentException("归档包不是有效的 ZIP 文件", error);
        }
        if (workspaceJson == null) throw new IllegalArgumentException("归档包缺少 workspace.json");
        Map<String, Object> workspace = mapper.readValue(workspaceJson, new TypeReference<>() {});
        int version = integer(workspace.getOrDefault("version", 1), 1);
        if (version < 1 || version > 2 || (version == 2 && !"mneme.workspace".equals(workspace.get("schema")))) {
            throw new IllegalArgumentException("归档版本或 schema 不兼容");
        }
        java.util.Set<String> expected = new java.util.HashSet<>();
        java.util.Set<Long> kbIds = new java.util.HashSet<>();
        for (Map<String, Object> kb : items(workspace, "knowledge_bases")) kbIds.add(longValue(kb.get("id")));
        for (Map<String, Object> document : items(workspace, "documents")) {
            String name = safeArchiveName(limited(document, "file_name", "file", 255));
            String entry = "files/" + longValue(document.get("id")) + "/" + name;
            if (!expected.add(entry)) throw new IllegalArgumentException("清单包含重复文档");
            if (!kbIds.contains(longValue(document.get("kb_id")))) throw new IllegalArgumentException("归档文档引用了不存在的资料库");
            Path content = archivedFiles.get(entry);
            if (content != null && !sha256(content).equals(String.valueOf(document.get("sha256")).toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException("归档文件完整性校验失败: " + name);
            }
        }
        if (!expected.containsAll(archivedFiles.keySet())) throw new IllegalArgumentException("归档包包含未在清单登记的文件");
        return new VerifiedArchive(workspace, archivedFiles, entries);
    }

    private Map<String, Object> selectArchiveScope(Map<String, Object> source, String scope) {
        if (!List.of("all", "knowledge", "conversations", "learning").contains(scope)) throw new IllegalArgumentException("无效恢复范围");
        Map<String, Object> selected = new LinkedHashMap<>(source);
        Map<String, List<String>> groups = Map.of(
            "knowledge", List.of("knowledge_bases", "documents"),
            "conversations", List.of("sessions", "messages", "branches"),
            "learning", List.of("plans", "reviews", "quizzes", "quiz_attempts", "learning_outcomes"));
        groups.forEach((group, keys) -> {
            if (!scope.equals("all") && !scope.equals(group)) keys.forEach(key -> selected.put(key, List.of()));
        });
        // Quizzes retain their original library relationship in a new, empty library.
        if (scope.equals("learning")) selected.put("knowledge_bases", source.getOrDefault("knowledge_bases", List.of()));
        return selected;
    }

    public Map<String, Object> previewArchive(Long userId, byte[] archive, String scope) throws Exception {
        return previewArchive(userId, new ByteArrayInputStream(archive), scope);
    }

    public Map<String, Object> previewArchive(Long userId, java.io.InputStream input, String scope) throws Exception {
        try (ArchiveWorkspace archive = ArchiveWorkspace.open()) {
            archive.stage(input);
            return previewArchive(userId, archive, scope);
        }
    }

    private Map<String, Object> previewArchive(Long userId, ArchiveWorkspace archive, String scope) throws Exception {
        VerifiedArchive verified = verifyPersonalArchive(archive);
        Map<String, Object> workspace = selectArchiveScope(verified.workspace(), scope);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String key : List.of("knowledge_bases", "documents", "sessions", "messages", "branches", "plans", "reviews", "quizzes", "quiz_attempts", "learning_outcomes")) {
            counts.put(key, items(workspace, key).size());
        }
        List<String> existing = rows("SELECT name FROM knowledge_base WHERE user_id=?", userId).stream().map(row -> String.valueOf(row.get("name"))).toList();
        List<String> collisions = items(workspace, "knowledge_bases").stream().map(row -> String.valueOf(row.get("name"))).filter(existing::contains).distinct().toList();
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("sha256", sha256(archive.archivePath()));
        preview.put("bytes", Files.size(archive.archivePath()));
        preview.put("version", workspace.getOrDefault("version", 1));
        preview.put("created_at", workspace.getOrDefault("exported_at", "unknown"));
        preview.put("encrypted", false);
        preview.put("compatible", true);
        preview.put("scope", scope);
        preview.put("counts", counts);
        preview.put("missing_files", items(verified.workspace(), "documents").size() - verified.files().size());
        preview.put("same_name_libraries", collisions);
        preview.put("mode", "additive");
        preview.put("overwritten", 0);
        return preview;
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> importArchive(Long userId, byte[] archive) throws Exception {
        return importArchive(userId, archive, "all", null);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> importArchive(Long userId, byte[] archive, String scope, String digest) throws Exception {
        return importArchive(userId, new ByteArrayInputStream(archive), scope, digest);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> importArchive(Long userId, java.io.InputStream input, String scope, String digest) throws Exception {
        try (ArchiveWorkspace archive = ArchiveWorkspace.open()) {
            archive.stage(input);
            return restoreArchive(userId, archive, scope, digest);
        }
    }

    private Map<String, Object> restoreArchive(Long userId, ArchiveWorkspace archive, String scope, String digest) throws Exception {
        VerifiedArchive verified = verifyPersonalArchive(archive);
        if (digest != null && !sha256(archive.archivePath()).equals(digest)) throw new IllegalArgumentException("归档与预览不一致，请重新验证");
        Map<String, Object> workspace = selectArchiveScope(verified.workspace(), scope);
        Map<String, Path> archivedFiles = scope.equals("all") || scope.equals("knowledge") ? verified.files() : Map.of();
        int entries = verified.entries();
        String operationId = operationId();
        record(operationId, userId, "workspace_archive_import", null, "verified", "started", Map.of("bytes", Files.size(archive.archivePath()), "scope", scope), null);
        ImportOutcome outcome = importDataInternal(userId, workspace);
        Map<String, Integer> restored = restoreArchivedDocuments(
            userId, items(workspace, "documents"), archivedFiles, outcome.knowledgeBaseIds());
        boolean complete = restored.get("skipped") == 0;
        Map<String, Object> result = Map.of(
            "status", "imported",
            "workspace", outcome.response(),
            "original_files", complete ? "restored" : "partial",
            "documents", restored,
            "message", complete
                ? "归档已导入；原始文件已恢复并加入索引重建队列"
                : "归档已导入；可用原始文件已恢复，缺失文件已跳过"
        );
        record(operationId, userId, "workspace_archive_import", null, "complete", "completed",
            Map.of("entries", entries, "restored_documents", restored.get("restored")), null);
        return result;
    }

    private Map<String, Integer> restoreArchivedDocuments(
        Long userId,
        List<Map<String, Object>> manifests,
        Map<String, Path> archivedFiles,
        Map<Long, Long> knowledgeBaseIds
    ) throws Exception {
        List<ArchivedDocument> pending = new ArrayList<>();
        Map<String, Boolean> expectedEntries = new HashMap<>();
        int skipped = 0;
        for (Map<String, Object> manifest : manifests) {
            long oldDocumentId = longValue(manifest.get("id"));
            Long newKbId = knowledgeBaseIds.get(longValue(manifest.get("kb_id")));
            String fileName = safeArchiveName(limited(manifest, "file_name", "file", 255));
            String entryName = "files/" + oldDocumentId + "/" + fileName;
            expectedEntries.put(entryName, true);
            Path content = archivedFiles.get(entryName);
            if (content == null) {
                skipped++;
                continue;
            }
            if (newKbId == null) throw new IllegalArgumentException("归档文档引用了不存在的资料库");
            String expectedHash = limited(manifest, "sha256", "", 64).toLowerCase();
            String actualHash = sha256(content);
            if (!expectedHash.matches("[0-9a-f]{64}") || !expectedHash.equals(actualHash)) {
                throw new IllegalArgumentException("归档文件完整性校验失败: " + fileName);
            }
            pending.add(new ArchivedDocument(newKbId, fileName, content));
        }
        for (String entry : archivedFiles.keySet()) {
            if (!expectedEntries.containsKey(entry)) {
                throw new IllegalArgumentException("归档包包含未在清单登记的文件: " + entry);
            }
        }
        if (!pending.isEmpty() && knowledgeService == null) {
            throw new IllegalStateException("文档恢复服务不可用");
        }
        List<KnowledgeDocument> importedDocuments = new ArrayList<>();
        try {
            for (ArchivedDocument document : pending) {
                importedDocuments.add(knowledgeService.importArchivedDocument(
                    userId, document.knowledgeBaseId(), document.fileName(), Files.readAllBytes(document.content())));
            }
        } catch (Exception error) {
            for (KnowledgeDocument document : importedDocuments) {
                try { knowledgeService.discardImportedDocument(document); }
                catch (Exception ignored) { }
            }
            throw error;
        }
        return Map.of("restored", pending.size(), "skipped", skipped);
    }

    public List<Map<String, Object>> operationLogs(Long userId, int limit) {
        if (operationLog == null) return List.of();
        return operationLog.list(userId, limit);
    }

    private void validateArchiveEntry(ZipEntry entry) {
        String name = entry.getName().replace('\\', '/');
        Path normalized = Path.of(name).normalize();
        String normalizedName = normalized.toString().replace('\\', '/');
        if (entry.isDirectory() || name.startsWith("/") || name.matches("^[A-Za-z]:.*")
            || normalized.isAbsolute() || normalized.startsWith("..") || !normalizedName.equals(name)) {
            throw new IllegalArgumentException("归档包包含非法路径: " + name);
        }
        if (!name.equals("workspace.json") && !name.startsWith("files/")) {
            throw new IllegalArgumentException("归档包包含未知文件: " + name);
        }
    }

    private String safeArchiveName(String fileName) {
        String clean = Path.of(fileName == null ? "file" : fileName).getFileName().toString();
        clean = clean.replaceAll("[^\\p{L}\\p{N}._-]", "_");
        return clean.isBlank() ? "file" : clean;
    }

    private String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                digest.update(buffer, 0, read);
            }
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> importData(Long userId, Map<String, Object> payload) throws Exception {
        return importDataInternal(userId, payload).response();
    }

    private ImportOutcome importDataInternal(Long userId, Map<String, Object> payload) throws Exception {
        int version = integer(payload.getOrDefault("version", 1), 1);
        if (version < 1 || version > 2) throw new IllegalArgumentException("不支持的导出版本: " + version);
        if (version == 2 && !"mneme.workspace".equals(payload.get("schema"))) {
            throw new IllegalArgumentException("导入文件 schema 不正确");
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<Long, Long> kbIds = importKnowledgeBases(userId, items(payload, "knowledge_bases"), counts);
        Map<Long, Long> sessionIds = importSessions(userId, items(payload, "sessions"), counts);
        Map<Long, Long> messageIds = importMessages(items(payload, "messages"), sessionIds, counts);
        Map<Long, Long> planIds = importPlans(userId, items(payload, "plans"), counts);
        importReviews(userId, items(payload, "reviews"), planIds, counts);
        Map<Long, Long> quizIds = importQuizzes(userId, items(payload, "quizzes"), kbIds, counts);
        importAttempts(userId, items(payload, "quiz_attempts"), quizIds, counts);
        importLearningOutcomes(userId, items(payload, "learning_outcomes"), counts);
        importBranches(userId, items(payload, "branches"), sessionIds, messageIds, counts);
        Map<String, Object> response = Map.of(
            "status", "imported", "version", version, "counts", counts);
        return new ImportOutcome(response, kbIds);
    }

    private record ImportOutcome(Map<String, Object> response, Map<Long, Long> knowledgeBaseIds) { }
    private record ArchivedDocument(Long knowledgeBaseId, String fileName, Path content) { }

    private void validateQuestion(Map<String, Object> question) {
        String type = String.valueOf(question.get("type"));
        if (!List.of("choice", "short").contains(type) || required(question, "prompt").length() > 500) {
            throw new IllegalArgumentException("生成的题目结构不合法");
        }
        if ("choice".equals(type) && stringList(question.get("options")).size() < 2) {
            throw new IllegalArgumentException("选择题至少需要两个选项");
        }
        String answer = required(question, "answer");
        required(question, "evidence");
        if (stringList(question.get("key_points")).isEmpty()
            || ("choice".equals(type) && (!answer.matches("[0-5]")
                || Integer.parseInt(answer) >= stringList(question.get("options")).size()))) {
            throw new IllegalArgumentException("生成的题目答案结构不合法");
        }
    }

    private record QuizGeneration(List<Map<String, Object>> questions, String source, String errorCode) { }

    private static final List<String> QUIZ_ERROR_CODES = List.of(
        "timeout", "service_unavailable", "invalid_json", "invalid_questions", "model_error", "demo_mode", "processing_disabled");

    private Map<String, Object> generationMetadata(String source, String errorCode) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("source", source);
        metadata.put("degraded", "unknown".equals(source) ? null : "local_fallback".equals(source));
        metadata.put("error_code", errorCode);
        return metadata;
    }

    private Map<String, Object> quizGeneration(Object value) throws Exception {
        if (value == null) return generationMetadata("unknown", null);
        Map<String, Object> metadata = value instanceof Map<?, ?>
            ? mapper.convertValue(value, new TypeReference<>() {})
            : mapper.readValue(jsonText(value), new TypeReference<>() {});
        String source = String.valueOf(metadata.get("source"));
        Object errorCode = metadata.get("error_code");
        if (!List.of("model", "local_fallback", "unknown").contains(source)
            || ("local_fallback".equals(source)
                ? !QUIZ_ERROR_CODES.contains(String.valueOf(errorCode)) : errorCode != null)) {
            throw new IllegalArgumentException("测验生成来源无效");
        }
        return generationMetadata(source, errorCode == null ? null : String.valueOf(errorCode));
    }

    private String quizErrorCode(Exception error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketTimeoutException || cause instanceof java.util.concurrent.TimeoutException)
                return "timeout";
        }
        if (error instanceof org.springframework.web.client.RestClientResponseException response) {
            if (response.getStatusCode().value() == 403) return "processing_disabled";
            try {
                String code = mapper.readTree(response.getResponseBodyAsString()).path("detail").path("code").asText();
                if (QUIZ_ERROR_CODES.contains(code)) return code;
            } catch (Exception ignored) { }
            return "service_unavailable";
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.springframework.http.converter.HttpMessageConversionException) return "invalid_json";
        }
        if (error instanceof org.springframework.web.client.ResourceAccessException) return "service_unavailable";
        if (error instanceof IllegalArgumentException) return "invalid_questions";
        return "model_error";
    }

    private QuizGeneration generateQuestions(Long userId, String topic, List<Map<String, Object>> chunks) {
        try {
            @SuppressWarnings("unchecked") Map<String, Object> response = restTemplate.postForObject(
                pythonAgentUrl + "/api/v1/knowledge/quiz/generate", Map.of("user_id", userId.toString(), "topic", topic, "chunks", chunks), Map.class);
            List<Map<String, Object>> generated = mapper.convertValue(
                response == null ? List.of() : response.getOrDefault("questions", List.of()), new TypeReference<>() {});
            if (generated.isEmpty() || generated.size() > 5) throw new IllegalArgumentException("模型返回题目数量不合法");
            generated.forEach(this::validateQuestion);
            return new QuizGeneration(generated, "model", null);
        } catch (Exception error) {
            List<Map<String, Object>> fallback = new ArrayList<>();
            int count = Math.max(1, Math.min(3, chunks.size()));
            for (int index = 0; index < count; index++) {
                Map<String, Object> chunk = chunks.get(index);
                String content = String.valueOf(chunk.getOrDefault("content", topic));
                String excerpt = abbreviate(content, 240);
                List<String> keyPoints = extractKeyPoints(content, 3);
                Map<String, Object> question = new LinkedHashMap<>();
                question.put("id", index + 1);
                question.put("type", index == 2 ? "short" : "choice");
                question.put("prompt", index == 2 ? "请根据资料说明“" + topic + "”的关键内容" : "以下哪项有资料证据支持？");
                question.put("options", index == 2 ? List.of() : List.of(excerpt, "资料未提及该主题", "资料明确否定上述内容"));
                question.put("answer", index == 2 ? String.join("；", keyPoints) : "0");
                question.put("key_points", keyPoints);
                question.put("evidence", excerpt);
                question.put("source", chunk.getOrDefault("metadata", Map.of()));
                validateQuestion(question);
                fallback.add(question);
            }
            return new QuizGeneration(fallback, "local_fallback", quizErrorCode(error));
        }
    }

    private List<String> extractKeyPoints(String content, int maximum) {
        List<String> points = new ArrayList<>();
        for (String part : KEY_POINT_SPLIT.split(content)) {
            String point = part.replaceAll("\\s+", " ").trim();
            if (point.length() >= 4 && points.stream().noneMatch(point::equals)) {
                points.add(abbreviate(point, 80));
                if (points.size() >= maximum) break;
            }
        }
        if (points.isEmpty() && !content.isBlank()) points.add(abbreviate(content.trim(), 80));
        return points;
    }

    private int countCoveredKeyPoints(String answer, List<String> keyPoints) {
        String normalizedAnswer = normalizeText(answer);
        int covered = 0;
        for (String point : keyPoints) {
            List<String> tokens = meaningfulTokens(point);
            long matches = tokens.stream().filter(normalizedAnswer::contains).count();
            if (!tokens.isEmpty() && matches * 2 >= tokens.size()) covered++;
        }
        return covered;
    }

    private List<String> meaningfulTokens(String text) {
        String normalized = normalizeText(text);
        List<String> tokens = new ArrayList<>();
        for (String word : normalized.split(" ")) if (word.length() >= 2) tokens.add(word);
        if (tokens.size() <= 1 && normalized.length() >= 2) {
            tokens.clear();
            for (int index = 0; index < normalized.length() - 1; index += 2) {
                tokens.add(normalized.substring(index, Math.min(index + 2, normalized.length())));
            }
        }
        return tokens;
    }

    private String normalizeText(String text) {
        return text.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fff]+", " ").trim();
    }

    private void createMistakeReview(Long userId, String prompt, String answer, String topic) {
        jdbc.update("INSERT INTO review_card(user_id,prompt,answer,due_at,origin,topic) VALUES(?,?,?,NOW(),?,?)",
            userId, prompt, answer, "quiz_mistake", abbreviate(topic, 200));
        double confidence = weakPointConfidence(userId, topic);
        jdbc.update("""
            INSERT INTO pending_memory(memory_id,user_id,category,content,topic,confidence,status)
            VALUES(?,?, 'weak_point', ?, ?, ?, 'pending')
            """, UUID.randomUUID().toString(), userId, "测验错题：" + prompt, abbreviate(topic, 255), confidence);
    }

    private Map<Long, Long> importKnowledgeBases(Long userId, List<Map<String, Object>> source, Map<String, Integer> counts) {
        Map<Long, Long> ids = new HashMap<>();
        if (!source.isEmpty()) {
            if (knowledgeService == null) throw new IllegalStateException("知识库配额服务不可用");
            knowledgeService.requireKnowledgeBaseCapacity(userId, source.size());
        }
        for (Map<String, Object> item : source) {
            jdbc.update("INSERT INTO knowledge_base(user_id,name,description,status) VALUES(?,?,?,?)", userId,
                limited(item, "name", "导入资料库", 100), limited(item, "description", "", 10_000), safeStatus(item, "status", "active"));
            ids.put(longValue(item.get("id")), lastId());
        }
        counts.put("knowledge_bases", source.size());
        return ids;
    }

    private Map<Long, Long> importSessions(Long userId, List<Map<String, Object>> source, Map<String, Integer> counts) {
        Map<Long, Long> ids = new HashMap<>();
        for (Map<String, Object> item : source) {
            jdbc.update("INSERT INTO chat_session(user_id,title) VALUES(?,?)", userId, limited(item, "title", "导入会话", 200));
            ids.put(longValue(item.get("id")), lastId());
        }
        counts.put("sessions", source.size());
        return ids;
    }

    private Map<Long, Long> importMessages(List<Map<String, Object>> source, Map<Long, Long> sessions, Map<String, Integer> counts) throws Exception {
        Map<Long, Long> ids = new HashMap<>();
        int imported = 0;
        for (Map<String, Object> item : source) {
            Long sessionId = sessions.get(longValue(item.get("session_id")));
            if (sessionId == null) continue;
            String role = String.valueOf(item.getOrDefault("role", "user"));
            if (!List.of("user", "assistant", "system").contains(role)) role = "user";
            List<Map<String, Object>> sources = mapper.readValue(validJson(item.get("sources_json"), List.of()), new TypeReference<>() {});
            for (Map<String, Object> citation : sources) {
                // Imported IDs belong to the source installation. Preserve the evidence snapshot,
                // but never navigate to an unrelated document with the same numeric ID.
                Object originalId = citation.remove("document_id");
                if (originalId != null) citation.put("original_document_id", originalId);
            }
            jdbc.update("INSERT INTO chat_message(session_id,role,content,status,sources_json) VALUES(?,?,?,?,CAST(? AS JSON))", sessionId, role,
                limited(item, "content", "", IMPORT_MAX_TEXT_LENGTH), safeStatus(item, "status", "completed"), mapper.writeValueAsString(sources));
            ids.put(longValue(item.get("id")), lastId());
            imported++;
        }
        counts.put("messages", imported);
        return ids;
    }

    private Map<Long, Long> importPlans(Long userId, List<Map<String, Object>> source, Map<String, Integer> counts) {
        Map<Long, Long> ids = new HashMap<>();
        for (Map<String, Object> item : source) {
            Date target = parseDate(item.get("target_date"));
            jdbc.update("INSERT INTO learning_plan(user_id,title,goal,target_date,status) VALUES(?,?,?,?,?)", userId,
                limited(item, "title", "导入计划", 200), limited(item, "goal", "", IMPORT_MAX_TEXT_LENGTH), target,
                safeStatus(item, "status", "active"));
            ids.put(longValue(item.get("id")), lastId());
        }
        counts.put("plans", source.size());
        return ids;
    }

    private void importReviews(Long userId, List<Map<String, Object>> source, Map<Long, Long> plans, Map<String, Integer> counts) {
        for (Map<String, Object> item : source) {
            jdbc.update("""
                INSERT INTO review_card(user_id,plan_id,prompt,answer,interval_days,ease_factor,due_at,last_rating,review_count,origin)
                VALUES(?,?,?,?,?,?,COALESCE(?,NOW()),?,?,?)
                """, userId, nullableMappedId(item.get("plan_id"), plans), limited(item, "prompt", "导入复习题", IMPORT_MAX_TEXT_LENGTH),
                limited(item, "answer", "", IMPORT_MAX_TEXT_LENGTH), positiveInteger(item.get("interval_days"), 1),
                decimal(item.get("ease_factor"), 2.5), parseTimestamp(item.get("due_at")), nullableInteger(item.get("last_rating")),
                positiveInteger(item.get("review_count"), 0), limited(item, "origin", "imported", 32));
        }
        counts.put("reviews", source.size());
    }

    private Map<Long, Long> importQuizzes(Long userId, List<Map<String, Object>> source, Map<Long, Long> kbs, Map<String, Integer> counts) throws Exception {
        Map<Long, Long> ids = new HashMap<>();
        for (Map<String, Object> item : source) {
            Object questions = item.getOrDefault("questions_json", List.of());
            String questionsJson = questions instanceof String ? String.valueOf(questions) : mapper.writeValueAsString(questions);
            mapper.readTree(questionsJson);
            jdbc.update("INSERT INTO knowledge_quiz(user_id,kb_id,title,topic,questions_json,generation_json) VALUES(?,?,?,?,CAST(? AS JSON),CAST(? AS JSON))", userId,
                nullableMappedId(item.get("kb_id"), kbs), limited(item, "title", "导入测验", 200), limited(item, "topic", "导入主题", 200), questionsJson,
                mapper.writeValueAsString(quizGeneration(item.get("generation_json"))));
            ids.put(longValue(item.get("id")), lastId());
        }
        counts.put("quizzes", source.size());
        return ids;
    }

    private void importAttempts(Long userId, List<Map<String, Object>> source, Map<Long, Long> quizzes, Map<String, Integer> counts) throws Exception {
        int imported = 0;
        for (Map<String, Object> item : source) {
            Long quizId = quizzes.get(longValue(item.get("quiz_id")));
            if (quizId == null) continue;
            String answers = validJson(item.get("answers_json"), List.of());
            String feedback = validJson(item.get("feedback_json"), List.of());
            jdbc.update("INSERT INTO quiz_attempt(quiz_id,user_id,answers_json,score,feedback_json) VALUES(?,?,CAST(? AS JSON),?,CAST(? AS JSON))",
                quizId, userId, answers, Math.max(0, Math.min(100, integer(item.get("score"), 0))), feedback);
            imported++;
        }
        counts.put("quiz_attempts", imported);
    }

    private void importLearningOutcomes(Long userId, List<Map<String, Object>> source, Map<String, Integer> counts) {
        for (Map<String, Object> item : source) {
            double score = Math.max(0.0, Math.min(100.0, decimal(item.get("score"), 0.0)));
            Object successValue = item.get("success");
            boolean success = Boolean.TRUE.equals(successValue) || "1".equals(String.valueOf(successValue))
                || "true".equalsIgnoreCase(String.valueOf(successValue));
            jdbc.update("""
                INSERT INTO learning_outcome_event(user_id,event_type,topic,score,success,created_at)
                VALUES(?,?,?,?,?,COALESCE(?,NOW()))
                """, userId, safeStatus(item, "event_type", "imported"),
                limited(item, "topic", "", 200), score, success, parseTimestamp(item.get("created_at")));
        }
        counts.put("learning_outcomes", source.size());
    }

    private void importBranches(Long userId, List<Map<String, Object>> source, Map<Long, Long> sessions,
                                Map<Long, Long> messages, Map<String, Integer> counts) {
        int imported = 0;
        for (Map<String, Object> item : source) {
            Long sourceSession = sessions.get(longValue(item.get("source_session_id")));
            Long branchSession = sessions.get(longValue(item.get("branch_session_id")));
            if (sourceSession == null || branchSession == null) continue;
            jdbc.update("INSERT INTO chat_branch(user_id,source_session_id,source_message_id,branch_session_id,label) VALUES(?,?,?,?,?)",
                userId, sourceSession, nullableMappedId(item.get("source_message_id"), messages), branchSession,
                limited(item, "label", "导入分支", 120));
            imported++;
        }
        counts.put("branches", imported);
    }

    private List<Map<String, Object>> items(Map<String, Object> payload, String key) {
        List<Map<String, Object>> result = mapper.convertValue(payload.getOrDefault(key, List.of()), new TypeReference<>() {});
        if (result.size() > IMPORT_MAX_ITEMS) throw new IllegalArgumentException(key + " 超过单次导入上限 " + IMPORT_MAX_ITEMS);
        return result;
    }

    private String validJson(Object value, Object fallback) throws Exception {
        String json = value == null ? mapper.writeValueAsString(fallback) : value instanceof String ? String.valueOf(value) : mapper.writeValueAsString(value);
        mapper.readTree(json);
        return json;
    }

    private Long lastId() { return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class); }
    private long longValue(Object value) { return value == null ? Long.MIN_VALUE : Long.parseLong(String.valueOf(value)); }
    private Long nullableMappedId(Object value, Map<Long, Long> ids) { return value == null ? null : ids.get(longValue(value)); }
    private int integer(Object value, int fallback) { try { return value == null ? fallback : Integer.parseInt(String.valueOf(value)); } catch (NumberFormatException ignored) { return fallback; } }
    private Integer nullableInteger(Object value) { return value == null ? null : integer(value, 0); }
    private int positiveInteger(Object value, int fallback) { return Math.max(0, integer(value, fallback)); }
    private double decimal(Object value, double fallback) { try { return value == null ? fallback : Double.parseDouble(String.valueOf(value)); } catch (NumberFormatException ignored) { return fallback; } }
    private String abbreviate(String value, int maximum) { return value.length() <= maximum ? value : value.substring(0, maximum); }
    private String limited(Map<String, Object> item, String key, String fallback, int maximum) { return abbreviate(String.valueOf(item.getOrDefault(key, fallback)), maximum); }
    private String safeStatus(Map<String, Object> item, String key, String fallback) { String value = limited(item, key, fallback, 20); return value.matches("[a-z_]{1,20}") ? value : fallback; }
    private Date parseDate(Object value) { try { return value == null ? null : Date.valueOf(String.valueOf(value).substring(0, 10)); } catch (RuntimeException ignored) { return null; } }
    private Timestamp parseTimestamp(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim().replace(' ', 'T');
        try {
            return Timestamp.from(java.time.OffsetDateTime.parse(text).toInstant());
        } catch (java.time.format.DateTimeParseException missingOffset) {
            try {
                // Older exports contain UTC SQL timestamps without an offset.
                return Timestamp.from(LocalDateTime.parse(text).toInstant(java.time.ZoneOffset.UTC));
            } catch (java.time.format.DateTimeParseException invalid) { return null; }
        }
    }
    private List<String> stringList(Object value) { return mapper.convertValue(value == null ? List.of() : value, new TypeReference<>() {}); }

    private void requireKb(Long userId, Long kbId) { one("SELECT id FROM knowledge_base WHERE id=? AND user_id=?", kbId, userId); }
    private String required(Map<String, Object> body, String key) {
        String value = String.valueOf(body.getOrDefault(key, "")).trim();
        if (value.isBlank()) throw new IllegalArgumentException(key + " 不能为空");
        return value;
    }
    private List<Map<String, Object>> rows(String sql, Object... args) { return jdbc.queryForList(sql, args); }
    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, (rs, rowNum) -> rs.getLong(1), args);
        return value == null ? 0 : value;
    }
    private double average(String sql, Object... args) {
        Double value = jdbc.queryForObject(sql, (rs, rowNum) -> {
            double result = rs.getDouble(1);
            return rs.wasNull() ? null : result;
        }, args);
        return value == null ? 0.0 : Math.round(value * 100.0) / 100.0;
    }
    private double reviewIntervalMultiplier(Long userId, String topic) {
        long observations = count("SELECT COUNT(*) FROM learning_outcome_event WHERE user_id=? AND topic=?", userId, topic);
        if (observations < 4) return 1.0;
        double successRate = average("SELECT AVG(CASE WHEN success THEN 1.0 ELSE 0.0 END) FROM learning_outcome_event WHERE user_id=? AND topic=?", userId, topic);
        return successRate < 0.6 ? 0.8 : successRate > 0.85 ? 1.15 : 1.0;
    }
    private double quizCalibrationBias(Long userId, String topic) {
        long reviewObservations = count("SELECT COUNT(*) FROM learning_outcome_event WHERE user_id=? AND topic=? AND event_type='review'", userId, topic);
        long quizObservations = count("SELECT COUNT(*) FROM learning_outcome_event WHERE user_id=? AND topic=? AND event_type='quiz'", userId, topic);
        if (reviewObservations < 2 || quizObservations < 2) return 0.0;
        double reviewScore = average("SELECT AVG(score) FROM learning_outcome_event WHERE user_id=? AND topic=? AND event_type='review'", userId, topic);
        double quizScore = average("SELECT AVG(score) FROM learning_outcome_event WHERE user_id=? AND topic=? AND event_type='quiz'", userId, topic);
        return Math.max(-10.0, Math.min(10.0, reviewScore - quizScore));
    }
    private double weakPointConfidence(Long userId, String topic) {
        long observations = count("SELECT COUNT(*) FROM learning_outcome_event WHERE user_id=? AND topic=?", userId, topic);
        if (observations < 2) return 0.85;
        double score = average("SELECT AVG(score) FROM learning_outcome_event WHERE user_id=? AND topic=?", userId, topic);
        return Math.round(Math.max(0.55, Math.min(0.95, 0.55 + (100.0 - score) / 250.0)) * 10000.0) / 10000.0;
    }
    private double ratio(long numerator, long denominator) {
        return denominator == 0 ? 0.0 : Math.round((double) numerator / denominator * 10000.0) / 10000.0;
    }
    private String operationId() {
        return operationLog == null ? UUID.randomUUID().toString() : operationLog.newOperationId();
    }
    private void record(
        String operationId,
        Long userId,
        String type,
        String aggregateId,
        String step,
        String status,
        Map<String, ?> payload,
        Exception error
    ) {
        if (operationLog != null) {
            operationLog.record(operationId, userId, type, aggregateId, step, status, payload, error);
        }
    }
    private String jsonText(Object value) {
        return value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(value);
    }
    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> values = rows(sql, args);
        if (values.isEmpty()) throw new IllegalArgumentException("资源不存在或无权访问");
        return values.get(0);
    }
}
