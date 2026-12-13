package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.Snapshot;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.network.NetworkEvent;

/** A handoff can reveal only world frames rendered after its ordered terrain packets were processed. */
final class DestinationFrame {
    private static volatile DestinationFrame current;
    private static long sequence;
    final long id;
    final int chunkX, chunkZ;
    private final String dimension;
    private final double x, y, z;
    private final float yaw, pitch;
    private final Consumer<String> milestone;
    private boolean firstDrawReported;
    private boolean delivered, seen;
    private int frames;

    private DestinationFrame(Snapshot snapshot,Consumer<String> milestone) {
        this.milestone=milestone;
        id = ++sequence;
        x = snapshot.x; y = snapshot.y; z = snapshot.z;
        yaw = snapshot.yaw; pitch = snapshot.pitch;
        dimension = snapshot.dimension;
        chunkX = Mth.floor(x) >> 4; chunkZ = Mth.floor(z) >> 4;
    }

    static DestinationFrame begin(Snapshot snapshot) {
        return begin(snapshot,null);
    }
    static DestinationFrame begin(Snapshot snapshot,Consumer<String> milestone) {
        synchronized (Nexus.bridge()) {
            current = new DestinationFrame(snapshot,milestone);
            Nexus.bridge().clientReady = false;
            return current;
        }
    }

    static boolean pending() { return current != null; }
    static void clear() { synchronized (Nexus.bridge()) { current = null; } }

    static final class Delivered {
        private final long id;
        Delivered(long id) { this.id = id; }
        void encode(FriendlyByteBuf buffer) { buffer.writeLong(id); }
        static Delivered decode(FriendlyByteBuf buffer) { return new Delivered(buffer.readLong()); }
        static void handle(Delivered message, Supplier<NetworkEvent.Context> supplier) {
            NetworkEvent.Context ctx = supplier.get();
            ctx.enqueueWork(() -> {
                DestinationFrame frame = current;
                if (frame != null && frame.id == message.id) {
                    frame.delivered = true;
                    if(frame.milestone!=null) frame.milestone.accept("terrainPacketsApplied");
                }
            });
            ctx.setPacketHandled(true);
        }
    }

    static void rendered(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) return;
        DestinationFrame frame = current;
        if (frame != null && frame.delivered) {
            frame.seen = frame.matches(Minecraft.getInstance(), event.getCamera());
            if(frame.seen && !frame.firstDrawReported && frame.milestone!=null) {
                frame.firstDrawReported=true;
                frame.milestone.accept("firstRestoredWorldDraw");
            }
        }
    }

    private boolean matches(Minecraft mc, Camera camera) {
        if (mc.level == null || mc.player == null || camera.getEntity() != mc.player
                || !dimension.equals(mc.level.dimension().location().toString())
                || mc.player.position().distanceToSqr(x, y, z) > .0025
                || Math.abs(Mth.wrapDegrees(mc.player.getYRot() - yaw)) > 1
                || Math.abs(mc.player.getXRot() - pitch) > 1) return false;
        // A detached third-person camera tracks the same restored player at a view-dependent offset.
        if (!camera.isDetached()) {
            Vec3 eye = camera.getPosition();
            float viewYaw = yaw, viewPitch = pitch;
            if (mc.player.isSleeping()) {
                Direction bed = mc.player.getBedOrientation();
                viewYaw = bed == null ? 0 : bed.toYRot() - 180;
                viewPitch = 0;
            }
            if (Math.abs(eye.x - x) > .05 || Math.abs(eye.z - z) > .05
                    || Math.abs(eye.y - mc.player.getEyeY()) > 1
                    || Math.abs(Mth.wrapDegrees(camera.getYRot() - viewYaw)) > 1
                    || Math.abs(camera.getXRot() - viewPitch) > 1) return false;
        }
        for (int cz = chunkZ - 1; cz <= chunkZ + 1; cz++)
            for (int cx = chunkX - 1; cx <= chunkX + 1; cx++) {
                LevelChunk chunk = mc.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) return false;
                if (cx != chunkX || cz != chunkZ) continue;
                BlockPos eye = mc.player.blockPosition().atY(Mth.floor(mc.player.getEyeY()));
                if (!mc.level.isOutsideBuildHeight(eye) && !chunk.getSection(chunk.getSectionIndex(eye.getY())).hasOnlyAir()
                        && !mc.levelRenderer.isChunkCompiled(eye)) return false;
            }
        return mc.levelRenderer.hasRenderedAllChunks();
    }

    // Called at render-tick END while holding the same bridge lock as begin()/clear().
    static boolean finishFrame(Minecraft mc) {
        DestinationFrame frame = current;
        if (frame == null) return false;
        if (frame.seen && mc.getOverlay() == null && (mc.screen == null || mc.screen instanceof Nexus.FreezeScreen))
            frame.frames++;
        else frame.frames = 0;
        frame.seen = false;
        return frame.frames >= 2;
    }
}
