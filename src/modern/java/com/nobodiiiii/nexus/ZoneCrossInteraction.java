package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** Dispatches a single native interaction under a bounded loan of the owner's inventory. */
public final class ZoneCrossInteraction {
    private record Ray(Vec3 eye, Vec3 look, double blockReach, double entityReach, double blocker) {
        double limit() { return Math.max(blockReach, entityReach); }
        Vec3 end() { return eye.add(look.scale(limit())); }
    }

    private record Placement(BlockHitResult hit, BlockPos destination, InteractionHand hand) {
        JsonObject json() {
            var p = hit.getLocation();
            return AtomicFiles.objectOf("support", hit.getBlockPos().asLong(), "destination", destination.asLong(),
                "face", hit.getDirection().name(), "hand", hand.name(), "hx", p.x, "hy", p.y, "hz", p.z);
        }

        static Placement read(JsonObject data) {
            var support = BlockPos.of(data.get("support").getAsLong());
            var face = Direction.valueOf(data.get("face").getAsString());
            var at = vector(data, "hx", "hy", "hz");
            var destination = BlockPos.of(data.get("destination").getAsLong());
            if (!support.relative(face).equals(destination) || !new AABB(support).inflate(.001).contains(at))
                throw new IllegalArgumentException("无效方块盒放置落点");
            return new Placement(new BlockHitResult(at, face, support, false), destination,
                InteractionHand.valueOf(data.get("hand").getAsString()));
        }
    }

    private record Source(ServerPlayer player, UUID id, long epoch, ZoneInventoryLoan loan, Vec3 origin, long started,
                          JsonObject request) {}
    record ProxyUi(ZonePlayGate.Id id, int menu) {}
    private record Settlement(UUID id, long epoch, int menu) {}

    private static final class Target {
        final ServerPlayer player;
        final UUID id;
        final long epoch;
        final ZoneInventoryLoan loan;
        final GameType previous;
        final HitResult hit;
        final double reach;
        final Placement placement;
        volatile AbstractContainerMenu menu;
        volatile boolean closing;
        boolean acted, loanLoaded;
        BlockHitResult mining;
        long until, nextMining;

        Target(ServerPlayer player, UUID id, long epoch, ZoneInventoryLoan loan, HitResult hit, double reach, Placement placement) {
            this.player = player;
            this.id = id;
            this.epoch = epoch;
            this.loan = loan;
            this.hit = hit;
            this.reach = reach;
            this.placement = placement;
            previous = player.gameMode.getGameModeForPlayer();
        }
    }

    private static volatile Source source;
    private static volatile Target target;
    private static volatile ProxyUi proxyUi;
    private static volatile Settlement settled;
    private static volatile boolean clickPending;
    private static boolean attackHeld;
    private static long nextOffer, nextSettlement, sentUses, openedMenus, returnedLoans;
    private static long holdPulse;
    private static final ThreadLocal<Target> action = new ThreadLocal<>();

