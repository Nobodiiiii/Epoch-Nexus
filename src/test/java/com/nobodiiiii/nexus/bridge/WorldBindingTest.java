package com.nobodiiiii.nexus.bridge;

import com.google.gson.Gson;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneAccess;
import com.nobodiiiii.nexus.runtime.ZoneProjectionSave;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

public final class WorldBindingTest {
    private static final String MAIN = "nexus/main-binding.json";

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("nexus-binding-").toRealPath();
        try {
            for (String version : new String[]{"1.18.2", "1.20.1"}) {
                Path launcher = Files.createDirectories(root.resolve(version).resolve(".minecraft"));
                Path original = Files.createDirectories(launcher.resolve("saves/original"));
                var binding = open(original, version);
                String id = binding.worldId;
                Path store = Path.of(binding.authority);
                Files.createDirectories(store);
                Files.writeString(store.resolve("sentinel"), "original");
                checkRelative(original, id);

                String scope = "zone:" + UUID.randomUUID();
                Path first = column(binding, scope);
                Files.writeString(first.resolve("sentinel"), "A");
                Path copy = launcher.resolve("saves/copy");
                try (var paths = Files.walk(original)) {
                    for (Path path : paths.toList()) Files.copy(path, copy.resolve(original.relativize(path)));
                }
                Path second = column(open(copy, version), scope);
                check(second.startsWith(copy) && Files.readString(second.resolve("sentinel")).equals("A"), "column not copied");
                Files.writeString(second.resolve("sentinel"), "B");
                check(Files.readString(first.resolve("sentinel")).equals("A"), "copied column wrote the original");
                checkLocal(copy, open(copy, version), id);
                check(!Files.exists(store.resolve("active-world.lock")), "copy locked the original");

                var resolved = WorldBinding.read(copy.resolve(MAIN));
                ZoneAccess.mainBinding(copy.toString(), id, resolved.authority);
                checkRelative(copy, id);
                Files.writeString(copy.resolve(MAIN), new Gson().toJson(binding));
                reject(copy, version);
                check(Files.readString(store.resolve("sentinel")).equals("original"), "original modified");
                Files.writeString(copy.resolve(MAIN), Files.readString(original.resolve(MAIN)));

                Path moved = Files.move(original, root.resolve("moved-" + version));
                checkLocal(moved, open(moved, version), id);
                checkRelative(moved, id);
                Path relocated = column(open(moved, version), scope);
                check(relocated.startsWith(moved) && Files.readString(relocated.resolve("sentinel")).equals("A"),
                    "moved world lost its column projection");
                check(!Files.exists(original), "old save directory recreated");
                Path renamed = Files.move(moved, root.resolve("renamed-" + version));
                checkLocal(renamed, open(renamed, version), id);
                check(!Files.exists(moved), "previous location recreated");

                var invalid = AtomicFiles.readObject(copy.resolve(MAIN));
                for (String path : new String[]{"../original/nexus/authority/" + id,
                        "nexus/authority/" + UUID.randomUUID(), store.toString()}) {
                    invalid.addProperty("authority", path);
                    AtomicFiles.atomicJson(copy.resolve(MAIN), invalid);
                    reject(copy, version);
                }

                var invalidSchema = AtomicFiles.readObject(renamed.resolve(MAIN));
                invalidSchema.addProperty("schema", 0);
                AtomicFiles.atomicJson(copy.resolve(MAIN), invalidSchema);
                reject(copy, version);
                Files.delete(copy.resolve(MAIN));
                reject(copy, version);
            }
            System.out.println("PASS save-relative binding, column copy isolation, relocation, invalid binding rejection and guest preflight");
        } finally {
            TestFiles.deleteTree(root);
        }
    }

    private static Path column(WorldBinding binding, String scope) throws IOException {
        String target = binding.sourceVersion.equals("1.18.2") ? "1.20.1" : "1.18.2";
        var marker = objectOf("world", "Epoch Nexus Zone " + scope.substring(5), "worldId", binding.worldId,
            "scopeId", scope, "instanceId", "guest", "version", target, "profileFingerprint", "guest/" + target,
            "dimension", "minecraft:overworld", "chunkX", -4, "chunkZ", 6);
        var grant = objectOf("worldId", binding.worldId, "authority", binding.authority, "scope", scope,
            "columnNative", binding.sourceWorld, "marker", marker, "username", "fixture", "player", UUID.randomUUID());
        ZoneAccess.preflight(grant);
        return ZoneProjectionSave.prepare(Path.of(binding.sourceWorld), target, grant, objectOf("seed", 17, "fields", objectOf()));
    }

    private static WorldBinding open(Path world, String version) throws IOException {
        return WorldBinding.open(world, version, "host");
    }

    private static void checkLocal(Path world, WorldBinding binding, String id) throws IOException {
        Path local = world.resolve("nexus/authority").resolve(id);
        check(binding.worldId.equals(id) && Path.of(binding.sourceWorld).equals(world)
            && Path.of(binding.authority).equals(local), "binding resolved outside current save");
        try (WorldSession ignored = WorldSession.open(Path.of(binding.authority), "host", false)) {
            check(Files.isRegularFile(local.resolve("active-world.lock")), "missing local lock");
        }
    }

    private static void checkRelative(Path world, String id) throws IOException {
        var json = AtomicFiles.readObject(world.resolve(MAIN));
        check(json.get("sourceWorld").getAsString().equals(".")
            && json.get("authority").getAsString().equals("nexus/authority/" + id), "absolute path persisted");
    }

    private static void reject(Path world, String version) throws IOException {
        try { open(world, version); }
        catch (IOException expected) { return; }
        throw new AssertionError("unsafe binding accepted");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
