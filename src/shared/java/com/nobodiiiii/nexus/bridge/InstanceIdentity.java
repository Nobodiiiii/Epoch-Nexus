package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.runtime.AtomicFiles;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** A profile owns one random UUID, independent of its launcher, name and drive. */
final class InstanceIdentity implements AutoCloseable {
    private final FileChannel registry;
    private final FileLock claim;
    final String id;

    private InstanceIdentity(FileChannel registry, FileLock claim, UUID uuid) {
        this.registry = registry;
        this.claim = claim;
        id = uuid.toString();
    }

    static Path registryDirectory() {
        String local = System.getenv("LOCALAPPDATA");
        return Path.of(local == null ? System.getProperty("user.home") : local).resolve("Nexus");
    }

    // The caller first holds the game directory lock. A copied profile can carry the same
    // UUID, so also reserve a byte in a user-local file for the lifetime of this client.
    static InstanceIdentity acquire(Path game, String version, Path directory) throws IOException {
        Path meta = game.toRealPath().resolve("nexus");
        Path file = meta.resolve("instance.json");
        if (!meta.equals(meta.toRealPath())) throw new IOException("Redirected profile metadata");
        boolean create = Files.notExists(file, NOFOLLOW_LINKS);
        UUID uuid = create ? UUID.randomUUID() : read(file, version);
        Path root = directory.toAbsolutePath().normalize();
        Files.createDirectories(root);
        if (!root.equals(root.toRealPath())) throw new IOException("Redirected instance registry");
        FileChannel registry = FileChannel.open(root.resolve("instances.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
        try {
            FileLock claim;
            try { claim = registry.tryLock(uuid.getLeastSignificantBits() & ((1L << 53) - 1), 1, false); }
            catch (OverlappingFileLockException duplicate) { claim = null; }
            if (claim == null)
                throw new IOException("Duplicate Epoch Nexus instance ID. Close the other instance or remove nexus/instance.json from the new copy only.");
            if (create) AtomicFiles.atomicJson(file, AtomicFiles.objectOf("schema", 2, "minecraftVersion", version, "id", uuid));
            return new InstanceIdentity(registry, claim, uuid);
        } catch (IOException | RuntimeException failure) {
            registry.close();
            throw failure;
        }
    }

    private static UUID read(Path file, String version) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !file.equals(file.toRealPath()) || Files.size(file) > 16384)
            throw new IOException("Invalid Epoch Nexus instance file");
        try {
            var data = AtomicFiles.readObject(file);
            String id = data.get("id").getAsString();
            UUID uuid = UUID.fromString(id);
            if (data.get("schema").getAsInt() != 2 || !version.equals(data.get("minecraftVersion").getAsString())
                    || uuid.version() != 4 || uuid.variant() != 2 || !uuid.toString().equals(id))
                throw new IOException("Mismatched Epoch Nexus profile identity in nexus/instance.json");
            return uuid;
        } catch (RuntimeException invalid) { throw new IOException("Invalid nexus/instance.json", invalid); }
    }

    @Override public void close() throws IOException {
        try (registry; claim) {}
    }
}