    public static boolean click(Minecraft client, boolean attack) {
        if (ZoneInputRouter.blocked()) return false;
        if (!attack && ZoneTunerClient.eligible(client)) return false;
        var edge = ZoneInputRouter.consumeEdge(attack);
        if (client.player == null || client.screen != null) return true;
        var config = config();
        if (config == null || config.owner() != side() || !ZoneTicketManager.controlsClient(client.getSingleplayerServer())) return true;
        if (source != null || clickPending) return false;
        if (ZoneNativeInput.pending() || ZoneNativeInput.playerEpoch() != config.epoch()) return true;
        var player = client.player;
        var aim = ZoneInteractionLook.capture(player);
        if (!config.gpu() || !ZoneLocalSession.interactions()) return aim.useLocally(player, attack);
        var eye = player.getEyePosition();
        var look = aim.ray();
        double reach = Math.max(ZoneNativeInteraction.blockReach(player), ZoneNativeInteraction.entityReach(player));
        double local = localDistance(client, eye);
        if (config.bounds().isBlockBox() && !attack && ZoneCameraClient.localBoxPlacement(client)) return aim.useLocally(player, false);
        boolean placement = config.bounds().isBlockBox() && !attack && client.hitResult instanceof BlockHitResult hit
            && hit.getType() == HitResult.Type.BLOCK && crossesPlacement(player, hit, pos -> ZoneTicketManager.clientOwns(client.getSingleplayerServer(), pos)) != null;
        if (!placement && !reachesPeer(config, eye, look, reach, local)) return aim.useLocally(player, attack);
        if (edge == null) return false;
        var id = UUID.randomUUID();
        var identity = ZoneInputRouter.transaction(id, config.epoch());
        if (!attack && !ZoneInputRouter.opening(identity)) return false;
        var server = client.getSingleplayerServer();
        clickPending = true;
        attackHeld = attack;
        if (ZoneServerWake.submit(server, () -> {
            try { begin(Nexus.instance.player(server), config, id, edge, aim, attack); }
            catch (Exception failed) { error(failed); }
            finally {
                clickPending = false;
                if (!attack && source == null) client.execute(() -> ZoneInputRouter.returned(identity, 0));
            }
        })) return false;
        clickPending = false;
        if (!attack) ZoneInputRouter.returned(identity, 0);
        return false;
    }

    /** Passes native hold changes for progressive block breaking. */
    public static boolean continueAttack(boolean down) {
        if (ZoneInputRouter.blocked()) return false;
        var open = source;
        if (!attackHeld || open == null) return true;
        long now = System.nanoTime();
        if (!down || now >= holdPulse) {
            holdPulse = now + 75_000_000L;
            ZoneLocalSession.sendInteraction(open.id, AtomicFiles.objectOf("kind", "hold", "epoch", open.epoch, "down", down));
            if (!down) attackHeld = false;
        }
        return false;
    }

    private static double localDistance(Minecraft client, Vec3 eye) {
        var server = client.getSingleplayerServer();
        var hit = client.hitResult;
        if (hit instanceof EntityHitResult entity && ZoneTicketManager.clientOwns(server, entity.getEntity().getRootVehicle().blockPosition())
            || hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK && ZoneTicketManager.clientOwns(server, block.getBlockPos()))
            return eye.distanceTo(hit.getLocation());
        return Double.POSITIVE_INFINITY;
    }

    static void hint(Minecraft client) {
        if (ZoneLocalSession.interactions() && client.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
            && client.player != null && config() != null && config().owner() == side() && ZoneCameraClient.rejectHit(client)
            && client.player.getEyePosition().distanceTo(hit.getLocation()) <= ZoneNativeInteraction.blockReach(client.player)) {
            Nexus.bridge().diagnostics.put("zoneCrosshairPeer", hit.getBlockPos().toShortString());
        } else Nexus.bridge().diagnostics.remove("zoneCrosshairPeer");
    }

