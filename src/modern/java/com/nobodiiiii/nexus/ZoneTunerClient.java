package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep.Face;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;

final class ZoneTunerClient {
    private static ClientLevel world;
    private static ZoneTunerSelection selection;
    static final Creation creation = new Creation();

    private ZoneTunerClient() {}

    static boolean eligible(Minecraft client) {
        return client.player != null && client.player.getMainHandItem().getItem() instanceof ZoneTuner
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
        if (!shift || !area) ZoneLocalSession.startMain(client);
        if ((!area || !shift && (selection == null || selection.state() == ZoneTunerSelection.State.IDLE))
            && existing(client, area, ctrl)) return true;
        if (!area) {
            var here = client.player.chunkPosition();
            var bounds = ZoneBounds.blockBox(here.getMinBlockX(), client.level.getMinBuildHeight(), here.getMinBlockZ(),
                here.getMaxBlockX(), client.level.getMaxBuildHeight() - 1, here.getMaxBlockZ());
            ChunkKey clicked = client.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                ? new ChunkKey(hit.getBlockPos().getX() >> 4, hit.getBlockPos().getZ() >> 4) : null;
            client.setScreen(new ZoneTunerPlatform(bounds, true, null, clicked));
            return true;
        }
        var current = selection(client);
        if (!shift) aim(client, current, ctrl, 1);
        var result = current.rightClick(shift);
        switch (result.action()) {
            case FIRST_SET -> tip(client, "first");
            case LOCKED -> dimensions(client, current.draft());
            case CLEARED -> tip(client, "clear");
            case REJECTED -> tip(client, "rejected", result.reason());
            case OPEN_CONFIRM_UI -> client.setScreen(new ZoneTunerPlatform(result.draft(), false, null, null));
        }
        return true;
    }

