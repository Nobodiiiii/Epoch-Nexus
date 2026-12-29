package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.*;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Real authenticated transport. Only the chunk map and native inventory are fixtures. */
public final class BoxProjectionRuntimeTest {
    private static final long TILE = ZoneCells.pack(-1, 65, 1), ORE = ZoneCells.pack(0, 65, 1);
    private static final int MACHINE = new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY,
        ProxyBlockFlags.CollisionShape.FULL, true, 2, ProxyBlockFlags.CAP_ITEM).pack();

    private static final class Endpoint implements BoxProjection.Host, ProxySections.Access, AutoCloseable {
        BlockBoxManifest manifest;
        final boolean guest;
        final Path world;
        final Thread thread = Thread.currentThread();
        final Map<Long, Integer> nativeFlags = new HashMap<>(), projected = new HashMap<>();
        final BoxProjection projection = new BoxProjection(this);
        int time, reads, patches;
        final Map<ChunkKey,String[]> columns = new HashMap<>();
        final BiomeGrid.Access adapter = new BiomeGrid.Access() {
            public Set<String> registry() { return Set.of("minecraft:forest", "minecraft:river"); }
            public BiomeGrid read(ChunkKey key) {
                var ids = columns.computeIfAbsent(key, k -> {
                    var values = new String[256];
                    Arrays.fill(values, guest ? "minecraft:the_void" : "minecraft:forest");
                    return values;
                });
                return new BiomeGrid(key, ids.clone());
            }
            public String natural(int x, int y, int z) { throw new AssertionError(); }
            public void write(BiomeGrid grid) { columns.put(grid.key(), grid.names()); }
        };
        public BiomeGrid.Access biomes() { return adapter; }
        boolean asleep = true;
        ProxySections current;

        Endpoint(Path world, BlockBoxManifest manifest, boolean guest) {
            this.world = world;
            this.manifest = manifest;
            this.guest = guest;
            rebuild();
            projection.enable(endpoint -> { throw new AssertionError("A read must not debit an inventory"); }, Runnable::run, true);
            admit(true);
        }
        public BlockBoxManifest manifest() { return manifest; }
        public boolean special() { return guest; }
        public Path mainWorld() { return world; }
        public ProxySections sections() { return current; }
        public ProxySections.Access access() { return this; }
        public void rebuild() { current = new ProxySections(manifest.bounds().spatial(0, 256), guest, current); }
        public void relayout(BoxExchange exchange) {
            exchange.relayout(manifest, manifest.bounds().spatial(0, 256));
            patches++;
        }
        public void refresh(BlockBoxManifest next) {
            var old = manifest;
            if (!BoxProjection.accepts(old, next)) return;
            manifest = next;
            projection.geometry(old);
        }
        public boolean resident(boolean allow) { return true; }
        public boolean waitingForReceipt() { return false; }
        public void tickCells() {}
        public void dormant(boolean value) { asleep = value; }
        public BoxWire.Stock inspect(BoxWire.Stock query) {
            reads++;
            check(query.position() == TILE && !guest);
            return new BoxWire.Stock(query.id(), TILE, query.kind(), query.face(), true, true,
                List.of(new Resource(Kind.ITEM, "minecraft:iron_ingot", 7, "")));
        }
        public boolean nativeReady() { return true; }
        public boolean projectionReady() { return projection.ready(); }
        public void admit(boolean value) { projection.admit(value); }
        public String migrationIssue() { return null; }
        public boolean transfersIdle() { return projection.idle(); }
        public void requireThread() { check(thread == Thread.currentThread()); }
        public String instance() { return guest ? "guest" : "host"; }
        public long gameTime() { return time; }
        public boolean owns(long at) {
            return guest == manifest.bounds().ownsBlock(ZoneCells.x(at), ZoneCells.y(at), ZoneCells.z(at));
        }
        public BlockBoxAutomation.Proxy proxyAt(long at) { return null; }
        public boolean loaded(ZoneSpatialIndex.Section section) { return true; }
        public int read(boolean source, int x, int y, int z) {
            long pos = ZoneCells.pack(x, y, z);
            check(source == owns(pos));
            return (source ? nativeFlags : projected).getOrDefault(pos, 0);
        }
        public boolean canInstall(int x, int y, int z, int packed) { return true; }
        public void install(int x, int y, int z, int packed) {
            long pos = ZoneCells.pack(x, y, z);
            check(!owns(pos));
            projection.write(pos, () -> {
                check(projection.writing(x,y,z) && !projection.writing(x,y+1,z));
                projected.put(pos, packed);
            });
            check(!projection.writing());
        }
        public byte[] captureRegion() { throw new AssertionError(); }
        public BoxMigration.Exclusions verifyRegion(byte[] data) { throw new AssertionError(); }
        public void installRegion(byte[] data,BoxMigration.Installation installation) { throw new AssertionError(); }
        public com.nobodiiiii.nexus.bridge.GameVersion.Height mainHeight() { throw new AssertionError(); }
        public void retireRegion(BoxMigration.Exclusions excluded, BlockBoxManifest after) { throw new AssertionError(); }
        public void seedRegion(byte[] data, BoxMigration.Exclusions kept) { throw new AssertionError(); }
        int saves;
        public void saveRegion() throws java.io.IOException {
            saves++;
            projection.worldSaved(); // the native Save event fires for forced saves too
        }
        public void close() { projection.close(); }
    }

    private static void inheritedEdits(Path root) throws Exception {
        var key = new ChunkKey(11, -1);
        var area = ZoneBounds.nativeColumn(key, "1.7.10", UUID.randomUUID());
        var manifest = new BlockBoxManifest(UUID.randomUUID(), area, "host", "guest", "1.7.10",
            BlockBoxManifest.State.CREATING, 1, 1);
        try (var home = new Endpoint(root, manifest, false); var peer = new Endpoint(root, manifest, true)) {
            var original = home.biomes().read(key);
            original.names()[2] = "minecraft:river";
            home.biomes().write(original);
            var batch = BoxBiomes.decode(area, false, BoxBiomes.capture(home));
            BoxBiomes.install(peer, batch);
            check(Arrays.equals(original.names(), peer.biomes().read(key).names()));
            check(BoxBiomes.capture(peer).length == 0);
            peer.columns.get(key)[0] = "minecraft:river";
            BoxBiomes.inherit(peer, home.biomes().read(key), null);
            check(peer.columns.get(key)[0].equals("minecraft:river"));
            var changes = BoxBiomes.decode(area, true, BoxBiomes.capture(peer));
            home.columns.get(key)[2] = "minecraft:forest";
            BoxBiomes.install(home, changes);
            check(home.columns.get(key)[0].equals("minecraft:river"));
            check(home.columns.get(key)[2].equals("minecraft:forest"));
            BoxBiomes.install(peer, batch);
            check(peer.columns.get(key)[0].equals("minecraft:forest"));
        }
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "box-stream-");
        inheritedEdits(root);
        String old = System.getProperty("nexus.hubPort");
        try (var port = new ServerSocket(0)) {
            System.setProperty("nexus.hubPort", Integer.toString(port.getLocalPort()));
        }
        var region = ZoneBounds.blockBox(-1, 64, 0, 2, 68, 3);
        var manifest = new BlockBoxManifest(UUID.randomUUID(), region, "host", "guest", "1.7.10",
            BlockBoxManifest.State.CREATING, 1, 1).activate(ZoneCells.EMPTY.with(TILE, true));
        manifest.save(root);
        try (var hub = new LoopbackHub("1.12.2", UUID.randomUUID().toString(),
                (lease, op, data, id) -> { throw new AssertionError("Unexpected RPC"); });
             var a = new Endpoint(root, manifest, false);
             var b = new Endpoint(root, manifest, true)) {
            a.nativeFlags.put(TILE, MACHINE);
            b.nativeFlags.put(ORE, 3);
            var future = new CompletableFuture<ZoneBoxLink>();
            hub.box((lease, stream) -> future.complete(stream));
            var peer = new LoopbackHub.Instance("guest", "1.7.10", "Fixture", LoopbackHub.Status.MENU);
            var key = LoopbackHub.secret();
            LoopbackHub.discover(peer, key);
            hub.approve(peer.id(), AtomicFiles.objectOf("boxNative", "fixture", "boxWire", ZoneBoxLink.VERSION,
                "hostVersion", "1.12.2", "scope", ZoneProtocol.scope(manifest.zoneId())));
            var connection = LoopbackHub.discover(peer,key);
            try (var remote = LoopbackHub.openBox(connection);
                 var local = future.get(2, TimeUnit.SECONDS)) {
                boolean read = false, placed = false;
                long extra = ZoneCells.pack(35, 65, 1);
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                for (int tick = 1; System.nanoTime() < limit; tick++) {
                    a.time = b.time = tick;
                    a.projection.tick(local);
                    b.projection.tick(remote);
                    if (!read && a.projection.live() && b.projection.live()) {
                        var stock = b.projection.stock(TILE, Kind.ITEM, 5);
                        if (stock != null) {
                            check(stock.samples().get(0).amount() == 7 && stock.writable() && a.reads > 0);
                            check(a.projected.get(ORE) == 3 && b.projected.get(TILE) == MACHINE && !a.asleep && !b.asleep);
                            check(b.columns.get(new ChunkKey(0,0))[0].equals("minecraft:forest"));
                            read = true;
                            var next = manifest.single(extra, true);
                            next.replace(root, manifest);
                            b.refresh(next);
                            b.nativeFlags.put(extra, 3);
                            b.sections().changed(35, 65, 1);
                        }
                    } else if (read && a.projected.getOrDefault(extra, 0) == 3
                        && b.biomes().read(new ChunkKey(2,0)).names()[19].equals("minecraft:forest")) { placed = true; break; }
                    Thread.sleep(3);
                }
                check(read && placed && a.patches == 1 && b.patches == 1 && a.manifest.bounds().retained().contains(TILE));
                a.projection.worldSaved();
                check(a.projection.saving());
                long saveDeadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
                while ((a.projection.saving() || b.projection.saving()) && System.nanoTime() < saveDeadline) {
                    a.projection.tick(local);
                    b.projection.tick(remote);
                    Thread.sleep(3);
                }
                check(a.saves == 1 && b.saves == 1 && !a.projection.saving() && !b.projection.saving());
                check(Files.isRegularFile(root.resolve("nexus/save-complete.json")));
                a.projection.stopping(() -> b.projection.tick(remote));
                b.projection.checkpoint();
                check(a.saves == 2 && b.saves == 2 && a.projection.saving() && b.projection.saving());
                a.projection.tick(null);
                check(!a.projection.live() && a.asleep && !local.open());
            }
            b.projection.tick(null);
            var reconnected = new CompletableFuture<ZoneBoxLink>();
            hub.box((lease,stream) -> reconnected.complete(stream));
            try (var remote = LoopbackHub.openBox(connection);
                 var local = reconnected.get(2,TimeUnit.SECONDS)) {
                long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
                boolean placed = false;
                long another = ZoneCells.pack(36,65,1);
                while (System.nanoTime()<deadline) {
                    a.time++; b.time++;
                    a.projection.tick(local);
                    b.projection.tick(remote);
                    if (!placed && a.projection.live() && b.projection.live()) {
                        check(!a.projection.saving() && !b.projection.saving());
                        var next = b.manifest.single(another,true);
                        next.replace(root,b.manifest);
                        b.nativeFlags.put(another,3);
                        b.refresh(next);
                        a.projection.worldSaved();
                        placed = true;
                    }
                    if (placed && !a.projection.saving() && !b.projection.saving()
                            && a.projected.getOrDefault(another,0) == 3 && a.saves == 3 && b.saves == 3) break;
                    Thread.sleep(3);
                }
                check(placed && !a.projection.saving() && !b.projection.saving() && a.manifest.claimed(another)
                    && a.projected.getOrDefault(another,0) == 3 && a.saves == 3 && b.saves == 3);
            }
        } finally {
            if (old == null) System.clearProperty("nexus.hubPort"); else System.setProperty("nexus.hubPort", old);
            TestFiles.deleteTree(root);
        }
        System.out.println("PASS shared native projection, real relay, retained tile, stock query, sparse edit and dormancy");
    }

    private static void check(boolean condition) { if (!condition) throw new AssertionError("Native projection invariant"); }
}