    private static void begin(ServerPlayer player, ZoneFrameSync.Config config, UUID id, ZonePlayGate.Edge edge, ZoneInteractionLook aim,
                              boolean attack) throws Exception {
        var look = aim.ray();
        if (player == null || source != null || target != null || !current(config.epoch(), side())
            || ZoneObserverSession.packetEpoch(player) != config.epoch() || player.containerMenu != player.inventoryMenu
            || !player.inventoryMenu.getCarried().isEmpty() || player.isSpectator() || player.isPassenger()) return;
        var level = (ServerLevel) player.getCommandSenderWorld();
        boolean box = config.bounds().isBlockBox();
        if (!(box ? ZoneTicketManager.hasBox(level) : ZoneTicketManager.hasZone(level)) || !ZoneTicketManager.ownsPosition(level, player.blockPosition())) return;
        var eye = player.getEyePosition();
        double blockReach = ZoneNativeInteraction.blockReach(player), entityReach = ZoneNativeInteraction.entityReach(player);
        var ray = new Ray(eye, look, blockReach, entityReach, Double.POSITIVE_INFINITY);
        var blocker = pick(level, player, ray);
        double local = blocker == null ? ray.limit() + 1 : eye.distanceTo(blocker.getLocation());
        Placement placement = null;
        if (box && !attack && blocker instanceof BlockHitResult hit) {
            var perceived = pickBlock(level, player, ray, false);
            if (perceived != null && perceived.getBlockPos().equals(hit.getBlockPos()) && perceived.getDirection() == hit.getDirection())
                placement = crossesPlacement(player, hit, pos -> ZoneTicketManager.ownsPosition(level, pos));
        }
        if (placement == null && !reachesPeer(config, eye, look, ray.limit(), local)) return;

        var loan = loan(player, id, config.epoch());
        var stock = inventory(player);
        var origin = player.position();
        var request = AtomicFiles.objectOf("kind", "use", "epoch", config.epoch(), "attack", attack,
            "mode", player.gameMode.getGameModeForPlayer().getId(), "blockReach", blockReach, "entityReach", entityReach, "blocker", local,
            "ex", eye.x, "ey", eye.y, "ez", eye.z, "dx", look.x, "dy", look.y, "dz", look.z,
            "x", origin.x, "y", origin.y, "z", origin.z,
            "generation", edge.generation(), "edge", edge.sequence());
        aim.write(request);
        if (placement != null) request.add("placement", placement.json());
        loan.offer(stock, edge);
        source = new Source(player, id, config.epoch(), loan, eye, System.nanoTime(), request);
        player.stopUsingItem();
        player.getInventory().clearContent();
        syncInventory(player);
        StreamingWorld.checkpointInteraction(level, player, id, false);
        offer(source);
        Nexus.bridge().diagnostics.put("zoneCrossUseCount", ++sentUses);
        Nexus.bridge().diagnostics.put("zoneInventoryLoan", "OFFERED");
    }

    private static void offer(Source outgoing) {
        nextOffer = System.nanoTime() + 300_000_000L;
        ZoneLocalSession.sendInteraction(outgoing.id, outgoing.request);
    }

    static void announceSettlement() {
        var state = settled;
        if (state == null || System.nanoTime() < nextSettlement || !current(state.epoch, side())) return;
        if (ZoneLocalSession.sendPeer(ZoneHandoffControl.Type.CROSS_RETURNED, state.id,
            AtomicFiles.objectOf("epoch", state.epoch, "menu", state.menu))) nextSettlement = System.nanoTime() + 200_000_000L;
    }

    static void receiveReturned(ZoneHandoffControl.Message message) {
        long epoch = message.body().get("epoch").getAsLong();
        int menu = message.body().get("menu").getAsInt();
        if (message.body().has("ack") && message.body().get("ack").getAsBoolean()) {
            var state = settled;
            if (state != null && state.id.equals(message.crossing()) && state.epoch == epoch && state.menu == menu) settled = null;
            return;
        }
        var id = ZoneInputRouter.transaction(message.crossing(), epoch);
        Minecraft.getInstance().execute(() -> {
            ZoneInputRouter.returned(id, menu);
            ZoneLocalSession.sendPeer(ZoneHandoffControl.Type.CROSS_RETURNED, message.crossing(),
                AtomicFiles.objectOf("epoch", epoch, "menu", menu, "ack", true));
        });
    }

    static void receive(ZoneHandoffControl.Message message) {
        var server = net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
        if (!ZoneServerWake.submit(server, () -> {
            try {
                var data = message.body();
                long epoch = data.get("epoch").getAsLong();
                if (!current(epoch, 1 - side())) return;
                var id = message.crossing();
                switch (data.get("kind").getAsString()) {
                    case "use" -> accept(Nexus.instance.player(server), id, epoch, data);
                    case "cancel" -> { if (matches(target, id, epoch)) target.closing = true; }
                    case "hold" -> {
                        if (matches(target, id, epoch) && target.mining != null) {
                            if (data.get("down").getAsBoolean()) target.until = System.nanoTime() + 500_000_000L;
                            else target.closing = true;
                        }
                    }
                    default -> throw new IllegalArgumentException("Unknown zone interaction request");
                }
            } catch (Exception failed) { error(failed); }
        })) Nexus.bridge().diagnostics.put("zoneInteractionError", "交互安全点队列已满");
    }

