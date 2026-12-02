package com.mneme.service;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Original-file recovery bundle, transported in the existing authenticated backup format. */
public final class StorageRecovery {
    public record Entry(String location, String file, long bytes, String sha256) {}
    public record Index(int format, String target, List<Entry> objects) {}
    private final ObjectStorageService storage;
    private final ObjectMapper json = new ObjectMapper();

    public StorageRecovery(ObjectStorageService storage) { this.storage = storage; }

    public Map<String, Object> run(String mode, Path directory) throws Exception {
        if (!List.of("export", "verify", "restore").contains(mode)) throw new IllegalArgumentException();
        directory = directory.toAbsolutePath().normalize();
        requireDirectory(directory);
        if (mode.equals("export")) return export(directory);
        Index index = json.readValue(directory.resolve("index.json").toFile(), Index.class);
        if (index.format() != 1 || !storage.recoveryTarget().equals(index.target()) || index.objects() == null)
            throw new IllegalArgumentException("recovery_target_mismatch");
        var locations = new HashSet<String>();
        // Validate every archived payload and every collision before the first write.
        for (Entry entry : index.objects()) {
            storage.requireManagedOriginal(entry.location());
            if (!locations.add(entry.location()) || !fileName(entry.location()).equals(entry.file())
                    || entry.bytes() < 0 || entry.sha256() == null || !entry.sha256().matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("invalid_recovery_entry");
            Path file = directory.resolve(entry.file());
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)
                    || Files.size(file) != entry.bytes()) throw new IllegalStateException("invalid_recovery_payload");
            try (var stream = Files.newInputStream(file)) {
                if (!digest(stream).equals(entry.sha256())) throw new IllegalStateException("invalid_recovery_digest");
            }
            if (storage.originalExists(entry.location())) verifyOriginal(entry);
            else if (mode.equals("verify")) throw new IllegalStateException("current_original_missing");
        }
        if (mode.equals("verify")) {
            var current = inventory();
            if (!current.keySet().equals(locations)) throw new IllegalStateException("recovery_inventory_changed");
        } else {
            for (Entry entry : index.objects()) {
                if (!storage.originalExists(entry.location()))
                    storage.restoreOriginal(entry.location(), directory.resolve(entry.file()));
                verifyOriginal(entry); // Partial failures are safely resumable, including lost PUT acknowledgements.
            }
        }
        return Map.of("status", mode.equals("verify") ? "verified" : "restored", "objects", locations.size());
    }

    private Map<String, Object> export(Path directory) throws Exception {
        try (var paths = Files.list(directory)) {
            if (paths.findAny().isPresent()) throw new IllegalArgumentException("recovery_destination_not_empty");
        }
        var before = inventory();
        var entries = new ArrayList<Entry>();
        for (var item : before.values()) {
            Path file = directory.resolve(fileName(item.location()));
            try (var stream = storage.openOriginal(item.location())) { Files.copy(stream, file); }
            storage.verifyRetentionObject(item);
            if (Files.size(file) != item.bytes()) throw new IllegalStateException("recovery_object_changed");
            try (var stream = Files.newInputStream(file)) {
                entries.add(new Entry(item.location(), file.getFileName().toString(), item.bytes(), digest(stream)));
            }
        }
        if (!before.equals(inventory())) throw new IllegalStateException("recovery_inventory_changed");
        json.writeValue(directory.resolve("index.json").toFile(), new Index(1, storage.recoveryTarget(), entries));
        return Map.of("status", "exported", "objects", entries.size());
    }

    private Map<String, ObjectStorageService.RetentionObject> inventory() throws Exception {
        var result = new TreeMap<String, ObjectStorageService.RetentionObject>();
        for (var item : storage.retentionInventory()) {
            if (!item.cache()) result.put(item.location(), item);
        }
        return result;
    }

    private void verifyOriginal(Entry entry) throws Exception {
        try (var stream = storage.openOriginal(entry.location())) {
            if (!digest(stream).equals(entry.sha256())) throw new IllegalStateException("recovery_original_conflict");
        }
    }

    private static String fileName(String location) throws Exception {
        return digest(new java.io.ByteArrayInputStream(location.getBytes(java.nio.charset.StandardCharsets.UTF_8))) + ".blob";
    }

    private static String digest(InputStream stream) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[1024 * 1024];
        int read;
        while ((read = stream.read(buffer)) != -1) digest.update(buffer, 0, read);
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void requireDirectory(Path path) {
        for (Path current = path; current != null; current = current.getParent()) {
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(current))
                throw new IllegalArgumentException("unsafe_recovery_directory");
        }
    }
}
