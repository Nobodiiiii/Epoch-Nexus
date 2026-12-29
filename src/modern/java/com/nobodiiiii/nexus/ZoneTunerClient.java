package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep.Face;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import java.util.UUID;

final class ZoneTunerClient {
    private static ClientLevel world;
    private static ZoneTunerSelection selection;
    private static UUID selectionPlot;
    static final ZoneCreation creation = new ZoneCreation();

    private ZoneTunerClient() {}

    static boolean eligible(Minecraft client) {
        return client.player != null && client.player.getMainHandItem().getItem() instanceof ZoneTuner tuner
            && (tuner.mode == ZoneTuner.Mode.AREA ? Features.AREA_TUNER : Features.CHUNK_TUNER)
            && ZoneInputRouter.playFocused(client) && !ZoneInputRouter.blocked()
            && ZoneLocalSession.ownsNativePlayer() && ZoneUiRuntime.eligibility(client).isEmpty();
    }

    private static boolean area(Minecraft client) {
        return client.player.getMainHandItem().getItem() instanceof ZoneTuner tuner && tuner.mode == ZoneTuner.Mode.AREA;
    }

    static boolean press(Minecraft client, boolean shift, boolean ctrl) {
        boolean area = area(client);
        if (creation.pending() && (!area || !shift)) {
            client.player.displayClientMessage(NexusScreen.text(creation.hint()), true);
            return true;
        }
        if (!shift || !area) ZoneLocalSession.startMain();
        if ((!area || !shift && (selection == null || selection.state() == ZoneTunerSelection.State.IDLE))
            && existing(client, area, ctrl)) return true;
        if (area && !Features.ZONE_AREA) {
            client.player.displayClientMessage(NexusScreen.text("epoch_nexus.gui.disabled"), true);
            return true;
        }
        if (!area) {
            var here = client.player.chunkPosition();
            var bounds = ZoneBounds.fullColumn(new ChunkKey(here.x, here.z), client.level.getMinBuildHeight(), client.level.getMaxBuildHeight());
            ChunkKey clicked = client.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                ? new ChunkKey(hit.getBlockPos().getX() >> 4, hit.getBlockPos().getZ() >> 4) : null;
            client.setScreen(new ZoneTunerPlatform(bounds, true, null, clicked));
            return true;
        }
        var current = selection(client);
        if (!shift) aim(client, current, ctrl, 1);
        if (!shift && current.firstPos() != null && !java.util.Objects.equals(selectionPlot, plot(current.firstPos()))) {
            current.reset();
            tip(client, "plot_changed");
            return true;
        }
        var result = current.rightClick(shift);
        switch (result.action()) {
            case FIRST_SET -> {
                selectionPlot = plot(current.firstPos());
                tip(client, "first");
            }
            case LOCKED -> dimensions(client, current.draft());
            case CLEARED -> tip(client, "clear");
            case REJECTED -> tip(client, "rejected", result.reason());
            case OPEN_CONFIRM_UI -> {
                try {
                    var draft = MovingPlots.bind(world, result.draft());
                    if (draft.plotId() != null && !Features.SPACE_ZONES) {
                        client.player.displayClientMessage(NexusScreen.text("epoch_nexus.gui.disabled"), true);
                        return true;
                    }
                    if (draft.plotId() != null && ZoneUiRuntime.managesAsPeer()) {
                        ZoneInventorySwitch.privatePlot(client);
                        return true;
                    }
                    client.setScreen(new ZoneTunerPlatform(draft, false, null, null));
                } catch (IllegalArgumentException changed) { tip(client, "rejected", current.rejection(changed)); }
            }
        }
        return true;
    }