    private static boolean matches(Target current, UUID id, long epoch) {
        return current != null && current.id.equals(id) && current.epoch == epoch;
    }

    private static void accept(ServerPlayer player, UUID id, long epoch, JsonObject data) throws Exception {
        if (player == null || source != null || target != null || !ZoneObserverSession.observes(player)
            || player.containerMenu != player.inventoryMenu) return;
        var level = (ServerLevel) player.getCommandSenderWorld();
        var basis = config();
        if (basis == null || !(basis.bounds().isBlockBox() ? ZoneTicketManager.hasBox(level) : ZoneTicketManager.hasZone(level))) return;
        var eye = vector(data, "ex", "ey", "ez");
        var aim = ZoneInteractionLook.read(data);
        var look = aim.ray();
        var origin = vector(data, "x", "y", "z");
        double blockReach = data.get("blockReach").getAsDouble(), entityReach = data.get("entityReach").getAsDouble();
        double blocker = data.get("blocker").getAsDouble();
        boolean originInBox = basis.bounds().isBlockBox() ? basis.bounds().contains(origin.x, origin.y, origin.z) : basis.bounds().owns(origin.x, origin.z);
        if (originInBox == (side() == 1) || eye.distanceToSqr(origin) > 9
            || vector(data, "dx", "dy", "dz").distanceToSqr(look) > .000001 || !(blockReach > 0 && blockReach <= ZoneInteractionRules.MAX_REACH)
            || !(entityReach > 0 && entityReach <= ZoneInteractionRules.MAX_REACH) || !(blocker >= 0 && blocker <= 7)) return;
        GameType mode = GameType.byId(data.get("mode").getAsInt());
        if (mode == GameType.SPECTATOR) return;
        var loan = loan(player, id, epoch);
        var ray = new Ray(eye, look, blockReach, entityReach, blocker);
        var placement = basis.bounds().isBlockBox() && !data.get("attack").getAsBoolean() && data.has("placement")
            ? Placement.read(data.getAsJsonObject("placement")) : null;
        var hit = placement == null ? pick(level, player, ray) : acceptPlacement(level, player, ray, placement);
        if (hit == null) { loan.cancel(); return; }
        var edge = new ZonePlayGate.Edge(data.get("generation").getAsLong(), data.get("edge").getAsLong());
        var entry = loan.claim(edge);
        if (entry == null) return;
        var identity = ZoneInputRouter.transaction(id, epoch);
        var proxy = new Target(player, id, epoch, loan, hit, hit instanceof EntityHitResult ? entityReach : blockReach, placement);
        target = proxy;
        try {
            load(player, level, entry.inventory());
            proxy.loanLoaded = true;
            player.setGameMode(mode);
            aim.placeRemote(player, origin);
            syncInventory(player);
            action.set(proxy);
            proxy.acted = interact(proxy, level, data.get("attack").getAsBoolean());
            if (player.containerMenu != player.inventoryMenu) {
                proxy.menu = player.containerMenu;
                proxyUi = new ProxyUi(identity, proxy.menu.containerId);
                Nexus.bridge().diagnostics.put("zoneCrossMenuOpens", ++openedMenus);
                Nexus.bridge().diagnostics.put("zoneCrossMenu", proxy.menu.containerId);
            }
            Nexus.bridge().diagnostics.put("zoneLastCrossInteraction", id.toString());
        } finally {
            action.remove();
            if (proxy.menu == null && proxy.mining == null) finish(proxy, level);
        }
    }

