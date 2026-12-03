package com.mneme.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Owns one bounded archive operation, including its temporary files and permit. */
public final class ArchiveWorkspace implements AutoCloseable {
    static final long MAX_COMPRESSED_BYTES = 50L * 1024 * 1024;
    private static final long DISK_RESERVATION = 250L * 1024 * 1024;
    private static final Semaphore PERMITS = new Semaphore(2);
    private static long reservedBytes;
    private final Path directory;
    private boolean closed;
    private int nextFile;

    private ArchiveWorkspace(Path directory) {
        this.directory = directory;
    }

    public static synchronized ArchiveWorkspace open() throws IOException {
        if (!PERMITS.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "归档处理已达到并发上限，请稍后再试");
        }
        try {
            Path root = Path.of(System.getProperty("java.io.tmpdir"));
            if (Files.getFileStore(root).getUsableSpace() < reservedBytes + DISK_RESERVATION) {
                throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "归档临时空间不足");
            }
            Path directory = Files.createTempDirectory(root, "mneme-archive-");
            reservedBytes += DISK_RESERVATION;
            return new ArchiveWorkspace(directory);
        } catch (IOException | RuntimeException error) {
            PERMITS.release();
            throw error;
        }
    }

    public Path archivePath() {
        return directory.resolve("archive.zip");
    }

    Path newEntry() throws IOException {
        return Files.createFile(directory.resolve("entry-" + nextFile++));
    }

    public void stage(InputStream input) throws IOException {
        try (var output = archiveOutput()) {
            input.transferTo(output);
        }
        if (Files.size(archivePath()) == 0) throw new IllegalArgumentException("归档包不能为空");
    }

    OutputStream archiveOutput() throws IOException {
        return new java.io.FilterOutputStream(Files.newOutputStream(archivePath())) {
            private long bytes;

            @Override public void write(int value) throws IOException {
                write(new byte[] { (byte) value }, 0, 1);
            }

            @Override public void write(byte[] buffer, int offset, int length) throws IOException {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                if (bytes + length > MAX_COMPRESSED_BYTES) throw new IllegalArgumentException("归档包压缩后超过 50MB 限制");
                out.write(buffer, offset, length);
                bytes += length;
            }
        };
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        IOException failure = null;
        try (var paths = Files.list(directory)) {
            for (Path path : paths.toList()) {
                try { Files.deleteIfExists(path); }
                catch (IOException error) { failure = error; }
            }
        } catch (IOException error) {
            failure = error;
        }
        try { Files.deleteIfExists(directory); }
        catch (IOException error) { failure = error; }
        synchronized (ArchiveWorkspace.class) {
            reservedBytes -= DISK_RESERVATION;
            PERMITS.release();
        }
        if (failure != null) throw failure;
    }
}
