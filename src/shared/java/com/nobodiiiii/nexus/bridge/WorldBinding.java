package com.nobodiiiii.nexus.bridge;

import com.google.gson.Gson;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

/** Only the file's containing save determines the runtime paths. */
public final class WorldBinding {
    private static final int SCHEMA = 4;
    private static final Path MAIN = Path.of("nexus/main-binding.json");
    private static final Path STORE = Path.of("nexus/authority");
    private static final Gson JSON = new Gson();

    public int schema;
    public String worldId, authority, sourceWorld, sourceVersion, sourceInstance;

    public static WorldBinding open(Path world, String version, String instance) throws IOException {
        Path root = world.toRealPath();
        WorldBinding existing = existing(root, version);
        if (existing != null) return existing;
        Path file = checkedPath(root, MAIN);
        String id = UUID.randomUUID().toString();
        AtomicFiles.atomicJson(file, AtomicFiles.objectOf("schema", SCHEMA, "worldId", id,
            "sourceVersion", version, "sourceInstance", instance, "sourceWorld", ".", "authority", "nexus/authority/" + id));
        return openMain(file, version);
    }

    /** Read-only counterpart of open. A world selection must not create a binding. */
    public static WorldBinding existing(Path world, String version) throws IOException {
        Path root = world.toRealPath();
        Path file = checkedPath(root, MAIN);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return openMain(file, version);
        Path meta = file.getParent();
        if (Files.exists(meta, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.exists(meta.resolve(ZoneProtocol.PROJECTION_MARKER), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("时区投影只能由主端协调器打开");
            try (var entries = Files.list(meta)) {
                if (entries.findAny().isPresent())
                    throw new IOException("Missing Epoch Nexus main binding in a non-empty save directory");
            }
        }
        return null;
    }

    public static WorldBinding openMain(Path file, String version) throws IOException {
        WorldBinding binding = read(file);
        if (!version.equals(binding.sourceVersion))
            throw new IOException("Open the native world with its original Minecraft version");
        return binding;
    }

    public static WorldBinding read(Path file) throws IOException {
        file = file.toAbsolutePath().normalize();
        if (!file.endsWith(MAIN)) throw new IOException("Expected a main world binding");
        Path root = file.getParent().getParent().toRealPath();
        file = checkedPath(root, MAIN);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16384)
            throw new IOException("Missing or oversized Epoch Nexus world binding");
        try {
            WorldBinding binding = JSON.fromJson(Files.readString(file), WorldBinding.class);
            if (binding == null || binding.schema != SCHEMA || !UUID.fromString(binding.worldId).toString().equals(binding.worldId)
                    || binding.sourceVersion == null || binding.sourceVersion.isEmpty() || binding.sourceInstance == null
                    || !binding.sourceInstance.matches("[A-Za-z0-9_.-]{1,128}") || !".".equals(binding.sourceWorld)
                    || !("nexus/authority/" + binding.worldId).equals(binding.authority))
                throw new IOException("Unsupported or invalid Epoch Nexus world binding");
            binding.sourceWorld = root.toString();
            binding.authority = checkedPath(root, STORE.resolve(binding.worldId)).toString();
            return binding;
        } catch (RuntimeException bad) { throw new IOException("Malformed world binding", bad); }
    }

    private static Path checkedPath(Path root, Path relative) throws IOException {
        for (Path part : relative) {
            root = root.resolve(part);
            if (!Files.notExists(root, LinkOption.NOFOLLOW_LINKS) && !root.equals(root.toRealPath()))
                throw new IOException("Redirected Epoch Nexus save path: " + root);
        }
        return root;
    }
}
