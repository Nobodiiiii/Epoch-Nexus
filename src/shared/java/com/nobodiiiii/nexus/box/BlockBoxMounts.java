package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Persistent mount identity. A guest always reopens the same native world for this manifest. */
public final class BlockBoxMounts {
    private BlockBoxMounts() {}

    static final ConcurrentHashMap<Path, Mount> MOUNTS = new ConcurrentHashMap<>();
    public static final String MARKER = "nexus/box-native.json";
    public static final String INVENTORY = "nexus/box-inventory.json";

    /** Check an ordinary player's selection before starting an integrated server.
     * Never acquire a session, create directories, repair a marker or change a lease.
     * Managed peer worlds have their own admission and must not use this entry. */
    public static void checkOffline(Path save, String version) throws IOException {
        checkOffline(save, version, "请先在 features.json 恢复跨端会话。");
    }

    public static void checkOffline(Path save, String version, String recovery) throws IOException {
        if (Files.notExists(save.resolve("nexus"), LinkOption.NOFOLLOW_LINKS)) return;
        Path root = save.toRealPath();
        WorldBinding.existing(root, version);
        BlockBoxManifest box = registration(root, true);
        if (box != null && box.state() != BlockBoxManifest.State.ARCHIVED
                || Files.exists(root.resolve("nexus/column-zones")))
            throw new IOException("此存档含时区挂载，" + recovery);
    }

    public static BlockBoxManifest checkMain(Path save, String version, String instance) throws IOException {
        if (Files.notExists(save.resolve("nexus"),LinkOption.NOFOLLOW_LINKS)) return null;
        Path main = save.toRealPath();
        WorldBinding.existing(main,version);
        var manifest = registration(main,true);
        if (manifest == null) return null;
        if (!com.nobodiiiii.nexus.Features.SPACE && (!manifest.spaces().isEmpty()
                || manifest.bounds().terrain().parts().stream().anyMatch(part -> part.plotId() != null)))
            throw new IOException("此存档有移动空间归属，请先恢复 Nexus 移动空间互通。");
        if (!manifest.mainInstanceId().equals(instance)) throw new IOException("此世界的时区已绑定其他主实例");
        if (manifest.state() != BlockBoxManifest.State.ARCHIVED) WorldOwners.load(main).peer(manifest);
        return manifest;
    }

    public static BlockBoxManifest registered(Path main) throws IOException {
        return registration(main,false);
    }

    private static BlockBoxManifest registration(Path main,boolean requireMain) throws IOException {
        Path marker = main.resolve(MARKER);
        if (Files.notExists(marker,LinkOption.NOFOLLOW_LINKS)) marker = main.resolve(INVENTORY);
        if (Files.notExists(marker,LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS) || !AtomicFiles.inside(marker,main)
                || Files.size(marker)>4096) throw new IOException("原生时区挂载标记无效");
        try {
            var identity = AtomicFiles.readObject(marker);
            var peer = identity.get("peer");
            if (peer == null || !peer.isJsonPrimitive() || !peer.getAsJsonPrimitive().isBoolean())
                throw new IOException("原生时区挂载角色无效");
            if (peer.getAsBoolean()) {
                if (requireMain) throw new IOException("客端存档只能由主端协调器打开");
                return null;
            }
            return BlockBoxManifest.load(main, BoxJson.uuid(identity.get("zone")));
        } catch (RuntimeException malformed) {
            throw new IOException("原生时区挂载标记无法读取",malformed);
        }
    }

    public static Mount prepare(Path mainWorld, UUID zoneId, boolean special) throws IOException {
        Path main = mainWorld.toRealPath();
        var manifest = BlockBoxManifest.load(main, zoneId);
        if (manifest.state() == BlockBoxManifest.State.ARCHIVED) throw new IOException("方块盒已归档");
        Path root = special ? manifest.peerWorld(main).toRealPath() : main;
        if (special && (!root.startsWith(main) || root.equals(main))) throw new IOException("时区须使用独立原生存档");
        Path marker = root.resolve(MARKER);
        if (Files.isRegularFile(marker)) {
            var identity = AtomicFiles.readObject(marker);
            UUID previous = BoxJson.uuid(identity.get("zone"));
            if (identity.get("peer").getAsBoolean() != special) throw new IOException("原生挂载角色不符");
            if (!previous.equals(zoneId)) {
                var old = BlockBoxManifest.load(main,previous);
                if (old.state() != BlockBoxManifest.State.ARCHIVED)
                    throw new IOException("原生存档已登记另一处未归档方块盒");
                if (special && (!old.peerWorld(main).equals(root) || !old.targetInstanceId().equals(manifest.targetInstanceId())))
                    throw new IOException("原生存档属于另一实例");
            }
        }
        var mount = new Mount(main, root, manifest, special);
        var previousMount = MOUNTS.putIfAbsent(root, mount);
        if (previousMount != null) {
            var previous = registered(main);
            if (special || previous == null || previous.state() != BlockBoxManifest.State.ARCHIVED
                || !MOUNTS.replace(root, previousMount, mount)) throw new IOException("方块盒原生目录正在挂载");
        }
        try {
            AtomicFiles.atomicJson(marker, AtomicFiles.objectOf("zone", zoneId, "peer", special));
        } catch (IOException failed) {
            mount.close();
            throw failed;
        }
        return mount;
    }

    public record Mount(Path mainWorld, Path world, BlockBoxManifest manifest, boolean special) implements AutoCloseable {
        @Override public void close() {
            MOUNTS.remove(world, this);
        }
    }

    /** Open an existing registration in the game's own server process. */
    public static Mount open(Path save) throws IOException {
        Path root = save.toRealPath();
        Mount previous = MOUNTS.get(root);
        if (previous != null) return previous;
        var result = readMount(root);
        previous = MOUNTS.putIfAbsent(root, result);
        return previous == null ? result : previous;
    }

    /** Read an existing registration without attaching it to a server. */
    static Mount readMount(Path root) throws IOException {
        var identity = AtomicFiles.readObject(root.resolve(MARKER));
        UUID zone = BoxJson.uuid(identity.get("zone"));
        boolean peer = identity.get("peer").getAsBoolean();
        Path main = peer ? root.getParent().getParent().getParent().getParent().toRealPath() : root;
        var manifest = BlockBoxManifest.load(main, zone);
        if (peer && !manifest.peerWorld(main).equals(root)) throw new IOException("时区原生目录标识不符");
        return new Mount(main, root, manifest, peer);
    }
}