    private static boolean interact(Target proxy, ServerLevel level, boolean attack) {
        var player = proxy.player;
        if (proxy.hit instanceof EntityHitResult entity) {
            var target = entity.getEntity();
            if (attack) player.attack(target);
            else for (var hand : InteractionHand.values()) {
                var offset = entity.getLocation().subtract(target.position());
                var result = net.minecraftforge.common.ForgeHooks.onInteractEntityAt(player, target, offset, hand);
                if (result == null) result = target.interactAt(player, offset, hand);
                if (!result.consumesAction()) result = player.interactOn(target, hand);
                if (result.consumesAction()) break;
            }
            return true;
        }
        var block = (BlockHitResult) proxy.hit;
        if (proxy.placement != null) {
            var plan = proxy.placement;
            var stack = player.getItemInHand(plan.hand());
            if (!(stack.getItem() instanceof BlockItem)
                || !plan.destination.equals(ZoneTicketManager.placementCell(player, plan.hand(), block))
                || !ZoneTicketManager.canEditTile(level, plan.destination)) return false;
            return stack.useOn(new UseOnContext(player, plan.hand(), block)).consumesAction();
        }
        if (attack) {
            var state = level.getBlockState(block.getBlockPos());
            ZoneNativeInteraction.breakAction(player, level, block, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK);
            float progress = state.getDestroyProgress(player, level, block.getBlockPos());
            if (!player.isCreative() && progress > 0 && progress < 1 && level.getBlockState(block.getBlockPos()) == state) {
                proxy.mining = block;
                proxy.nextMining = level.getGameTime() + (long) Math.ceil(1 / progress);
                proxy.until = System.nanoTime() + 500_000_000L;
            }
        } else for (var hand : InteractionHand.values()) {
            if (player.gameMode.useItemOn(player, level, player.getItemInHand(hand), hand, block).consumesAction()) break;
        }
        return true;
    }

    private static HitResult pick(ServerLevel level, ServerPlayer player, Ray ray) {
        var end = ray.end();
        var block = pickBlock(level, player, ray, true);
        double blockDistance = block == null ? Double.POSITIVE_INFINITY : ray.eye.distanceTo(block.getLocation());
        var entity = ProjectileUtil.getEntityHitResult(level, player, ray.eye, end, new AABB(ray.eye, end).inflate(1),
            other -> other.isPickable() && !other.isSpectator() && ZoneObserverSession.permitsSimulation(other)
                && ZoneTicketManager.ownsPosition(level, other.getRootVehicle().blockPosition()));
        if (entity != null && ZoneInteractionRules.admits(ray.eye.distanceTo(entity.getLocation()), ray.entityReach,
            Math.min(ray.blocker, blockDistance))) return entity;
        if (block != null && ZoneInteractionRules.admits(blockDistance, ray.blockReach, ray.blocker)) return block;
        return null;
    }

    private static BlockHitResult pickBlock(ServerLevel level, ServerPlayer player, Ray ray, boolean own) {
        var end = ray.end();
        var context = new ClipContext(ray.eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player);
        return BlockGetter.traverseBlocks(ray.eye, end, context, (clip, pos) -> {
            if (own && !ZoneTicketManager.ownsPosition(level, pos) || level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null)
                return null;
            var state = level.getBlockState(pos);
            return level.clipWithInteractionOverride(ray.eye, end, pos, clip.getBlockShape(state, level, pos), state);
        }, ignored -> null);
    }

    private static Placement crossesPlacement(net.minecraft.world.entity.player.Player player, BlockHitResult hit,
                                               java.util.function.Predicate<BlockPos> owns) {
        if (!owns.test(hit.getBlockPos())) return null;
        for (var hand : InteractionHand.values()) {
            if (!(player.getItemInHand(hand).getItem() instanceof BlockItem)) continue;
            var at = ZoneTicketManager.placementCell(player, hand, hit);
            if (ZoneInteractionRules.placeOnPeer(true, owns.test(at), hit.getBlockPos().relative(hit.getDirection()).equals(at)))
                return new Placement(hit, at, hand);
        }
        return null;
    }

