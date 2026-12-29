package com.nobodiiiii.nexus.box;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.MigrationRules;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.SectionOwners;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Save-local native worlds. Only the coordinator allocates slots. A lease
 * may change after a full return, while the native directory remains stable. */
public record WorldOwners(UUID worldId,long revision,List<Owner> slots) {
    private static final String TABLE = "nexus/owners.json";

    public record Owner(int slot,String version,String instance,String loader,UUID lease) {
        public Owner {
            if (slot < 0 || slot >= SectionOwners.SLOTS || (slot == 0) != (lease == null)
                    || !GameVersion.supports(version,GameVersion.Feature.NATIVE_BOX)
                    || GameVersion.loaders(version).stream().noneMatch(loader::equalsIgnoreCase))
                throw new IllegalArgumentException("无效原生版本槽");
            BlockBoxManifest.requireInstance(instance);
            loader = loader.toLowerCase(Locale.ROOT);
        }

        public Path nativeRoot(Path main) { return slot == 0 ? main : peerWorld(main,version); }

        private void require(String version,String instance,String loader) throws IOException {
            if (!this.version.equals(version) || !this.instance.equals(instance) || !this.loader.equalsIgnoreCase(loader))
                throw new IOException("原生世界 " + this.version + " 已绑定 " + this.instance + " (" + this.loader + ")");
        }
    }

    public WorldOwners {
        if (worldId == null || revision < 1 || slots.isEmpty() || slots.size() > SectionOwners.SLOTS)
            throw new IllegalArgumentException("无效原生世界表");
        var versions = new HashSet<String>();
        var instances = new HashSet<String>();
        var leases = new HashSet<UUID>();
        var ordered = new ArrayList<>(slots);
        ordered.sort(Comparator.comparingInt(Owner::slot));
        for (int i=0; i<ordered.size(); i++) {
            var owner = ordered.get(i);
            if (owner.slot != i || !versions.add(owner.version) || !instances.add(owner.instance) || !leases.add(owner.lease))
                throw new IllegalArgumentException("原生所有者不能重复或缺失");
        }
        slots = List.copyOf(ordered);
    }

    public static Path peerWorld(Path main,String version) {
        GameVersion.require(version);
        return main.resolve("nexus").resolve("owners").resolve(version).resolve("peer-world");
    }

    public int mask() { return (1 << slots.size())-1; }
    public Owner find(String version) {
        for (var owner : slots) if (owner.version.equals(version)) return owner;
        return null;
    }

    public Owner peer(BlockBoxManifest m) throws IOException {
        var peer = find(m.targetVersion());
        if (!slots.get(0).instance.equals(m.mainInstanceId()) || peer == null || peer.slot == 0
                || !peer.instance.equals(m.targetInstanceId()) || !peer.lease.equals(m.zoneId()))
            throw new IOException("原生版本表与时区清单身份不一致");
        return peer;
    }

    public JsonObject json() {
        var list = new JsonArray();
        for (var owner : slots) {
            var entry = AtomicFiles.objectOf("slot",owner.slot,"version",owner.version,
                "instance",owner.instance,"loader",owner.loader);
            if (owner.lease != null) entry.addProperty("lease",owner.lease.toString());
            list.add(entry);
        }
        return AtomicFiles.objectOf("schema",1,"world",worldId,"revision",revision,"owners",list);
    }

    public static WorldOwners load(Path main) throws IOException {
        var binding = WorldBinding.read(main.resolve("nexus/main-binding.json"));
        Path table = main.resolve(TABLE);
        if (!AtomicFiles.inside(table,main) || !Files.isRegularFile(table,LinkOption.NOFOLLOW_LINKS)
                || Files.size(table) > 16384) throw new IOException("原生版本表缺失或路径无效");
        try {
            var root = AtomicFiles.readObject(table);
            if (BoxJson.integer(root.get("schema")) != 1 || !binding.worldId.equals(BoxJson.string(root.get("world"))))
                throw new IOException("原生版本表格式或存档标识不符");
            var slots = new ArrayList<Owner>();
            for (var element : root.getAsJsonArray("owners")) {
                var row = element.getAsJsonObject();
                slots.add(new Owner(BoxJson.integer(row.get("slot")),BoxJson.string(row.get("version")),
                    BoxJson.string(row.get("instance")),BoxJson.string(row.get("loader")),
                    row.has("lease") ? BoxJson.uuid(row.get("lease")) : null));
            }
            var result = new WorldOwners(BoxJson.uuid(root.get("world")),BoxJson.number(root.get("revision")),slots);
            var host = result.slots.get(0);
            host.require(binding.sourceVersion,binding.sourceInstance,host.loader);
            return result;
        } catch (RuntimeException bad) { throw new IOException("原生版本表损坏",bad); }
    }