    private static boolean existing(Minecraft client, boolean area, boolean ctrl) {
        var host = ZoneLocalSession.main();
        var box = host == null ? null : host.box();
        var peer = WorldAccess.zoneProjection();
        var session = ZoneLocalSession.state();
        var config = session == null ? null : session.current();
        if (box == null && area && config != null && !config.bounds().isBlockBox()) {
            var here = client.player.chunkPosition();
            var column = new ChunkKey(here.x, here.z);
            if (!config.bounds().columns().contains(column) && client.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit
                && hit.getType() == HitResult.Type.BLOCK)
                column = new ChunkKey(hit.getBlockPos().getX() >> 4, hit.getBlockPos().getZ() >> 4);
            if (!config.bounds().columns().contains(column)) return false;
            client.setScreen(new ZoneTunerPlatform(ZoneBounds.fullColumn(column,
                client.level.getMinBuildHeight(), client.level.getMaxBuildHeight()), true, null, column));
            return true;
        }
        if (box == null && (peer == null || !peer.bounds.isBlockBox() || config == null)) return false;
        var bounds = (box == null ? config.bounds() : box.bounds()).terrain();
        UUID id = box == null ? UUID.fromString(peer.scope.substring(5)) : box.zoneId();
        var player = client.player;
        var eye = player.getEyePosition(1);
        var look = player.getViewVector(1);
        var part = bounds.partAt(player.getX(), player.getY(), player.getZ());
        if (area && ctrl) {
            var point = eye.add(look.scale(selection(client).freeRange()));
            part = bounds.partAt(point.x, point.y, point.z);
        } else {
            double range = area ? ZoneTunerSelection.RAY_RANGE : com.nobodiiiii.nexus.zone.ZoneInteractionRules.MAX_REACH;
            var hit = client.level.clip(new ClipContext(eye, eye.add(look.scale(range)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
            if (part == null) part = pick(client.level, bounds, eye, look, MovingPlots.physical(client.level, hit).distanceTo(eye) + 1e-5);
            else if (hit.getType() == HitResult.Type.BLOCK) {
                var pos = hit.getBlockPos();
                var clicked = bounds.partAt(pos.getX(), pos.getY(), pos.getZ());
                if (clicked != null || area) part = clicked;
            }
        }
        if (part == null) return false;
        client.setScreen(new ZoneTunerPlatform(part, part.isChunkPart(), id, null));
        return true;
    }

    private static UUID plot(ZoneTunerSelection.BlockPoint point) {
        return MovingPlots.id(world, new net.minecraft.world.level.ChunkPos(point.x() >> 4, point.z() >> 4));
    }

    /** Empty parts have no hit result. Compare their intersections in physical ray order. */
    static ZoneBounds pick(ClientLevel level, ZoneBounds bounds, Vec3 eye, Vec3 look, double limit) {
        if (!MovingPlots.enabled()) return ZoneTunerSelection.pick(bounds, point(eye), point(look), limit);
        ZoneBounds selected = null;
        for (var part : bounds.parts()) {
            var pose = MovingPlots.pose(level, part.minX, part.minZ);
            if (part.plotId() != null && (pose == null || !part.plotId().equals(MovingPlots.id(level,
                    new net.minecraft.world.level.ChunkPos(part.minChunkX,part.minChunkZ))))) continue;
            var start = pose == null ? eye : pose.local(eye);
            var direction = pose == null ? look : pose.local(eye.add(look)).subtract(start);
            var interval = ZoneCameraMath.intersect(part, point(start), point(direction));
            if (interval != null && interval.enter <= limit) {
                limit = interval.enter;
                selected = part;
            }
        }
        return ZoneTunerSelection.pickGenerated(bounds, point(eye), point(look), limit, selected);
    }

    static boolean scroll(Minecraft client, double distance) {
        if (!Features.ZONE_AREA || !Screen.hasControlDown() || !eligible(client) || !area(client)) return false;
        var current = selection(client);
        aim(client, current, true, 1);
        if (!current.scroll(true, distance)) return false;
        if (!current.reason().isEmpty()) tip(client, "rejected", current.reason());
        else if (current.draft() == null) tip(client, "distance", current.freeRange());
        else dimensions(client, current.draft());
        return true;
    }

    static ZoneTunerSelection.Preview preview(Minecraft client, float partial) {
        if (!Features.ZONE_AREA || !eligible(client) || !area(client)) return null;
        var current = selection(client);
        aim(client, current, Screen.hasControlDown(), partial);
        return current.preview();
    }

    static void tick(Minecraft client) {
        if (world != null && world != client.level) reset();
        if (!creation.pending()) return;
        var current = client.player == null || client.level == null ? null
            : ZoneUiRuntime.Endpoint.capture(client.gameDirectory.toPath(), client.player.getUUID());
        var notice = creation.poll(current, selection == null ? null : selection.draft(),
            selection == null ? null : selection::reset);
        if (notice == null) return;
        if (notice.failure() == null) client.player.displayClientMessage(NexusScreen.text(notice.key()), true);
        else client.player.displayClientMessage(NexusScreen.text(notice.key(), notice.failure()), false);
    }

    static void reset() {
        creation.clear();
        if (selection != null) selection.reset();
        selection = null;
        selectionPlot = null;
        world = null;
    }

    private static ZoneTunerSelection selection(Minecraft client) {
        if (world != client.level || selection == null) {
            world = client.level;
            selection = new ZoneTunerSelection(Math.max(ZoneBounds.MIN_BOX_Y, world.getMinBuildHeight()),
                Math.min(ZoneBounds.MAX_BOX_Y, world.getMaxBuildHeight()), (key, args) -> NexusScreen.text(key, args).getString());
        }
        return selection;
    }

    private static void aim(Minecraft client, ZoneTunerSelection state, boolean ctrl, float partial) {
        var player = client.player;
        var eye = player.getEyePosition(partial);
        var look = player.getViewVector(partial);
        if (MovingPlots.enabled()) {
            var first = state.firstPos();
            var hit = world.clip(new ClipContext(eye, eye.add(look.scale(ZoneTunerSelection.RAY_RANGE)),
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
            var pose = first == null ? MovingPlots.pose(world, hit) : MovingPlots.pose(world, first.x(), first.z());
            var start = pose == null ? eye : pose.local(eye);
            var direction = pose == null ? look : pose.local(eye.add(look)).subtract(start);
            state.aim(point(start), point(direction), ctrl, (a, b) -> {
                if (hit.getType() != HitResult.Type.BLOCK) return null;
                var pos = hit.getBlockPos();
                var block = new ZoneTunerSelection.BlockPoint(pos.getX(),pos.getY(),pos.getZ());
                if (first != null && !java.util.Objects.equals(selectionPlot, plot(block))) return null;
                return new ZoneTunerSelection.RayHit(block, Face.valueOf(hit.getDirection().name()),
                    ZoneTunerPlatform.replaceable(world.getBlockState(pos)));
            });
            return;
        }
        state.aim(point(eye), point(look), ctrl, (start, end) -> {
            var a = new Vec3(start.x, start.y, start.z);
            var b = new Vec3(end.x, end.y, end.z);
            var context = new ClipContext(a, b, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player);
            var hit = BlockGetter.traverseBlocks(a, b, context, (clip, pos) -> {
                if (!world.hasChunk(pos.getX() >> 4, pos.getZ() >> 4)
                    || pos.getY() < world.getMinBuildHeight() || pos.getY() >= world.getMaxBuildHeight()) return null;
                var block = world.getBlockState(pos);
                return world.clipWithInteractionOverride(a, b, pos, clip.getBlockShape(block, world, pos), block);
            }, ignored -> null);
            if (hit == null || hit.getType() != HitResult.Type.BLOCK) return null;
            var pos = hit.getBlockPos();
            return new ZoneTunerSelection.RayHit(new ZoneTunerSelection.BlockPoint(pos.getX(), pos.getY(), pos.getZ()),
                Face.valueOf(hit.getDirection().name()), ZoneTunerPlatform.replaceable(world.getBlockState(pos)));
        });
    }

    private static ZoneCameraMath.Vec3 point(Vec3 vec) { return new ZoneCameraMath.Vec3(vec.x, vec.y, vec.z); }

    private static void dimensions(Minecraft client, ZoneBounds bounds) {
        tip(client, "size", bounds.maxX - bounds.minX, bounds.maxY - bounds.minY, bounds.maxZ - bounds.minZ,
            bounds.carrierColumns().size());
    }

    private static void tip(Minecraft client, String key, Object... args) {
        client.player.displayClientMessage(NexusScreen.text("epoch_nexus.tuner." + key, args), true);
    }
}