    private static BlockHitResult acceptPlacement(ServerLevel level, ServerPlayer player, Ray ray, Placement placement) {
        var support = placement.hit.getBlockPos();
        var to = placement.hit.getLocation().subtract(ray.eye);
        double distance = to.length();
        if (distance > ray.blockReach || Math.abs(distance - ray.blocker) > .001 || to.dot(ray.look) < distance - .001
            || ZoneTicketManager.ownsPosition(level, support) || !ZoneTicketManager.canEditTile(level, placement.destination)
            || !level.hasChunkAt(support) || !level.hasChunkAt(placement.destination)
            || !(level.getBlockState(support).getBlock() instanceof com.nobodiiiii.nexus.box.ZoneProxyBlock)) return null;
        var obstruction = pick(level, player, ray);
        return obstruction == null ? placement.hit : null;
    }

    private static boolean reachesPeer(ZoneFrameSync.Config config, Vec3 eye, Vec3 look, double reach, double local) {
        return config.bounds().isBlockBox()
            ? ZoneInteractionRules.reachesPeer(config.bounds(), side() == 1, eye.x, eye.y, eye.z, look.x, look.y, look.z, reach, local)
            : ZoneInteractionRules.reachesPeer(config.bounds(), eye.x, eye.z, look.x, look.z, reach, local);
    }

    static void tick(ServerLevel level) {
        try {
            var incoming = target;
            if (incoming != null && incoming.player.getCommandSenderWorld() == level) {
                var player = incoming.player;
                if (incoming.closing || !current(incoming.epoch, 1 - side()) || !ZoneLocalSession.handoffAvailable()
                    || !inRange(incoming, level)
                    || incoming.menu != null && (incoming.menu != player.containerMenu || !incoming.menu.stillValid(player))) {
                    finish(incoming, level);
                } else if (incoming.mining != null && (System.nanoTime() >= incoming.until || level.getGameTime() >= incoming.nextMining)) {
                    action.set(incoming);
                    try { ZoneNativeInteraction.breakAction(player, level, incoming.mining,
                        System.nanoTime() >= incoming.until ? ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK
                            : ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK); }
                    finally { action.remove(); }
                    incoming.mining = null;
                    finish(incoming, level);
                }
            }
            var outgoing = source;
            if (outgoing != null && outgoing.player.getCommandSenderWorld() == level) {
                var entry = outgoing.loan.read();
                boolean expired = !current(outgoing.epoch, side()) || !ZoneLocalSession.handoffAvailable()
                    || outgoing.player.getEyePosition().distanceToSqr(outgoing.origin) > .25;
                if (entry != null && entry.phase() == ZoneInventoryLoan.Phase.OFFERED
                    && (expired || System.nanoTime() - outgoing.started > 1_500_000_000L)) entry = outgoing.loan.cancel();
                else if (entry != null && entry.phase() == ZoneInventoryLoan.Phase.OFFERED && outgoing.request != null
                    && System.nanoTime() >= nextOffer) offer(outgoing);
                if (entry != null && entry.phase() == ZoneInventoryLoan.Phase.RETURNED) {
                    load(outgoing.player, level, entry.inventory());
                    StreamingWorld.checkpointInteraction(level, outgoing.player, outgoing.id, true);
                    syncInventory(outgoing.player);
                    source = null;
                    Nexus.bridge().diagnostics.put("zoneInventoryLoan", "RETURNED");
                    Nexus.bridge().diagnostics.put("zoneCrossInventoryReturns", ++returnedLoans);
                    settled = new Settlement(outgoing.id, outgoing.epoch, entry.menu());
                    var identity = ZoneInputRouter.transaction(outgoing.id, outgoing.epoch);
                    int menu = entry.menu();
                    Minecraft.getInstance().execute(() -> ZoneInputRouter.returned(identity, menu));
                } else if (expired) {
                    Nexus.bridge().diagnostics.put("zoneInventoryLoan", "AWAITING_RECEIPT");
                    ZoneLocalSession.sendInteraction(outgoing.id, AtomicFiles.objectOf("kind", "cancel", "epoch", outgoing.epoch));
                }
            }
        } catch (Exception failed) { error(failed); }
    }

