package com.mneme.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.io.InputStream;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipInputStream;

@Service
public class KnowledgeFileService {
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(
        ".pdf", ".docx", ".pptx", ".xlsx", ".xlsm", ".csv", ".md", ".markdown", ".txt", ".html", ".htm"
    );
    private final ObjectStorageService storage;
    private final String fileStoragePath;
    @Autowired(required = false)
    private MaliciousContentScanner maliciousContentScanner;

    public KnowledgeFileService(ObjectStorageService storage,
        @Value("${mneme.file-storage-path:./data/files}") String fileStoragePath) {
        this.storage = storage;
        this.fileStoragePath = fileStoragePath;
    }

    public String validateNameAndSize(MultipartFile file, boolean replacement) {
        if (!replacement && file.isEmpty()) throw new IllegalArgumentException("上传文件为空");
        String original = file.getOriginalFilename() == null ? "document" : file.getOriginalFilename();
        String name = Path.of(original).getFileName().toString();
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (SUPPORTED_EXTENSIONS.stream().noneMatch(lower::endsWith)) throw new IllegalArgumentException("不支持的文件格式");
        if (file.isEmpty() || file.getSize() > 30L * 1024 * 1024)
            throw new IllegalArgumentException(replacement ? "文件大小必须在 30MB 以内" : "文件不能超过 30MB");
        return name;
    }

    public record StoredFile(Path localPath, String location) {}

    public StoredFile store(Long userId, Long kbId, String safeName, MultipartFile file) {
        Path directory = Path.of(fileStoragePath, userId.toString(), kbId.toString()).normalize();
        Path target = directory.resolve(UUID.randomUUID() + "-" + safeName).normalize();
        if (!target.startsWith(directory)) throw new IllegalArgumentException("文件名不合法");
        try {
            Files.createDirectories(directory);
            try (InputStream input = file.getInputStream()) {
                Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return new StoredFile(target, storage.persist(target, userId, kbId, safeName));
        } catch (Exception error) {
            try { Files.deleteIfExists(target); } catch (Exception cleanup) { error.addSuppressed(cleanup); }
            throw error instanceof RuntimeException runtime ? runtime : new IllegalStateException("文件保存失败", error);
        }
    }

    public void complete(StoredFile file) throws java.io.IOException {
        if ("s3".equals(storage.backend())) Files.deleteIfExists(file.localPath());
    }

    public void discard(StoredFile file) {
        try { storage.delete(file.location()); } catch (Exception ignored) { }
        try { Files.deleteIfExists(file.localPath()); } catch (Exception ignored) { }
    }

    private boolean startsWith(byte[] bytes, String value) {
        byte[] expected = value.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (bytes.length < expected.length) return false;
        for (int index = 0; index < expected.length; index++) {
            if (bytes[index] != expected[index]) return false;
        }
        return true;
    }

    private boolean isExecutable(byte[] bytes) {
        return startsWith(bytes, "MZ") || startsWith(bytes, "#!");
    }

    public void validateUpload(MultipartFile file, String lowerName) {
        try (var input = file.getInputStream()) {
            byte[] header = input.readNBytes(16);
            boolean zipOffice = lowerName.endsWith(".docx") || lowerName.endsWith(".pptx")
                || lowerName.endsWith(".xlsx") || lowerName.endsWith(".xlsm");
            if (isExecutable(header)
                || (lowerName.endsWith(".pdf") && !startsWith(header, "%PDF"))
                || (zipOffice && !(header.length >= 4 && header[0] == 'P' && header[1] == 'K'))) {
                throw new IllegalArgumentException("文件扩展名与内容签名不匹配");
            }
            String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
            if (!contentType.isBlank() && !"application/octet-stream".equals(contentType)
                && !contentType.startsWith("text/") && !contentType.contains("pdf")
                && !contentType.contains("word") && !contentType.contains("presentation")
                && !contentType.contains("sheet") && !contentType.contains("excel")
                && !contentType.contains("office") && !contentType.contains("zip")) {
                throw new IllegalArgumentException("文件 MIME 类型不受支持");
            }
        } catch (java.io.IOException error) {
            throw new IllegalStateException("文件校验失败", error);
        }
        if (lowerName.endsWith(".docx") || lowerName.endsWith(".pptx")
            || lowerName.endsWith(".xlsx") || lowerName.endsWith(".xlsm")) {
            validateOfficeArchive(file);
        }
        scanUpload(file);
    }

    private void validateOfficeArchive(MultipartFile file) {
        long expanded = 0;
        int entries = 0;
        boolean contentTypes = false;
        try (ZipInputStream zip = new ZipInputStream(file.getInputStream())) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries++;
                if (entries > 10_000) throw new IllegalArgumentException("Office 文档条目过多");
                String name = entry.getName().replace('\\', '/').toLowerCase();
                if (name.equals("[content_types].xml")) contentTypes = true;
                if (name.startsWith("/") || name.contains("../")
                    || name.matches(".*\\.(exe|dll|com|bat|cmd|ps1|vbs|js)$")) {
                    throw new IllegalArgumentException("Office 文档包含危险条目");
                }
                byte[] buffer = new byte[8192];
                for (int read = zip.read(buffer); read >= 0; read = zip.read(buffer)) {
                    expanded += read;
                    if (expanded > 200L * 1024 * 1024) {
                        throw new IllegalArgumentException("Office 文档展开后体积过大");
                    }
                }
            }
        } catch (java.io.IOException error) {
            throw new IllegalArgumentException("Office 文档压缩结构无效", error);
        }
        if (!contentTypes) throw new IllegalArgumentException("Office 文档缺少内容类型清单");
    }

    private void scanUpload(MultipartFile file) {
        if (maliciousContentScanner == null) return;
        try (InputStream input = file.getInputStream()) {
            maliciousContentScanner.scan(input);
        } catch (IllegalArgumentException | IllegalStateException | org.springframework.web.server.ResponseStatusException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("文件扫描失败", error);
        }
    }

}
