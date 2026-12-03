package com.mneme.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mneme.entity.KnowledgeBase;
import com.mneme.entity.KnowledgeDocument;
import com.mneme.entity.ProcessingTask;
import com.mneme.mapper.KnowledgeBaseMapper;
import com.mneme.mapper.KnowledgeDocumentMapper;
import com.mneme.mapper.ProcessingTaskMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.io.ByteArrayInputStream;
import java.io.InputStream;

@Service
public class KnowledgeService {
    private final KnowledgeBaseMapper kbMapper;
    private final KnowledgeDocumentMapper docMapper;
    private final ProcessingTaskMapper taskMapper;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;
    private final ObjectStorageService storage;
    private final KnowledgeQuotaService quotas;

    private final KnowledgeFileService files;
    private final KnowledgeVersionService versions;

    public KnowledgeService(
        KnowledgeBaseMapper kbMapper,
        KnowledgeDocumentMapper docMapper,
        ProcessingTaskMapper taskMapper,
        ObjectMapper objectMapper,
        JdbcTemplate jdbc,
        ObjectStorageService storage,
        KnowledgeQuotaService quotas,
        KnowledgeFileService files,
        KnowledgeVersionService versions
    ) {
        this.kbMapper = kbMapper;
        this.docMapper = docMapper;
        this.taskMapper = taskMapper;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.storage = storage;
        this.quotas = quotas;
        this.files = files;
        this.versions = versions;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public KnowledgeBase createKb(Long userId, String name, String description) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("知识库名称不能为空");
        }
        requireKnowledgeBaseCapacity(userId, 1);
        KnowledgeBase kb = new KnowledgeBase();
        kb.setUserId(userId);
        kb.setName(name.trim());
        kb.setDescription(description == null ? "" : description.trim());
        kb.setStatus("active");
        kbMapper.insert(kb);
        kb.setChromaCollectionId("user_" + userId + "_kb_" + kb.getId());
        kbMapper.updateById(kb);
        return kb;
    }

    @Transactional
    public void requireKnowledgeBaseCapacity(Long userId, int incoming) {
        quotas.requireKnowledgeBaseCapacity(userId, incoming);
    }

    public List<KnowledgeBase> listKb(Long userId) {
        return kbMapper.selectList(new LambdaQueryWrapper<KnowledgeBase>()
            .eq(KnowledgeBase::getUserId, userId)
            .eq(KnowledgeBase::getStatus, "active")
            .orderByDesc(KnowledgeBase::getUpdatedAt));
    }

    public KnowledgeBase getOwnedKb(Long userId, Long kbId) {
        KnowledgeBase kb = kbMapper.selectById(kbId);
        if (kb == null || !userId.equals(kb.getUserId())) {
            throw new IllegalArgumentException("知识库不存在");
        }
        return kb;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public KnowledgeDocument uploadDocument(Long userId, Long kbId, MultipartFile file) {
        quotas.lockActiveOwner(userId);
        lockOwnedActiveKb(userId, kbId);
        String safeName = files.validateNameAndSize(file, false);
        quotas.requireStorageCapacity(userId, file.getSize());
        files.validateUpload(file, safeName.toLowerCase(java.util.Locale.ROOT));
        var stored = files.store(userId, kbId, safeName, file);
        String location = stored.location();
        try {
            KnowledgeDocument document = new KnowledgeDocument();
            document.setKbId(kbId);
            document.setFileName(safeName);
            document.setFilePath(location);
            document.setStatus("parsing");
            document.setChunkCount(0);
            docMapper.insert(document);
            versions.saveVersion(document, location, stored.localPath());
            ProcessingTask task = new ProcessingTask();
            String taskId = "task_" + UUID.randomUUID().toString().replace("-", "");
            task.setTaskId(taskId);
            task.setTaskType("document_ingest");
            task.setUserId(userId);
            task.setAggregateId(document.getId());
            task.setIdempotencyKey("document:" + document.getId());
            task.setStatus("pending");
            task.setPayload(objectMapper.writeValueAsString(Map.of(
                "user_id", userId.toString(),
                "kb_id", kbId.toString(),
                "file_path", location,
                "document_id", "doc_" + document.getId(), "source_name", document.getFileName()
            )));
            task.setAttemptCount(0);
            task.setMaxAttempts(3);
            task.setNextAttemptAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
            taskMapper.insert(task);
            document.setParseTaskId(taskId);
            docMapper.updateById(document);
            files.complete(stored);
            return document;
        } catch (Exception error) {
            files.discard(stored);
            throw new IllegalStateException("文档入库或解析任务创建失败", error);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public KnowledgeDocument replaceDocument(Long userId, Long documentId, MultipartFile file) {
        quotas.lockActiveOwner(userId);
        KnowledgeDocument document = ownedDocument(userId, documentId);
        requireIdleDocument(document);
        String safeName = files.validateNameAndSize(file, true);
        quotas.requireStorageCapacity(userId, file.getSize());
        files.validateUpload(file, safeName.toLowerCase(java.util.Locale.ROOT));
        var stored = files.store(userId, document.getKbId(), safeName, file);
        try {
            document.setFileName(safeName);
            document.setFilePath(stored.location());
            document.setStatus("parsing");
            document.setChunkCount(0);
            document.setErrorMessage(null);
            docMapper.updateById(document);
            versions.saveVersion(document, stored.location(), stored.localPath());
            createDocumentTask(userId, document, "document_ingest");
            files.complete(stored);
            return document;
        } catch (Exception error) {
            files.discard(stored);
            throw error instanceof RuntimeException runtime ? runtime : new IllegalStateException("文档替换失败", error);
        }
    }

    public List<Map<String, Object>> documentVersions(Long userId, Long documentId) {
        ownedDocument(userId, documentId);
        return versions.documentVersions(documentId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public KnowledgeDocument restoreDocumentVersion(Long userId, Long documentId, int version) {
        quotas.lockActiveOwner(userId);
        KnowledgeDocument document = ownedDocument(userId, documentId);
        requireIdleDocument(document);
        versions.activate(document, version);
        document.setStatus("parsing");
        document.setChunkCount(0);
        document.setErrorMessage(null);
        docMapper.updateById(document);
        createDocumentTask(userId, document, "document_ingest");
        return document;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public KnowledgeDocument importArchivedDocument(Long userId, Long kbId, String fileName, byte[] content) {
        return uploadDocument(userId, kbId, new ArchivedMultipartFile(fileName, content));
    }

    public void discardImportedDocument(KnowledgeDocument document) {
        if (document != null && document.getFilePath() != null) storage.delete(document.getFilePath());
    }

    private record ArchivedMultipartFile(String fileName, byte[] content) implements MultipartFile {
        @Override public String getName() { return "file"; }
        @Override public String getOriginalFilename() { return fileName; }
        @Override public String getContentType() { return null; }
        @Override public boolean isEmpty() { return content.length == 0; }
        @Override public long getSize() { return content.length; }
        @Override public byte[] getBytes() { return content.clone(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(content); }
        @Override public void transferTo(java.io.File destination) throws java.io.IOException {
            Files.write(destination.toPath(), content);
        }
    }

    public List<KnowledgeDocument> listDocuments(Long userId, Long kbId) {
        getOwnedKb(userId, kbId);
        return docMapper.selectList(new LambdaQueryWrapper<KnowledgeDocument>()
            .eq(KnowledgeDocument::getKbId, kbId)
            .orderByDesc(KnowledgeDocument::getCreatedAt));
    }

    public KnowledgeDocument refreshDocumentStatus(Long userId, Long documentId) {
        KnowledgeDocument document = docMapper.selectById(documentId);
        if (document == null) {
            throw new IllegalArgumentException("文档不存在");
        }
        getOwnedKb(userId, document.getKbId());
        return document;
    }

    @Transactional
    public void deleteDocument(Long userId, Long documentId) {
        KnowledgeDocument document = ownedDocument(userId, documentId);
        if ("deleting".equals(document.getStatus())) return;
        requireIdleDocument(document);
        document.setStatus("deleting");
        document.setErrorMessage(null);
        docMapper.updateById(document);
        createDocumentTask(userId, document, "document_delete");
    }

    @Transactional
    public void reparseDocument(Long userId, Long documentId) {
        KnowledgeDocument document = ownedDocument(userId, documentId);
        if ("parsing".equals(document.getStatus())) return;
        requireIdleDocument(document);
        if ("deleting".equals(document.getStatus())) {
            throw new IllegalArgumentException("文档正在删除，无法重新解析");
        }
        storage.materialize(document.getFilePath());
        document.setStatus("parsing");
        document.setChunkCount(0);
        document.setErrorMessage(null);
        docMapper.updateById(document);
        createDocumentTask(userId, document, "document_ingest");
    }

    private void requireIdleDocument(KnowledgeDocument document) {
        List<Map<String, Object>> tasks = jdbc.queryForList("""
            SELECT task_id FROM processing_task WHERE aggregate_id=? AND task_type IN ('document_ingest','document_index_repair')
            AND status IN ('pending','retry','processing','cancelling') LIMIT 1
            """, document.getId());
        if (!tasks.isEmpty() || "parsing".equals(document.getStatus())) {
            throw new IllegalArgumentException("文档正在解析，请先取消任务并等待取消完成后重试");
        }
        if (List.of("deleting", "delete_failed").contains(document.getStatus())) {
            throw new IllegalArgumentException("文档正在删除，请在任务页重试删除");
        }
    }

    @Transactional
    public void repairDocumentIndex(Long userId, Long documentId) {
        KnowledgeDocument document = ownedDocument(userId, documentId);
        requireIdleDocument(document);
        try {
            var report = objectMapper.readTree(document.getParseReport());
            String version = report == null ? "" : report.path("vector_index_version").asText();
            if (!version.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("文档缺少向量索引版本，请重新解析");
        } catch (java.io.IOException | IllegalArgumentException error) {
            throw new IllegalArgumentException("文档缺少有效向量索引版本，请重新解析", error);
        }
        document.setStatus("index_repairing");
        document.setErrorMessage("向量索引可用，正在修复词法索引");
        createDocumentTask(userId, document, "document_index_repair");
    }

    private KnowledgeDocument ownedDocument(Long userId, Long documentId) {
        KnowledgeDocument initial = docMapper.selectById(documentId);
        if (initial == null) throw new IllegalArgumentException("文档不存在");
        // All catalog mutations lock the parent before the document, including deletion.
        lockOwnedActiveKb(userId, initial.getKbId());
        jdbc.queryForList("SELECT id FROM knowledge_document WHERE id=? FOR UPDATE", documentId);
        KnowledgeDocument document = docMapper.selectById(documentId);
        if (document == null) throw new IllegalArgumentException("文档不存在");
        getOwnedKb(userId, document.getKbId());
        return document;
    }

    private KnowledgeBase lockOwnedActiveKb(Long userId, Long kbId) {
        jdbc.queryForList("SELECT id FROM knowledge_base WHERE id=? AND user_id=? FOR UPDATE", kbId, userId);
        KnowledgeBase kb = getOwnedKb(userId, kbId);
        if (!"active".equals(kb.getStatus())) throw new IllegalArgumentException("知识库正在删除或不可用");
        return kb;
    }

    private void createDocumentTask(Long userId, KnowledgeDocument document, String type) {
        try {
            ProcessingTask task = new ProcessingTask();
            String taskId = "task_" + UUID.randomUUID().toString().replace("-", "");
            task.setTaskId(taskId);
            task.setTaskType(type);
            task.setUserId(userId);
            task.setAggregateId(document.getId());
            task.setIdempotencyKey(type + ":" + document.getId() + ":" + UUID.randomUUID());
            task.setStatus("pending");
            Map<String, String> payload = new java.util.HashMap<>(Map.of(
                "user_id", userId.toString(), "kb_id", document.getKbId().toString(),
                "file_path", document.getFilePath(), "document_id", "doc_" + document.getId(),
                "source_name", document.getFileName()
            ));
            if ("document_index_repair".equals(type)) {
                payload.put("expected_version", objectMapper.readTree(document.getParseReport()).path("vector_index_version").asText());
            }
            task.setPayload(objectMapper.writeValueAsString(payload));
            task.setAttemptCount(0); task.setMaxAttempts(3);
            task.setNextAttemptAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
            taskMapper.insert(task);
            document.setParseTaskId(taskId);
            docMapper.updateById(document);
        } catch (Exception error) {
            throw new IllegalStateException("文档任务创建失败", error);
        }
    }

    @Transactional
    public void deleteKb(Long userId, Long kbId) {
        jdbc.queryForList("SELECT id FROM knowledge_base WHERE id=? AND user_id=? FOR UPDATE", kbId, userId);
        KnowledgeBase kb = getOwnedKb(userId, kbId);
        if ("deleting".equals(kb.getStatus())) return;
        List<Map<String, Object>> active = jdbc.queryForList("""
            SELECT t.task_id FROM processing_task t JOIN knowledge_document d ON d.id=t.aggregate_id
            WHERE d.kb_id=? AND t.task_type IN ('document_ingest','document_index_repair')
            AND t.status IN ('pending','retry','processing','cancelling') LIMIT 1
            """, kbId);
        if (!active.isEmpty()) throw new IllegalArgumentException("知识库内仍有解析任务，请先取消并等待结束后删除");
        try {
            kb.setStatus("deleting");
            kbMapper.updateById(kb);
            ProcessingTask task = new ProcessingTask();
            task.setTaskId("task_" + UUID.randomUUID().toString().replace("-", ""));
            task.setTaskType("knowledge_base_delete");
            task.setUserId(userId);
            task.setAggregateId(kbId);
            task.setIdempotencyKey("knowledge-base-delete:" + kbId);
            task.setStatus("pending");
            task.setPayload(objectMapper.writeValueAsString(Map.of("user_id", userId.toString(), "kb_id", kbId.toString())));
            task.setAttemptCount(0);
            task.setMaxAttempts(5);
            task.setNextAttemptAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
            taskMapper.insert(task);
        } catch (Exception error) {
            throw new IllegalStateException("删除任务创建失败", error);
        }
    }
}