    private static void finish(Target open, ServerLevel level) throws Exception {
        open.closing = true;
        var player = open.player;
        if (open.mining != null) {
            action.set(open);
            try { ZoneNativeInteraction.breakAction(player, level, open.mining, ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK); }
            finally { action.remove(); }
            open.mining = null;
        }
        if (player.containerMenu != player.inventoryMenu) withDropOrigin(open, player::closeContainer);
        if (open.acted) StreamingWorld.flushInteraction(level, hitPosition(open.hit));
        var entry = open.loan.read();
        if (entry.phase() == ZoneInventoryLoan.Phase.CLAIMED)
            open.loan.returned(open.loanLoaded ? inventory(player) : entry.inventory(), open.acted,
                open.menu == null ? 0 : open.menu.containerId);
        player.getInventory().clearContent();
        player.setGameMode(open.previous);
        syncInventory(player);
        target = null;
        proxyUi = null;
        Nexus.bridge().diagnostics.remove("zoneCrossMenu");
    }

    static void recover(ServerPlayer player, long epoch, UUID id, long loanEpoch) throws IOException {
        if (source != null) throw new IOException("Another inventory loan is still held");
        source = new Source(player, id, epoch, loan(player, id, loanEpoch), player.getEyePosition(), 0, null);
    }

    static void stopping(ServerLevel level) {
        try {
            var open = target;
            if (open != null && open.player.getCommandSenderWorld() == level) finish(open, level);
            var pending = source;
            if (pending != null && pending.player.getCommandSenderWorld() == level) {
                pending.loan.cancel();
                tick(level);
            }
        } catch (Exception failed) { error(failed); }
    }

    static void closeForBox(ServerLevel level) throws Exception {
        var open = target;
        if (open != null && open.player.getCommandSenderWorld() == level) finish(open, level);
        var outgoing = source;
        if (outgoing != null && outgoing.player.getCommandSenderWorld() == level) {
            var canceled = outgoing.loan.cancel();
            tick(level);
            if (source != null) throw new IOException(canceled == null ? "对侧仍持有远程菜单库存" : "远程库存归还尚未持久化");
        }
    }

    static void stopped(net.minecraft.server.MinecraftServer server) {
        if (source != null && source.player.getServer() == server) source = null;
        if (target != null && target.player.getServer() == server) target = null;
    }

    static boolean lends(ServerPlayer player) { var open = source; return open != null && open.player == player; }
    static boolean proxy(ServerPlayer player) { var open = target; return open != null && open.player == player; }
    static boolean proxyScreen() { var open = target; return open != null && !open.closing; }
    static ProxyUi proxyUi() { return proxyUi; }
    static boolean action(ServerPlayer player) { var open = action.get(); return open != null && open.player == player; }
    static boolean action(ServerPlayer player, BlockPos pos) {
        var open = action.get();
        return open != null && open.player == player && open.hit instanceof BlockHitResult block && block.getBlockPos().equals(pos);
    }
    static boolean action(Entity player, Entity victim) {
        var open = action.get();
        return open != null && open.player == player && open.hit instanceof EntityHitResult entity && entity.getEntity() == victim;
    }

    static AbstractContainerMenu menuAdmission(ServerPlayer player, Packet<?> packet) {
        var open = target;
        if (open == null || open.player != player || open.closing || open.menu == null || player.containerMenu != open.menu
            || !current(open.epoch, 1 - side())) return null;
        int id = open.menu.containerId;
        boolean admitted = packet instanceof ServerboundContainerClickPacket click && click.getContainerId() == id
            || packet instanceof ServerboundContainerClosePacket close && close.getContainerId() == id
            || packet instanceof ServerboundContainerButtonClickPacket button && button.getContainerId() == id
            || packet instanceof ServerboundPlaceRecipePacket recipe && recipe.getContainerId() == id
            || packet instanceof ServerboundRenameItemPacket || packet instanceof ServerboundSelectTradePacket;
        return admitted ? open.menu : null;
    }

