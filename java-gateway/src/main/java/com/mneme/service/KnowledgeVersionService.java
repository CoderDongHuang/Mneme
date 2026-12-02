package com.mneme.service;

import com.mneme.entity.KnowledgeDocument;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Service
public class KnowledgeVersionService {
    private final JdbcTemplate jdbc;
    private final ObjectStorageService storage;

    public KnowledgeVersionService(JdbcTemplate jdbc, ObjectStorageService storage) {
        this.jdbc = jdbc;
        this.storage = storage;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveVersion(KnowledgeDocument document, String location, Path localPath) {
        try {
            Integer next = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version_number),0)+1 FROM knowledge_document_version WHERE document_id=?",
                (rs, rowNum) -> rs.getInt(1), document.getId());
            jdbc.update("""
                INSERT INTO knowledge_document_version(document_id,version_number,file_name,file_path,sha256,size_bytes)
                VALUES(?,?,?,?,?,?)
                """, document.getId(), next, document.getFileName(), location,
                sha256(localPath), Files.size(localPath));
        } catch (Exception error) {
            throw new IllegalStateException("文档版本记录失败", error);
        }
    }

    private String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            for (int read = input.read(buffer); read >= 0; read = input.read(buffer)) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    public List<Map<String, Object>> documentVersions(Long documentId) {
        return jdbc.queryForList("""
            SELECT version_number,file_name,sha256,size_bytes,created_at,
                CASE WHEN file_path=(SELECT file_path FROM knowledge_document WHERE id=?) THEN TRUE ELSE FALSE END AS active
            FROM knowledge_document_version WHERE document_id=? ORDER BY version_number DESC
            """, documentId, documentId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void activate(KnowledgeDocument document, int version) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
            SELECT file_name,file_path FROM knowledge_document_version
            WHERE document_id=? AND version_number=?
            """, document.getId(), version);
        if (rows.isEmpty()) throw new IllegalArgumentException("文档版本不存在");
        String location = String.valueOf(rows.get(0).get("file_path"));
        storage.materialize(location);
        document.setFileName(String.valueOf(rows.get(0).get("file_name")));
        document.setFilePath(location);
    }
}
