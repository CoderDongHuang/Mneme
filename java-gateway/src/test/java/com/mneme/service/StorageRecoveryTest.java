package com.mneme.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class StorageRecoveryTest {
    @TempDir Path root;

    @Test void corruptPayloadOrExistingConflictPreventsAllRestoresAndRerunIsIdempotent() throws Exception {
        Path files = Files.createDirectory(root.resolve("files"));
        Path directory = Files.createDirectories(files.resolve("7/3"));
        Path first = directory.resolve(UUID.randomUUID() + "-one.txt");
        Path second = directory.resolve(UUID.randomUUID() + "-two.txt");
        Files.writeString(first, "first"); Files.writeString(second, "second");
        var storage = new ObjectStorageService("local", files.toString(), "", "", "", "mneme");
        var recovery = new StorageRecovery(storage);
        Path bundle = Files.createDirectory(root.resolve("bundle"));
        assertThat(recovery.run("export", bundle)).containsEntry("objects", 2);
        recovery.run("verify", bundle);
        var index = new com.fasterxml.jackson.databind.ObjectMapper().readValue(bundle.resolve("index.json").toFile(), StorageRecovery.Index.class);
        Path corrupt = bundle.resolve(index.objects().get(0).file());
        byte[] original = Files.readAllBytes(corrupt);
        Files.delete(first); Files.delete(second);
        Files.writeString(corrupt, "corrupt");
        assertThatThrownBy(() -> recovery.run("restore", bundle)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.exists(first)).isFalse(); assertThat(Files.exists(second)).isFalse();
        Files.write(corrupt, original);
        Files.writeString(second, "new conflicting original");
        assertThatThrownBy(() -> recovery.run("restore", bundle)).hasMessage("recovery_original_conflict");
        assertThat(Files.exists(first)).isFalse(); assertThat(Files.readString(second)).isEqualTo("new conflicting original");
        Files.delete(second);
        recovery.run("restore", bundle); recovery.run("restore", bundle); recovery.run("verify", bundle);
        assertThat(Files.readString(first)).isEqualTo("first"); assertThat(Files.readString(second)).isEqualTo("second");
        var other = new StorageRecovery(new ObjectStorageService("local", root.toString(), "", "", "", "mneme"));
        assertThatThrownBy(() -> other.run("restore", bundle)).hasMessage("recovery_target_mismatch");
    }

    @Test void changedInventoryObjectIsRejectedBeforeDeletion() throws Exception {
        var storage = new ObjectStorageService("local", root.toString(), "", "", "", "mneme");
        Path file = Files.createDirectories(root.resolve("1/2")).resolve(UUID.randomUUID() + "-qa.txt");
        Files.writeString(file, "before");
        var item = storage.retentionInventory().get(0);
        Files.writeString(file, "changed contents");
        assertThatThrownBy(() -> storage.deleteRetentionObject(item)).hasMessage("object_changed_stop_writers");
        assertThat(Files.readString(file)).isEqualTo("changed contents");
    }
}
