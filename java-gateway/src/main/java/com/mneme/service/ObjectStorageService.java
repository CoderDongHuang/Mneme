package com.mneme.service;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.HexFormat;

@Service
public class ObjectStorageService implements AutoCloseable {
    private final String backend;
    private final Path root;
    private final Path cacheRoot;
    private final String bucket;
    private final String endpoint;
    private final MinioClient minio;
    private final MinioClient diagnosticMinio;

    @org.springframework.beans.factory.annotation.Autowired
    public ObjectStorageService(
        @Value("${mneme.storage-backend:local}") String backend,
        @Value("${mneme.file-storage-path:../data/files}") String fileStoragePath,
        @Value("${mneme.object-storage-endpoint:}") String endpoint,
        @Value("${mneme.object-storage-access-key:}") String accessKey,
        @Value("${mneme.object-storage-secret-key:}") String secretKey,
        @Value("${mneme.object-storage-bucket:mneme}") String bucket
    ) {
        this(backend, fileStoragePath, endpoint, accessKey, secretKey, bucket, true);
    }

    /** Offline maintenance must not create a missing bucket during a read-only plan. */
    public ObjectStorageService(String backend, String fileStoragePath, String endpoint,
                                String accessKey, String secretKey, String bucket, boolean initializeBucket) {
        this.backend = backend.toLowerCase();
        this.root = Path.of(fileStoragePath).toAbsolutePath().normalize();
        this.cacheRoot = root.resolve(".object-cache").normalize();
        this.bucket = bucket;
        this.endpoint = endpoint.replaceAll("/+$", "");
        if ("s3".equals(this.backend)) {
            if (endpoint.isBlank() || accessKey.isBlank() || secretKey.isBlank()) {
                throw new IllegalStateException("S3 对象存储需要 endpoint、access key 和 secret key");
            }
            this.minio = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
            this.diagnosticMinio = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey)
                .httpClient(new okhttp3.OkHttpClient.Builder().connectTimeout(java.time.Duration.ofSeconds(3))
                    .readTimeout(java.time.Duration.ofSeconds(5)).writeTimeout(java.time.Duration.ofSeconds(5))
                    .callTimeout(java.time.Duration.ofSeconds(8)).build(), true).build();
            if (initializeBucket) ensureBucket();
        } else if ("local".equals(this.backend)) {
            this.minio = null;
            this.diagnosticMinio = null;
        } else {
            throw new IllegalStateException("不支持的存储后端: " + backend);
        }
    }

    public String persist(Path localPath, Long userId, Long kbId, String fileName) {
        if (minio == null) return localPath.toAbsolutePath().normalize().toString();
        String key = "users/" + userId + "/knowledge/" + kbId + "/" + localPath.getFileName();
        try (InputStream input = Files.newInputStream(localPath)) {
            minio.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                .stream(input, Files.size(localPath), -1).contentType("application/octet-stream").build());
            return "s3://" + bucket + "/" + key;
        } catch (Exception error) {
            throw new IllegalStateException("对象存储写入失败", error);
        }
    }

    public Path materialize(String location) {
        if (!location.startsWith("s3://")) return checkedLocal(location, true);
        String key = objectKey(location);
        Path temporary = null;
        try {
            checkedLocal(cacheRoot.toString(), false);
            Files.createDirectories(cacheRoot);
            Path target = cachedPath(location);
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                // Each reader owns a staging file. Never publish a partially downloaded
                // object, including when multiple Gateway instances share this volume.
                temporary = Files.createTempFile(cacheRoot, ".download-", ".tmp");
                try (InputStream input = minio.getObject(
                    GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                    Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
                }
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } catch (Exception error) {
            throw new IllegalStateException("对象存储读取失败", error);
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); }
                catch (java.io.IOException error) { throw new IllegalStateException("对象缓存临时文件清理失败", error); }
            }
        }
    }

    public void delete(String location) {
        try {
            if (!location.startsWith("s3://")) {
                Files.deleteIfExists(checkedLocal(location, false));
                return;
            }
            minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey(location)).build());
            Files.deleteIfExists(cachedPath(location));
        } catch (Exception error) {
            throw new IllegalStateException("对象删除失败", error);
        }
    }

    public void deleteUserPrefix(Long userId) {
        if (minio == null) return;
        deletePrefix("users/" + userId + "/");
    }

    public void deleteKnowledgeBasePrefix(Long userId, Long kbId) {
        if (minio == null) return;
        deletePrefix("users/" + userId + "/knowledge/" + kbId + "/");
    }

    public boolean ready() {
        if (minio == null) return true;
        try { return minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build()); }
        catch (Exception error) { return false; }
    }

    public String backend() { return backend; }

    @Override public void close() throws Exception {
        try {
            if (minio != null) minio.close();
        } finally {
            if (diagnosticMinio != null) diagnosticMinio.close();
        }
    }

    public record RetentionObject(String location, long modifiedMillis, long bytes, boolean cache, String etag) {}

    public String recoveryTarget() {
        return backend + "|" + root + "|" + (minio == null ? "" : endpoint + "|" + bucket);
    }

    /** Read authoritative bytes without creating a derived cache. */
    public InputStream openOriginal(String location) throws Exception {
        requireManagedOriginal(location);
        if (location.startsWith("s3://")) {
            return minio.getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey(location)).build());
        }
        return Files.newInputStream(checkedLocal(location, true));
    }

    public void requireManagedOriginal(String location) {
        String relative;
        if (location.startsWith("s3://")) {
            if (minio == null) throw new IllegalArgumentException("remote_backend_required");
            String key = objectKey(location);
            if (!key.startsWith("users/")) throw new IllegalArgumentException("invalid_original");
            relative = key.substring(6).replaceFirst("/knowledge/", "/");
        } else {
            relative = root.relativize(checkedLocal(location, false)).toString().replace('\\', '/');
        }
        if (!knownDocumentObject(relative)) throw new IllegalArgumentException("invalid_original");
    }

    public boolean originalExists(String location) throws Exception {
        requireManagedOriginal(location);
        if (!location.startsWith("s3://")) return Files.exists(checkedLocal(location, false));
        try {
            minio.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey(location)).build());
            return true;
        } catch (ErrorResponseException error) {
            if (!"NoSuchKey".equals(error.errorResponse().code())) throw error;
            return false;
        }
    }

    /** Offline, missing-only restore. Existing objects must pass the caller's digest check. */
    public void restoreOriginal(String location, Path source) throws Exception {
        if (originalExists(location)) throw new IllegalStateException("restore_target_changed");
        if (location.startsWith("s3://")) {
            try (var input = Files.newInputStream(source)) {
                minio.putObject(PutObjectArgs.builder().bucket(bucket).object(objectKey(location))
                    .stream(input, Files.size(source), -1).build());
            }
            Files.deleteIfExists(cachedPath(location));
        } else {
            Path target = checkedLocal(location, false);
            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(), ".restore-", ".tmp");
            try {
                Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
                Files.move(temporary, target); // No replacement of a newly appearing original.
            } finally { Files.deleteIfExists(temporary); }
        }
    }

    public void verifyRetentionObject(RetentionObject item) throws Exception {
        long modified, bytes;
        if (item.location().startsWith("s3://")) {
            var current = minio.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey(item.location())).build());
            modified = current.lastModified().toInstant().toEpochMilli();
            bytes = current.size();
            // S3 LIST retains subsecond timestamps, while HEAD uses HTTP-date
            // seconds. ETag also detects a same-size overwrite within that second.
            if (!java.util.Objects.equals(current.etag(), item.etag()))
                throw new IllegalStateException("object_changed_stop_writers");
            modified /= 1000;
        } else {
            var current = Files.readAttributes(checkedLocal(item.location(), true), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            modified = current.lastModifiedTime().toMillis();
            bytes = current.size();
        }
        long expectedModified = item.location().startsWith("s3://") ? item.modifiedMillis() / 1000 : item.modifiedMillis();
        if (modified != expectedModified || bytes != item.bytes())
            throw new IllegalStateException("object_changed_stop_writers");
    }

    public void deleteRetentionObject(RetentionObject item) throws Exception {
        verifyRetentionObject(item);
        delete(item.location());
        if (countLocation(item.location()) != 0) throw new IllegalStateException("object_delete_not_verified");
    }

    /** Complete inventory before any delete. Unknown names are never maintenance candidates. */
    public java.util.List<RetentionObject> retentionInventory() throws Exception {
        var objects = new java.util.ArrayList<RetentionObject>();
        checkedLocal(root.toString(), false);
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.toList()) {
                    checkedLocal(path.toString(), false);
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    String relative = root.relativize(path).toString().replace('\\', '/');
                    boolean cache = relative.matches("\\.object-cache/(?:[a-f0-9]{24}-.+|\\.download-.+\\.tmp)");
                    if (!cache && !knownDocumentObject(relative)) continue;
                    var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    objects.add(new RetentionObject(path.toAbsolutePath().normalize().toString(),
                        attrs.lastModifiedTime().toMillis(), attrs.size(), cache, null));
                }
            }
        }
        if (minio != null) {
            for (var entry : minio.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix("users/").recursive(true).build())) {
                var item = entry.get(); // A failed/truncated listing aborts the entire plan.
                if (item.isDir() || !item.objectName().startsWith("users/")) continue;
                String key = item.objectName();
                if (!key.matches("users/[1-9][0-9]*/knowledge/.*")) continue;
                String relative = key.substring("users/".length()).replaceFirst("/knowledge/", "/");
                if (knownDocumentObject(relative)) {
                    objects.add(new RetentionObject("s3://" + bucket + "/" + key,
                        item.lastModified().toInstant().toEpochMilli(), item.size(), false,
                        item.etag() == null ? null : item.etag().replace("\"", "")));
                }
            }
        }
        return java.util.List.copyOf(objects);
    }

    private static boolean knownDocumentObject(String relative) {
        return relative.matches("[1-9][0-9]*/[1-9][0-9]*/[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}-.+");
    }

    public String normalizedLocation(String location) {
        return location.startsWith("s3://") ? location : Path.of(location).toAbsolutePath().normalize().toString();
    }

    public java.util.Map<String, Object> diagnose() {
        var result = new DiagnosticResult(true);
        byte[] payload = "Mneme synthetic storage diagnostic".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String key = ".mneme-diagnostics/" + java.util.UUID.randomUUID();
        Path temporary = null;
        boolean attempted = false, connected = false;
        try {
            if (diagnosticMinio == null) {
                result.stage("connection", "not_applicable");
                // Uses the configured file volume, not the host's unrelated temp directory.
                checkedLocal(root.toString(), false);
                Files.createDirectories(root);
                temporary = Files.createTempFile(checkedLocal(root.toString(), false), ".mneme-diagnostic-", ".tmp");
                attempted = true;
                Files.write(temporary, payload);
                if (!java.util.Arrays.equals(payload, Files.readAllBytes(temporary))) throw new IllegalStateException();
            } else {
                if (!diagnosticMinio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) throw new IllegalStateException();
                connected = true;
                result.stage("connection", "passed");
                attempted = true;
                diagnosticMinio.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                    .stream(new java.io.ByteArrayInputStream(payload), payload.length, -1).build());
                try (var input = diagnosticMinio.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                    if (!java.util.Arrays.equals(payload, input.readNBytes(payload.length + 1))) throw new IllegalStateException();
                }
            }
            result.stage("operation", "passed").code("OK");
        } catch (Exception ignored) {
            boolean connectionFailure = diagnosticMinio != null && !connected;
            result.stage(connectionFailure ? "connection" : "operation", "failed")
                .code(connectionFailure ? "CONNECTION_FAILED" : "OPERATION_FAILED");
        } finally {
            if (attempted) {
                try {
                    if (diagnosticMinio == null) {
                        Files.deleteIfExists(temporary);
                        if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException();
                    } else {
                        diagnosticMinio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
                        try {
                            diagnosticMinio.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
                            throw new IllegalStateException();
                        } catch (ErrorResponseException missing) {
                            if (!"NoSuchKey".equals(missing.errorResponse().code())) throw missing;
                        }
                    }
                    result.stage("cleanup", "passed");
                } catch (Exception ignored) { result.stage("cleanup", "failed").code("CLEANUP_FAILED"); }
            }
        }
        return result.finish();
    }

    public long countLocation(String location) throws Exception {
        if (!location.startsWith("s3://")) return countPath(checkedLocal(location, false));
        long remote = 1;
        try { minio.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey(location)).build()); }
        catch (ErrorResponseException error) {
            if (!"NoSuchKey".equals(error.errorResponse().code())) throw error;
            remote = 0;
        }
        return remote + countPath(cachedPath(location));
    }

    public long countKnowledgeBasePrefix(Long userId, Long kbId) throws Exception {
        return countPrefix("users/" + userId + "/knowledge/" + kbId + "/");
    }

    public long countUserPrefix(Long userId) throws Exception {
        return countPrefix("users/" + userId + "/");
    }

    private long countPrefix(String prefix) throws Exception {
        if (minio == null) return 0;
        long count = 0;
        for (var result : minio.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(prefix).recursive(true).build())) {
            result.get(); // Includes network/list errors; an unavailable listing is never empty.
            count++;
        }
        return count;
    }

    static long countPath(Path path) throws Exception {
        try { Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException missing) { return 0; }
        // Count the directory itself as a resource too; do not follow symlinks.
        try (var paths = Files.walk(path)) { return paths.count(); }
    }

    private void deletePrefix(String prefix) {
        try {
            var results = minio.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(prefix).recursive(true).build());
            for (var result : results) {
                String key = result.get().objectName();
                String location = "s3://" + bucket + "/" + key;
                minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
                Files.deleteIfExists(cachedPath(location));
            }
        } catch (Exception error) {
            throw new IllegalStateException("对象前缀删除失败", error);
        }
    }

    private void ensureBucket() {
        try {
            if (!minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                minio.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
        } catch (Exception error) {
            throw new IllegalStateException("对象存储初始化失败", error);
        }
    }

    private String objectKey(String location) {
        String prefix = "s3://" + bucket + "/";
        if (!location.startsWith(prefix)) throw new IllegalArgumentException("对象 URI 不属于当前 bucket");
        String key = location.substring(prefix.length());
        if (key.isBlank() || key.contains("../")) throw new IllegalArgumentException("对象 URI 无效");
        return key;
    }

    private Path checkedLocal(String rawPath, boolean requireFile) {
        Path path = Path.of(rawPath).toAbsolutePath().normalize();
        if (!path.startsWith(root) || (requireFile && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
            throw new IllegalArgumentException("文件路径无效");
        }
        Path current = root;
        if (Files.isSymbolicLink(current)) throw new IllegalArgumentException("文件路径无效");
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw new IllegalArgumentException("文件路径无效");
        }
        return path;
    }

    Path cachedPath(String location) throws Exception {
        String suffix = Path.of(objectKey(location)).getFileName().toString();
        Path target = cacheRoot.resolve(hash(location) + "-" + suffix).normalize();
        if (!target.startsWith(cacheRoot)) throw new IllegalArgumentException("对象缓存路径无效");
        return checkedLocal(target.toString(), false);
    }

    private String hash(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes())).substring(0, 24);
    }
}
