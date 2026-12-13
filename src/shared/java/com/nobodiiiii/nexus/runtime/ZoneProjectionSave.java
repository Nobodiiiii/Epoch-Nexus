package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Set;
import java.util.UUID;

public final class ZoneProjectionSave {
    public static Path directory(Path main, String scope) throws IOException {
        if (ZoneProtocol.MAIN.equals(ZoneProtocol.requireScope(scope))) throw new IOException("Invalid projection identity");
        UUID zone = UUID.fromString(scope.substring(5));
        return main.resolve("nexus/column-zones").resolve(zone.toString()).resolve("peer-world");
    }

    public static Path prepare(Path main, String version, JsonObject grant, JsonObject definition) throws IOException {
        String scope = grant.get("scope").getAsString();
        if (!main.toString().equals(grant.get("columnNative").getAsString()))
            throw new IOException("Projection grant belongs to another save");
        Path save = directory(main, scope);
        String name = "Epoch Nexus Zone " + scope.substring(5);
        var marker = grant.getAsJsonObject("marker");
        if (!marker.keySet().equals(Set.of("world", "scopeId", "instanceId", "worldId", "version",
                "profileFingerprint", "dimension", "chunkX", "chunkZ"))
                || !scope.equals(marker.get("scopeId").getAsString()) || !version.equals(marker.get("version").getAsString())
                || !grant.get("worldId").equals(marker.get("worldId")) || !name.equals(marker.get("world").getAsString()))
            throw new IOException("Projection identity differs from grant");
        Path folder = save.getParent();
        if (!AtomicFiles.resolve(folder).equals(folder)) throw new IOException("Projection directory is redirected");
        Files.createDirectories(folder);
        if (!folder.equals(folder.toRealPath())) throw new IOException("Projection directory is redirected");
        if (Files.exists(save, LinkOption.NOFOLLOW_LINKS)) {
            Path identity = save.resolve("nexus").resolve(ZoneProtocol.PROJECTION_MARKER);
            if (!save.equals(save.toRealPath()) || !identity.equals(identity.toRealPath())
                || !AtomicFiles.readObject(identity).equals(marker))
                throw new IOException("Existing projection belongs to another Epoch Nexus world");
            try (FileChannel channel = FileChannel.open(save.resolve("session.lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock lock = channel.tryLock()) {
                if (lock == null) throw new IOException("投影 session.lock 仍被占用: " + save);
                Path level = save.resolve("level.dat"), previous = save.resolve("level.dat_old");
                if (!readableLevel(level) && !readableLevel(previous)) {
                    Path staged = Files.createTempDirectory(save, "nexus-level-");
                    try {
                        writeLevel(version, grant, definition, name, staged);
                        Path saved = null;
                        if (Files.exists(level, LinkOption.NOFOLLOW_LINKS)) {
                            saved = save.resolve("level.dat.nexus-invalid-" + UUID.randomUUID());
                            Files.move(level, saved, StandardCopyOption.ATOMIC_MOVE);
                        }
                        try {
                            Files.move(staged.resolve("level.dat"), level, StandardCopyOption.ATOMIC_MOVE);
                        } catch (IOException failed) {
                            if (saved != null && Files.notExists(level)) try { Files.move(saved, level); }
                            catch (IOException rollback) { failed.addSuppressed(rollback); }
                            throw failed;
                        }
                    } finally {
                        Files.deleteIfExists(staged.resolve("level.dat"));
                        Files.deleteIfExists(staged);
                    }
                }
            } catch (OverlappingFileLockException busy) {
                throw new IOException("投影 session.lock 仍被占用: " + save, busy);
            }
            return save;
        }
        Path staged = Files.createTempDirectory(folder, "nexus-projection-");
        try {
            writeLevel(version, grant, definition, name, staged);
            AtomicFiles.atomicJson(staged.resolve("nexus").resolve(ZoneProtocol.PROJECTION_MARKER), marker);
            Files.move(staged, save, StandardCopyOption.ATOMIC_MOVE);
            return save;
        } finally {
            if (Files.isDirectory(staged)) try (var paths = Files.walk(staged)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static boolean readableLevel(Path file) throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("无效的投影存档元数据: " + file);
        try {
            LevelNbt.seed(file);
            return true;
        } catch (java.io.EOFException | java.util.zip.ZipException | IllegalArgumentException malformed) {
            return false;
        }
    }

    private static void writeLevel(String version, JsonObject grant, JsonObject definition, String name, Path staged) throws IOException {
        var marker = grant.getAsJsonObject("marker");
        int x = Math.addExact(Math.multiplyExact(marker.get("chunkX").getAsInt(), 16), 8);
        int z = Math.addExact(Math.multiplyExact(marker.get("chunkZ").getAsInt(), 16), 8);
        JsonObject setup = WorldDefinition.overlay(definition, AtomicFiles.objectOf("SpawnX", x, "SpawnZ", z));
        if (!SaveFormat.writeZoneLevel(version, staged, name, grant.get("username").getAsString(),
            grant.get("player").getAsString(), setup.get("seed").getAsLong(), setup)) throw new IOException("Projection save already exists");
    }

    private ZoneProjectionSave() {}
}