    static void handleMenu(ServerPlayer player, AbstractContainerMenu admitted, Packet<?> packet, Runnable nativeDispatch) {
        var open = target;
        if (menuAdmission(player, packet) != admitted || open == null) return;
        var level = (ServerLevel) player.getCommandSenderWorld();
        if (!inRange(open, level) || !admitted.stillValid(player)) {
            open.closing = true;
            return;
        }
        withDropOrigin(open, nativeDispatch);
        if (player.containerMenu != player.inventoryMenu && player.containerMenu != admitted) {
            open.menu = player.containerMenu;
            proxyUi = new ProxyUi(ZoneInputRouter.transaction(open.id, open.epoch), open.menu.containerId);
        }
    }

    private static boolean inRange(Target open, ServerLevel level) {
        var hit = open.hit;
        return ZoneTicketManager.ownsPosition(level, hitPosition(hit))
            && open.player.getEyePosition().distanceTo(hit instanceof EntityHitResult actor
                ? actor.getEntity().position().add(0, actor.getEntity().getBbHeight() / 2, 0) : hit.getLocation()) <= open.reach + .001;
    }

    private static void withDropOrigin(Target open, Runnable action) {
        // A full bag or the native throw action can eject items. Spawn them in the container's own scope.
        var origin = open.player.position();
        var at = Vec3.atBottomCenterOf(hitPosition(open.hit));
        open.player.setPos(at.x, at.y, at.z);
        try { action.run(); }
        finally { open.player.setPos(origin.x, origin.y, origin.z); }
    }

    private static boolean current(long epoch, int owner) {
        var config = config();
        return config != null && config.epoch() == epoch && config.owner() == owner;
    }

    private static ZoneFrameSync.Config config() {
        var sync = ZoneLocalSession.frames();
        return sync == null ? null : sync.config();
    }

    private static int side() { return AutoRuntime.managed() ? 1 : 0; }

    private static BlockPos hitPosition(HitResult hit) {
        return hit instanceof BlockHitResult block ? block.getBlockPos() : ((EntityHitResult) hit).getEntity().blockPosition();
    }

    private static Vec3 vector(JsonObject data, String x, String y, String z) {
        var vector = new Vec3(data.get(x).getAsDouble(), data.get(y).getAsDouble(), data.get(z).getAsDouble());
        if (!Double.isFinite(vector.lengthSqr())) throw new IllegalArgumentException("Invalid interaction ray");
        return vector;
    }

    private static ZoneInventoryLoan loan(ServerPlayer player, UUID id, long epoch) throws IOException {
        return new ZoneInventoryLoan(Path.of(System.getProperty("nexus.ipcAuthority")), id, ZoneObserverSession.relayPlayerId(player), epoch);
    }

    private static ZoneInventoryLoan.Inventory inventory(ServerPlayer player) {
        return new ZoneInventoryLoan.Inventory(player.getInventory().save(new ListTag()).toString(), player.getInventory().selected);
    }

    private static void load(ServerPlayer player, ServerLevel level, ZoneInventoryLoan.Inventory saved) throws Exception {
        player.getInventory().load(ZoneObserverSession.projectInventory(level, saved.items()));
        player.getInventory().selected = saved.selected();
    }

    private static void syncInventory(ServerPlayer player) {
        player.inventoryMenu.broadcastFullState();
        player.connection.send(new ClientboundSetCarriedItemPacket(player.getInventory().selected));
    }

    private static void error(Exception failure) { Nexus.bridge().diagnostics.put("zoneInteractionError", failure.toString()); }

    private ZoneCrossInteraction() {}
}
