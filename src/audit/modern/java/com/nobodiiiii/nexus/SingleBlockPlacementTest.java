package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;

/** Two detached server levels. The real placement transaction owns the cell only in the native callback. */
final class SingleBlockPlacementTest {
    private static final BlockPos SUPPORT = new BlockPos(3, 60, 4), CELL = SUPPORT.above();
    private static final int SOLID = new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY,
        ProxyBlockFlags.CollisionShape.FULL, true, 0, 0).pack();

    static void run() throws Exception {
        UnknownNbtPlatform.registerUnknown();
        var main = EndDragonFightFixtureLevel.create(1);
        var peer = EndDragonFightFixtureLevel.create(1);
        var owner = player(main);
        var observer = player(peer);
        checkMenuAuthority(observer);
        var proxy = new ZoneProxyBlock();
        UnknownNbtTest.bind(Nexus.ZONE_PROXY, proxy);
        UnknownNbtTest.bind(Nexus.ZONE_PROXY_ENTITY, BlockEntityType.Builder.of(ZoneProxyBlockEntity::new, proxy).build(null));
        var empty = new BlockBoxManifest(UUID.randomUUID(), ZoneBounds.emptyBox(2, 61, 4),
            "main", "peer", Nexus.VERSION, BlockBoxManifest.State.ACTIVE, 1, 1);
        var root = Files.createTempDirectory(Path.of("."), "nexus-placement-").toRealPath();
        empty.save(root);
        BlockBoxWorldStore.attachInventory(main, root, empty);
        var host = BlockBoxWorldStore.session(main);
        var constructor = BlockBoxWorldStore.Session.class.getDeclaredConstructor(BlockBoxMounts.Mount.class, ServerLevel.class);
        constructor.setAccessible(true);
        var remote = constructor.newInstance(new BlockBoxMounts.Mount(root, empty.peerWorld(root), empty, true), peer);
        try (var socket = new Socket()) {
            check(host.inventoryOnly() && !Files.exists(root.resolve("nexus/box-native.json")), "inventory left terrain storage alone");
            var link = connect(host, remote, socket);
            BlockBoxProxySync.setDormant(main, host.manifest().bounds(), false);
            var hostProxy = host.proxySync();
            var remoteProxy = remote.proxySync();
            peer.placementGate = remote.singleBlocks()::canMutate;
            var id = UUID.randomUUID();
            check(host.singleBlocks().begin(id, 1) && BlockBoxGuards.permitsWrite(main, CELL), "no guessed reservation");
            check(!host.singleBlocks().reserve(UUID.randomUUID(), owner, CELL, 1), "wrong loan");
            check(!remote.singleBlocks().accepts(SUPPORT, 2, SOLID), "reject stale layout");
            check(!remote.singleBlocks().place(observer, SUPPORT, 1, SOLID,
                at -> host.singleBlocks().reserve(id, owner, BlockPos.of(at), 1), () -> {
                    peer.captureBlockSnapshots = true;
                    check(peer.setBlock(CELL, Blocks.STONE.defaultBlockState(), 3), "temporary write");
                    check(!BlockBoxGuards.permitsWrite(main, CELL) && BlockBoxGuards.permitsWrite(main, SUPPORT), "only this cell was fenced");
                    return false;
                }) && peer.getBlockState(CELL).isAir(), "cancelled use");
            host.singleBlocks().release(id);
            check(host.manifest().bounds().empty() && BlockBoxGuards.permitsWrite(main, CELL)
                && peer.getBlockState(SUPPORT).isAir(), "cancel restores both write authority and temporary support");
            check(host.live() && remote.live() && host.proxySync() == hostProxy && remote.proxySync() == remoteProxy,
                "cancellation retains both live streams");
            var next = UUID.randomUUID();
            long revision = host.manifest().layoutRevision();
            check(host.singleBlocks().begin(next, revision), "begin after cancellation");
            var stack = new ItemStack(Blocks.STONE, 3);
            observer.setItemInHand(InteractionHand.MAIN_HAND, stack);
            check(remote.singleBlocks().place(observer, SUPPORT, revision, SOLID,
                at -> host.singleBlocks().reserve(next, owner, BlockPos.of(at), revision), () -> {
                check(!remote.owns(CELL) && !remote.owns(SUPPORT) && BlockBoxGuards.permitsWrite(main, CELL), "no premature ownership");
                var hit = new BlockHitResult(Vec3.atBottomCenterOf(CELL), Direction.UP, SUPPORT, false);
                var context = new BlockPlaceContext(peer, observer, InteractionHand.MAIN_HAND, stack, hit);
                check(context.getClickedPos().equals(CELL), "native placement targets the adjacent cell");
                boolean used = ZoneCrossInteraction.useBlockOnProjection(observer, InteractionHand.MAIN_HAND, hit);
                check(!BlockBoxGuards.permitsWrite(main, CELL), "native write fences the source");
                return used;
            }), "native placement");
            host.singleBlocks().release(next);
            check(host.live() && remote.live() && host.proxySync() == hostProxy && remote.proxySync() == remoteProxy,
                "placement retains both live streams");
            check(!host.owns(CELL) && remote.owns(CELL) && peer.getBlockState(CELL).is(Blocks.STONE)
                && stack.getCount() == 2, "one debit and one native block");
            link.sync();
            verifyHit(main, owner, CELL, true);
            var installed = main.getBlockState(CELL);
            check(installed.getBlock() == proxy && ZoneTicketManager.sealedBlock(main, CELL) == installed
                && ZoneTicketManager.isolatedBlock(main, CELL) == installed
                && !ZoneTicketManager.canReadContainer(main,CELL.getX(),CELL.getY(),CELL.getZ())
                && !ZoneTicketManager.canReadSignal(main,CELL), "All native box readers share the same foreign projection");
            var tick = SingleBlockZones.class.getDeclaredMethod("tick");
            tick.setAccessible(true);
            try (var terrain = new NativeTerrainFixture(ModernTerrain.class, ServerLevel.class, main, false, host.manifest())) {
                checkOwnedSupport(main, peer, owner, observer, host, remote, link, tick);
            }
            peer.setBlock(CELL, Blocks.AIR.defaultBlockState(), 3);
            remote.changed(CELL);
            link.sync();
            verifyHit(main, owner, CELL, false);
            tick.invoke(remote.singleBlocks());
            BoxMigration.refresh(host);
            check(host.owns(CELL) && !remote.owns(CELL) && peer.getBlockState(SUPPORT).isAir(), "retire projection after air");
            check(host.live() && remote.live() && host.proxySync() == hostProxy && remote.proxySync() == remoteProxy,
                "retiring the last cell leaves the inventory stream active");
            link.sync();
            try (var terrain = new NativeTerrainFixture(ModernTerrain.class, ServerLevel.class, peer, true, remote.manifest())) {
                checkShapes(main, peer, owner, observer, host, remote, link, tick);
            }
            checkAbort(main, peer, owner, observer, host, remote);
            set(projection(host), "stream", null);
            BlockBoxWorldStore.releaseInventory(host);
            check(BlockBoxMounts.registered(root) == null, "clean inventory-only release");
            System.out.println("PASS native single-block placement, reservation, cancellation, one debit and removal on " + Nexus.VERSION);
            verifyOccupiedReload(main, owner, remote, root, socket, tick);
        } finally {
            set(projection(remote), "stream", null);
            set(projection(host), "stream", null);
            var stop = BlockBoxWorldStore.Session.class.getDeclaredMethod("stop");
            stop.setAccessible(true);
            stop.invoke(remote);
            BlockBoxWorldStore.stopNative(owner.getServer());
            com.nobodiiiii.nexus.bridge.TestFiles.deleteTree(root);
        }
    }

    /** Exercise the first machine callback without an intervening server END tick or peer exchange. */
    private static void checkFirstTick(BlockBoxWorldStore.Session session, BlockPos... positions) {
        var level = session.level();
        var view = ZoneWorld.of(level).view;
        check(view.layout() == session.manifest().layoutRevision(), "stale machine read layout");
        ModernTerrain.tickMachine((world, pos, state, tile) -> {
            check(ZoneWorld.machineTick(world), "missing machine scope");
            for (var at : positions) {
                boolean local = session.owns(at);
                check(ModernTerrain.nativeCallback(world, at) == local
                    && (ModernTerrain.block(world, at) == null) == local
                    && (ModernTerrain.liquid(world, at) == null) == local
                    && (ZoneWorld.inspect(world, at.getX(), at.getY(), at.getZ()) == null) == local,
                    "machine and native store disagree at " + at + " in layout " + view.layout());
            }
        }, level, positions[0], Blocks.STONE.defaultBlockState(), null);
        check(ZoneWorld.reading() == null, "machine scope leaked out of the first tick");
    }

    private static void checkOwnedSupport(EndDragonFightFixtureLevel main, EndDragonFightFixtureLevel peer,
            ServerPlayer owner, ServerPlayer observer, BlockBoxWorldStore.Session host,
            BlockBoxWorldStore.Session remote, Link link, java.lang.reflect.Method tick) throws Exception {
        var loan = UUID.randomUUID();
        long rev = host.manifest().layoutRevision();
        var destination = CELL.above(2);
        var hand = InteractionHand.MAIN_HAND;
        var stack = new ItemStack(Blocks.STONE, 2);
        observer.setItemInHand(hand, stack);
        check(host.singleBlocks().begin(loan, rev), "begin above an existing native block");
        check(remote.singleBlocks().place(observer, CELL, rev, 0,
            at -> at == destination.asLong() && host.singleBlocks().reserve(loan, owner, destination, rev), () -> {
                var shifted = new BlockHitResult(Vec3.atCenterOf(destination), Direction.UP, destination, false);
                return stack.useOn(new net.minecraft.world.item.context.UseOnContext(observer, hand, shifted)).consumesAction();
            }), "native support accepts a non-adjacent write");
        host.singleBlocks().release(loan);
        checkFirstTick(host, CELL.above(), CELL, destination);
        link.sync();
        check(stack.getCount() == 1 && remote.owns(destination) && remote.owns(CELL)
            && !remote.owns(CELL.above()) && BlockBoxGuards.permitsWrite(main, CELL.above()),
            "the gap between two native blocks stays under the original authority");
        peer.setBlock(destination, Blocks.AIR.defaultBlockState(), 3);
        remote.changed(destination);
        link.sync();
        tick.invoke(remote.singleBlocks());
        BoxMigration.refresh(host);
        checkFirstTick(host, CELL.above(), CELL, destination);
        link.sync();
        check(host.owns(destination) && !host.owns(CELL) && peer.getBlockState(CELL).is(Blocks.STONE),
            "retiring an offset placement preserves its support");
    }

    private static void checkShapes(EndDragonFightFixtureLevel main, EndDragonFightFixtureLevel peer,
            ServerPlayer owner, ServerPlayer observer, BlockBoxWorldStore.Session host,
            BlockBoxWorldStore.Session remote, Link link, java.lang.reflect.Method tick) throws Exception {
        var hand = InteractionHand.MAIN_HAND;
        var hit = new BlockHitResult(Vec3.atBottomCenterOf(CELL), Direction.UP, SUPPORT, false);
        var head = CELL.relative(observer.getDirection());
        for (var block : java.util.List.of(Blocks.STONE, Blocks.RED_BED, Blocks.OAK_DOOR)) {
            boolean offset = block == Blocks.STONE;
            var last = block == Blocks.RED_BED ? head : CELL.above();
            for (boolean deny : new boolean[]{true, false}) {
                var before = host.manifest();
                long rev = before.layoutRevision();
                var loan = UUID.randomUUID();
                var requests = new ArrayList<BlockPos>();
                var stack = new ItemStack(block, 2);
                observer.setItemInHand(hand, stack);
                main.protectedBlock = deny ? last : null;
                check(host.singleBlocks().begin(loan, rev), "begin shape " + block);
                var source = new ZoneLoanSource<>(owner, loan, 7, null, null,
                    AtomicFiles.objectOf("placement", AtomicFiles.objectOf("revision", rev)));
                var lease = new ZonePlacementLease(loan, 7, rev, (id, data) -> {
                    var type = ZoneHandoffControl.Type.CROSS_ACTION;
                    var request = new ZoneHandoffControl.Message(type, id, UUID.randomUUID(), data);
                    var response = ZonePlacementLease.decision(request, source, at -> {
                        var pos = BlockPos.of(at);
                        requests.add(pos);
                        return host.singleBlocks().reserve(id, owner, pos, rev);
                    });
                    // A stale response must not grant or deny the next cell of the same use.
                    var stale = response.deepCopy();
                    stale.addProperty("token", UUID.randomUUID().toString());
                    stale.addProperty("allowed", !response.get("allowed").getAsBoolean());
                    ZoneLocalSession.route(null, new ZoneHandoffControl.Message(type, id, UUID.randomUUID(), stale));
                    return ZoneLocalSession.route(null, new ZoneHandoffControl.Message(type, id, UUID.randomUUID(), response));
                });
                boolean placed = remote.singleBlocks().place(observer, SUPPORT, rev, SOLID, lease, () -> {
                    if (!offset) return ZoneCrossInteraction.useBlockOnProjection(observer, hand, hit);
                    // A native item can move its context before it delegates to BlockItem.place.
                    peer.captureBlockSnapshots = true;
                    var ctx = new BlockPlaceContext(peer, observer, hand, stack, hit);
                    var shifted = BlockPlaceContext.at(ctx, last, Direction.UP);
                    return ((net.minecraft.world.item.BlockItem)stack.getItem()).place(shifted).consumesAction();
                });
                main.protectedBlock = null;
                checkFirstTick(remote, last, CELL, SUPPORT);
                host.singleBlocks().release(loan);
                check(requests.equals(offset ? java.util.List.of(last) : java.util.List.of(CELL, last)),
                    "only actual writes requested " + block + " " + requests);
                check(placed != deny && !peer.captureBlockSnapshots && peer.capturedBlockSnapshots.isEmpty(), "placement result " + block);
                if (deny) {
                    check(peer.getBlockState(CELL).isAir() && peer.getBlockState(last).isAir() && peer.getBlockState(SUPPORT).isAir()
                        && host.manifest().layoutRevision() == rev && remote.manifest().layoutRevision() == rev
                        && BlockBoxGuards.permitsWrite(main, CELL) && BlockBoxGuards.permitsWrite(main, last), "partial rollback " + block);
                    continue;
                }
                check(stack.getCount() == 1 && host.manifest().layoutRevision() == rev + requests.size()
                    && remote.manifest().layoutRevision() == rev + requests.size(), "one native use and complete manifest " + block);
                link.sync();
                for (BlockPos pos : requests) {
                    check(!host.owns(pos) && remote.owns(pos) && peer.getBlockState(pos).is(block), "shared ownership " + pos);
                    peer.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                    remote.changed(pos);
                }
                if (offset) check(!remote.owns(CELL) && BlockBoxGuards.permitsWrite(main, CELL), "empty gap stays local");
                link.sync();
                for (int i = 0; i < requests.size(); i++) {
                    tick.invoke(remote.singleBlocks());
                    checkFirstTick(remote, last, CELL, SUPPORT);
                    BoxMigration.refresh(host);
                    link.sync();
                }
                check(host.manifest().bounds().cells().isEmpty() && remote.manifest().bounds().cells().isEmpty(), "retirement " + block);
            }
        }
        System.out.println("PASS native offset, bed, door, denied writes and independent retirement on " + Nexus.VERSION);
    }

    private static void checkAbort(EndDragonFightFixtureLevel main, EndDragonFightFixtureLevel peer,
            ServerPlayer owner, ServerPlayer observer, BlockBoxWorldStore.Session host,
            BlockBoxWorldStore.Session remote) throws Exception {
        var other = CELL.east(3).above(4);
        var stone = Blocks.STONE.defaultBlockState();
        var failure = new IllegalStateException("native callback failed");
        for (boolean occupied : new boolean[]{true, false}) {
            var loan = UUID.randomUUID();
            var requests = new ArrayList<BlockPos>();
            long rev = host.manifest().layoutRevision();
            if (occupied) main.setBlock(other, stone, 3);
            check(host.singleBlocks().begin(loan, rev), "begin abort case");
            try {
                boolean ok = remote.singleBlocks().place(observer, SUPPORT, rev, SOLID, at -> {
                    var pos = BlockPos.of(at);
                    requests.add(pos);
                    return host.singleBlocks().reserve(loan, owner, pos, rev);
                }, () -> {
                    check(!peer.placementGate.test(CELL, stone), "no authority outside item capture");
                    peer.captureBlockSnapshots = true;
                    check(peer.setBlock(CELL, stone, 3) && peer.setBlock(CELL, Blocks.DIRT.defaultBlockState(), 3),
                        "two changes to one cell");
                    check(peer.setBlock(other, stone, 3) != occupied, "source checks actual destination");
                    if (!occupied) throw failure;
                    return true; // A native item may report success even after a rejected write.
                });
                check(occupied && !ok, "ignored rejection must fail");
            } catch (IllegalStateException thrown) {
                if (thrown != failure || occupied) throw thrown;
            } finally { host.singleBlocks().release(loan); }
            check(requests.equals(java.util.List.of(CELL, other)), "one request per unique cell");
            check(!peer.captureBlockSnapshots && !peer.restoringBlockSnapshots && peer.capturedBlockSnapshots.isEmpty()
                && peer.getBlockState(CELL).isAir() && peer.getBlockState(other).isAir() && peer.getBlockState(SUPPORT).isAir()
                && main.getBlockState(other).is(Blocks.STONE) == occupied && host.manifest().layoutRevision() == rev
                && remote.manifest().layoutRevision() == rev && BlockBoxGuards.permitsWrite(main, CELL)
                && BlockBoxGuards.permitsWrite(main, other) && !peer.placementGate.test(CELL, stone),
                "restore first snapshot, source ownership and captured state");
            if (occupied) main.setBlock(other, Blocks.AIR.defaultBlockState(), 3);
        }
        System.out.println("PASS repeated writes, occupied destination and native exception rollback on " + Nexus.VERSION);
    }

    private static void checkMenuAuthority(ServerPlayer player) {
        var first = new ZoneCrossInteraction.MenuAdmission(UUID.randomUUID(), player.inventoryMenu);
        var later = new ZoneCrossInteraction.MenuAdmission(UUID.randomUUID(), player.inventoryMenu);
        check(first.current(first) && !first.current(later) && !first.current(null), "menu zero cannot survive a change of borrower");
        var queue = new com.nobodiiiii.nexus.runtime.ZoneHandoffControl.SafePoint<Object>();
        for (boolean stop : new boolean[]{false, true}) {
            var data = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
            data.writeInt(7);
            var packet = new net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket(
                new net.minecraft.resources.ResourceLocation("fixture", "menu"), data);
            check(queue.enqueue(player, Thread.currentThread(), new com.nobodiiiii.nexus.runtime.ZoneHandoffControl.SafePoint.Cancellable() {
                @Override public void run() { throw new AssertionError("stale menu packet"); }
                @Override public void discard() { ZoneServerWake.discardMenuPacket(packet); }
            }), "enqueue native payload");
            if (stop) queue.discard(player);
            else queue.drain(player, Thread.currentThread(), () -> false);
            check(data.refCnt() == 0, "cancelled native payload released");
        }
    }

    private static ServerPlayer player(EndDragonFightFixtureLevel level) throws Exception {
        PearlPlayerFixturePlatform.survivalSettings(level);
        var player = PearlPlayerFixturePlatform.player(level, UUID.randomUUID(), new ArrayList<>());
        var thread = MinecraftServer.class.getDeclaredField("serverThread");
        thread.setAccessible(true);
        thread.set(player.getServer(), Thread.currentThread());
        var snapshots = net.minecraft.world.level.Level.class.getDeclaredField("capturedBlockSnapshots");
        snapshots.setAccessible(true);
        snapshots.set(level, new ArrayList<>());
        level.placementBorder = new WorldBorder();
        level.setPearlChunks(false);
        level.recordBoundary(SUPPORT);
        return player;
    }

    private static void verifyHit(ServerLevel level, ServerPlayer player, BlockPos pos, boolean solid) {
        var shape = level.getBlockState(pos).getCollisionShape(level, pos, CollisionContext.of(player));
        check(solid ? !shape.isEmpty() && shape.bounds().getSize() == 1 : shape.isEmpty(), "collision at " + pos);
        var outline = ZoneRenderCapture.proxyOutline(level, pos, CollisionContext.of(player));
        check(solid == (outline != null), "proxy outline at " + pos);
        var centre = Vec3.atCenterOf(pos);
        for (var mode : new ClipContext.Block[]{ClipContext.Block.COLLIDER, ClipContext.Block.OUTLINE}) {
            var hit = level.clip(new ClipContext(centre.add(0, 0, -1.5), centre.add(0, 0, 1.5),
                mode, ClipContext.Fluid.NONE, player));
            check(solid ? hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos)
                : hit.getType() == HitResult.Type.MISS, mode + " ray at " + pos);
        }
    }

    private static void verifyOccupiedReload(EndDragonFightFixtureLevel main, ServerPlayer owner,
                                              BlockBoxWorldStore.Session remote, Path root, Socket socket,
                                              java.lang.reflect.Method tick) throws Exception {
        var empty = remote.manifest();
        BlockBoxWorldStore.attachInventory(main, root, empty);
        var host = BlockBoxWorldStore.session(main);
        try {
            var mined = CELL.west(2);
            var current = empty.single(mined.asLong(), true).single(CELL.asLong(), true);
            current.replace(root, empty);
            BoxMigration.refresh(host);
            BoxMigration.refresh(remote);
            var container = new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, ProxyBlockFlags.CollisionShape.FULL,
                false, 0, ProxyBlockFlags.CAP_ITEM);
            var state = Nexus.ZONE_PROXY.get().projection(container, true, false);
            main.setBlock(mined, state, 3);
            var tile = new ZoneProxyBlockEntity(mined, state);
            var endpoint = new BoundaryTransferLedger.Endpoint(host.instance(), mined.getX(), mined.getY(), mined.getZ());
            var buffer = BoundaryBufferState.proxy(endpoint);
            var incoming = buffer.insert(new BoundaryTransferLedger.Resource(BoundaryTransferLedger.Kind.ITEM,
                "minecraft:stone", 88, "")).state();
            var nbt = new net.minecraft.nbt.CompoundTag();
            nbt.putInt("NexusBoundaryMask", 1);
            nbt.putByteArray("NexusBoundaryBuffer", buffer.json().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            nbt.putByteArray("NexusBoundaryIncoming", incoming.json().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            tile.load(nbt);
            main.boundaryContainer = tile;
            tile.setLevel(main);
            remote.level().setBlock(CELL, Blocks.STONE.defaultBlockState(), 3);
            remote.changed(mined);
            BlockBoxProxySync.setDormant(main, current.bounds(), false);
            var link = connect(host, remote, socket);
            verifyHit(main, owner, CELL, true);
            verifyHit(main, owner, mined, false);
            check(main.getBlockEntity(mined) == tile && java.util.Arrays.equals(
                tile.saveWithoutMetadata().getByteArray("NexusBoundaryIncoming"), nbt.getByteArray("NexusBoundaryIncoming")),
                "retained inventory changed during projection");
            remote.level().setBlock(CELL, Blocks.AIR.defaultBlockState(), 3);
            remote.changed(CELL);
            link.sync();
            tick.invoke(remote.singleBlocks());
            check(remote.manifest().bounds().cells().contains(mined.asLong())
                && !remote.manifest().bounds().cells().contains(CELL.asLong()), "only the occupied cell must remain fenced");
            BoxMigration.refresh(host);
            link.sync();
            var port = ZoneProxyBlockEntity.class.getDeclaredMethod("port", int.class);
            port.setAccessible(true);
            var items = (net.minecraftforge.items.IItemHandler) port.invoke(tile, -1);
            var extra = new ItemStack(Blocks.STONE);
            check(items.insertItem(0, extra, false) == extra, "retiring proxy accepted new stock");
            int total = 0;
            for (int i = 0; i < items.getSlots(); i++) total += items.extractItem(i, Integer.MAX_VALUE, false).getCount();
            check(total == 88 && items.extractItem(0, 64, false).isEmpty(), "held stock must be recoverable exactly once");
            link.sync();
            tick.invoke(remote.singleBlocks());
            check(main.getBlockState(mined).isAir() && main.getBlockEntity(mined) == null && tile.isRemoved()
                && remote.manifest().bounds().cells().isEmpty(),
                "ownership did not return after draining the old container");
            System.out.println("PASS native collision and outline rays, retained 88-item proxy and final release on " + Nexus.VERSION);
        } finally { set(projection(host), "stream", null); }
    }

    private record Link(BoxExchange a, BoxExchange b, ArrayList<BoxWire.Message> toPeer, ArrayList<BoxWire.Message> toHost) {
        void sync() throws Exception {
            for (int step = 0; step < 16; step++) {
                long now = System.nanoTime();
                a.tick(true, now);
                b.tick(true, now);
                for (var msg : toPeer) b.receive(msg, now, ignored -> {});
                for (var msg : toHost) a.receive(msg, now, ignored -> {});
                toPeer.clear();
                toHost.clear();
                if (a.ready(now) && b.ready(now) && a.shapesConfirmed() && b.shapesConfirmed()) return;
            }
            throw new AssertionError("inventory projection did not converge");
        }
    }

    private static Link connect(BlockBoxWorldStore.Session host, BlockBoxWorldStore.Session peer, Socket socket) throws Exception {
        var toPeer = new ArrayList<BoxWire.Message>();
        var toHost = new ArrayList<BoxWire.Message>();
        var link = new Link(attach(host, socket, toPeer), attach(peer, socket, toHost), toPeer, toHost);
        link.sync();
        set(projection(host), "ready", true);
        set(projection(peer), "ready", true);
        host.admit(true);
        peer.admit(true);
        return link;
    }

    private static BoxExchange attach(BlockBoxWorldStore.Session box, Socket socket, ArrayList<BoxWire.Message> out) throws Exception {
        ((EndDragonFightFixtureLevel) box.level()).boxSession = box;
        var link = NativeProjectileTest.allocate(ZoneBoxLink.class);
        set(link, "socket", socket);
        var exchange = new BoxExchange(box.sections(), box.access(), out::add, box.manifest());
        set(projection(box), "exchange", exchange);
        set(projection(box), "stream", link);
        return exchange;
    }

    private static Object projection(BlockBoxWorldStore.Session host) throws Exception {
        var field = host.getClass().getDeclaredField("projection");
        field.setAccessible(true);
        return field.get(host);
    }

    private static void set(Object object, String name, Object value) throws Exception {
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}