    private static boolean existing(Minecraft client, boolean area, boolean ctrl) {
        var host = ZoneLocalSession.main();
        var box = host == null ? null : host.box();
        var peer = WorldAccess.zoneProjection();
        var frames = ZoneLocalSession.frames();
        var config = frames == null ? null : frames.config();
        if (box == null && (peer == null || !peer.bounds.isBlockBox() || config == null)) return false;
        var bounds = box == null ? config.bounds() : box.bounds();
        UUID id = box == null ? UUID.fromString(peer.scope.substring(5)) : box.zoneId();
        var player = client.player;
        var eye = player.getEyePosition(1);
        var look = player.getViewVector(1);
        var part = bounds.partAt(player.getX(), player.getY(), player.getZ());
        if (area && ctrl && part == null) {
            var point = eye.add(look.scale(selection(client).freeRange()));
            part = bounds.partAt(point.x, point.y, point.z);
        } else {
            double range = area ? ZoneTunerSelection.RAY_RANGE : com.nobodiiiii.nexus.zone.ZoneInteractionRules.MAX_REACH;
            var hit = client.level.clip(new ClipContext(eye, eye.add(look.scale(range)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
            if (part == null) part = ZoneTunerSelection.pick(bounds, point(eye), point(look), hit.getLocation().distanceTo(eye) + 1e-5);
            else if (hit.getType() == HitResult.Type.BLOCK) {
                var pos = hit.getBlockPos();
                var clicked = bounds.partAt(pos.getX(), pos.getY(), pos.getZ());
                if (clicked != null) part = clicked;
            }
        }
        if (part == null) return false;
        client.setScreen(new ZoneTunerPlatform(part, part.isChunkPart(), id, null));
        return true;
    }

    static boolean scroll(Minecraft client, double distance) {
        if (!Screen.hasControlDown() || !eligible(client) || !area(client)) return false;
        var current = selection(client);
        aim(client, current, true, 1);
        if (!current.scroll(true, distance)) return false;
        if (!current.reason().isEmpty()) tip(client, "rejected", current.reason());
        else if (current.draft() == null) tip(client, "distance", current.freeRange());
        else dimensions(client, current.draft());
        return true;
    }

    static ZoneTunerSelection.Preview preview(Minecraft client, float partial) {
        if (!eligible(client) || !area(client) || ZoneUiRuntime.managesBoxAsPeer()) return null;
        var current = selection(client);
        aim(client, current, Screen.hasControlDown(), partial);
        return current.preview();
    }

    static void tick(Minecraft client) {
        if (world != null && world != client.level) reset();
        if (!creation.pending()) return;
        var current = client.player == null || client.level == null ? null
            : ZoneUiRuntime.Endpoint.capture(client.gameDirectory.toPath(), client.player.getUUID());
        var notice = creation.poll(current, selection);
        if (notice == null) return;
        if (notice.failure() == null) client.player.displayClientMessage(NexusScreen.text(notice.key()), true);
        else client.player.displayClientMessage(NexusScreen.text(notice.key(), notice.failure()), false);
    }

    static void reset() {
        creation.clear();
        if (selection != null) selection.reset();
        selection = null;
        world = null;
    }

    /** Client-thread state survives the submitting screen. Never wait for a coordinator reply here. */
    static final class Creation {
        record Notice(String key, String failure) {}

        private ZoneUiRuntime.Endpoint endpoint;
        private ZoneBounds draft;
        private CompletableFuture<String> result;
        private String lastHint;

        boolean pending() { return result != null; }

        void start(ZoneUiRuntime.Endpoint target, ZonePanelState.Action action, ZoneBounds bounds, Runnable close) {
            if (!pending() || !target.equals(endpoint)) {
                endpoint = target;
                draft = action.bounds() == null ? null : bounds;
                try { result = ZoneUiRuntime.submit(target, action); }
                catch (RejectedExecutionException stopped) { result = CompletableFuture.failedFuture(stopped); }
            }
            lastHint = null;
            close.run();
        }

        String hint() {
            var host = endpoint.coordinator();
            if (draft == null || host == null) return "epoch_nexus.gui.pending";
            var box = host.box();
            if (box == null) return "epoch_nexus.tuner.preparing";
            if (!host.online()) return "epoch_nexus.tuner.connecting";
            return box.state() == BlockBoxManifest.State.CREATING ? "epoch_nexus.gui.box_phase.CREATING" : "epoch_nexus.tuner.syncing";
        }

        Notice poll(ZoneUiRuntime.Endpoint current, ZoneTunerSelection selection) {
            if (!pending()) return null;
            if (!endpoint.equals(current)) {
                clear();
                return null;
            }
            if (!result.isDone()) {
                String next = hint();
                if (next.equals(lastHint)) return null;
                lastHint = next;
                return new Notice(next, null);
            }
            try {
                result.getNow(null);
                if (selection != null && draft != null && selection.draft() == draft) selection.reset();
                return new Notice("epoch_nexus.tuner.created", null);
            } catch (CompletionException | CancellationException failed) {
                Throwable cause = failed.getCause() == null ? failed : failed.getCause();
                if (cause instanceof CancellationException) return new Notice("epoch_nexus.tuner.cancelled", null);
                return new Notice("epoch_nexus.tuner.failed", cause.getMessage() == null ? cause.toString() : cause.getMessage());
            } finally {
                clear();
            }
        }

        void clear() {
            result = null;
            endpoint = null;
            draft = null;
        }
    }

    private static ZoneTunerSelection selection(Minecraft client) {
        if (world != client.level || selection == null) {
            world = client.level;
            selection = new ZoneTunerSelection(Math.max(ZoneBounds.MIN_BOX_Y, world.getMinBuildHeight()),
                Math.min(ZoneBounds.MAX_BOX_Y, world.getMaxBuildHeight()));
        }
        return selection;
    }

    private static void aim(Minecraft client, ZoneTunerSelection state, boolean ctrl, float partial) {
        var player = client.player;
        var eye = player.getEyePosition(partial);
        var look = player.getViewVector(partial);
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