    /** Publish before either native end opens the save. No global game lock is
     * held across loading, registry enumeration, block edits, or network I/O. */
    public static synchronized WorldOwners enroll(Path main,BlockBoxManifest m,String version,
                                                   String hostLoader,String peerLoader) throws IOException {
        var binding = WorldBinding.read(main.resolve("nexus/main-binding.json"));
        if (!binding.sourceVersion.equals(version) || !binding.sourceInstance.equals(m.mainInstanceId())
                || version.equals(m.targetVersion()) || m.state() == BlockBoxManifest.State.ARCHIVED)
            throw new IOException("主存档身份或目标版本无效");
        Path table = main.resolve(TABLE), lock = main.resolve("nexus/owners.lock");
        if (!AtomicFiles.inside(table,main) || !AtomicFiles.inside(lock,main))
            throw new IOException("原生版本表路径无效");
        try (var channel = FileChannel.open(lock,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
             var ignored = channel.lock()) {
            if (m.reload(main) != m) throw new IOException("登记前原生时区已变化");
            var current = Files.exists(table,LinkOption.NOFOLLOW_LINKS) ? load(main) : null;
            var slots = new ArrayList<Owner>();
            if (current != null) slots.addAll(current.slots);
            else slots.add(new Owner(0,version,m.mainInstanceId(),hostLoader,null));
            slots.get(0).require(version,m.mainInstanceId(),hostLoader);
            int slot = slots.size();
            for (var old : slots) {
                if (old.instance.equals(m.targetInstanceId()) && !old.version.equals(m.targetVersion()))
                    throw new IOException("同一实例不能持有多个版本");
                if (!old.version.equals(m.targetVersion())) continue;
                old.require(m.targetVersion(),m.targetInstanceId(),peerLoader);
                if (old.lease.equals(m.zoneId())) return current;
                if (!retired(main,old)) throw new IOException("本版本已有原生世界，新增区域须复用当前会话");
                slot = old.slot;
            }
            if (slot == SectionOwners.SLOTS) {
                // Only fully archived owners can relinquish a slot. Never recycle
                // the native directory, profile pin or any live ownership.
                for (int i=1; i<slots.size(); i++) if (retired(main,slots.get(i))) { slot = i; break; }
                if (slot == SectionOwners.SLOTS) throw new IOException("同一存档最多同时运行四个版本");
            }
            NativeSaveBarrier.beforeEnrollment(main);
            var owner = new Owner(slot,m.targetVersion(),m.targetInstanceId(),peerLoader,m.zoneId());
            profile(main,UUID.fromString(binding.worldId),owner,null);
            if (slot == slots.size()) slots.add(owner);
            else slots.set(slot,owner);
            var next = new WorldOwners(UUID.fromString(binding.worldId),current == null ? 1 : Math.incrementExact(current.revision),slots);
            AtomicFiles.atomicJson(table,next.json());
            return next;
        }
    }

    private static boolean retired(Path main,Owner owner) throws IOException {
        var old = BlockBoxManifest.load(main,owner.lease);
        return old.state() == BlockBoxManifest.State.ARCHIVED && old.targetVersion().equals(owner.version)
            && old.targetInstanceId().equals(owner.instance);
    }

    /** A standalone native directory has no world binding. Joined runtimes
     * check their local registration before editing any block or opening a port. */
    public static void verifyNative(Path main,BlockBoxManifest m,boolean guest,
                                    java.util.function.Supplier<MigrationRules.Environment> environment) throws IOException {
        if (!Files.exists(main.resolve("nexus/main-binding.json")) && !Files.exists(main.resolve(TABLE))) return;
        var table = load(main);
        var peer = table.peer(m);
        var owner = guest ? peer : table.slots.get(0);
        var env = environment.get();
        owner.require(env.version(),guest ? m.targetInstanceId() : m.mainInstanceId(),env.loader());
        profile(main,table.worldId,owner,env.registry());
    }

    private static void profile(Path main,UUID world,Owner owner,String registry) throws IOException {
        var profile = peerWorld(main,owner.version).getParent().resolve("profile.json");
        if (!AtomicFiles.inside(profile,main)) throw new IOException("原生注册表绑定路径无效");
        var pin = AtomicFiles.objectOf("schema",1,"world",world,"version",owner.version,
            "instance",owner.instance,"loader",owner.loader);
        if (registry != null) pin.addProperty("registry",registry);
        if (Files.notExists(profile,LinkOption.NOFOLLOW_LINKS)) {
            if (registry != null) AtomicFiles.atomicJson(profile,pin);
            return;
        }
        if (!Files.isRegularFile(profile,LinkOption.NOFOLLOW_LINKS) || Files.size(profile) > 4096)
            throw new IOException("原生注册表绑定路径无效");
        var stored = AtomicFiles.readObject(profile);
        if (registry == null) stored.remove("registry");
        if (!stored.equals(pin))
            throw new IOException(owner.version + " 实例、模组或注册表与原生世界绑定不符");
    }

    public static int peerSlot(Path main,BlockBoxManifest m) throws IOException {
        if (!Files.exists(main.resolve("nexus/main-binding.json")) && !Files.exists(main.resolve(TABLE))) return 1;
        return load(main).peer(m).slot;
    }

    /** Same lock order as enrollment. No native or network calls occur under this lock. */
    void ifCurrent(Path main,BlockBoxManifest.Checked action) throws IOException {
        Path lock = main.resolve("nexus/owners.lock");
        if (!AtomicFiles.inside(lock,main)) throw new IOException("原生版本表锁路径无效");
        synchronized (WorldOwners.class) {
            try (var channel = FileChannel.open(lock,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
                 var ignored = channel.lock()) {
                if (!equals(load(main))) throw new IOException("原生版本表已经变化");
                action.run();
            }
        }
    }
}
