package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneSoundEvent;
import com.nobodiiiii.nexus.zone.ZoneViewChannel;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Shares the authoritative camera without moving the observing client's player or doing RPC on the renderer. */
final class ZoneCameraClient implements AutoCloseable {
    private static volatile ZoneCameraClient session;
    private static ZoneFrameWire.RenderFrame drawing;
    private static float configuredFov;
    private record NativeCamera(ZoneCameraMath.Vec3 position, float yaw, float pitch, float roll, float partial, float far) {}
    private static NativeCamera nativeCamera;

    private final ZoneViewChannel channel;
    private final ZoneFrameSync sync;
    private final boolean special;
    private final ScheduledExecutorService audioRelay;
    private final ArrayBlockingQueue<ZoneSoundEvent> outgoingAudio = new ArrayBlockingQueue<>(64);
    private final ArrayBlockingQueue<ZoneSoundEvent> incomingAudio = new ArrayBlockingQueue<>(64);
    private long audioCursor;
    private volatile ZoneFrameWire.RenderFrame audioFrame;

    private ZoneCameraClient(ZoneViewChannel channel, ZoneFrameSync sync, boolean special) {
        this.channel = channel;
        this.sync = sync;
        this.special = special;
        audioRelay = channel == null ? null : Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "Epoch Nexus native zone audio");
            thread.setDaemon(true);
            return thread;
        });
        if (audioRelay != null) audioRelay.scheduleWithFixedDelay(this::exchangeAudio, 0, 25, TimeUnit.MILLISECONDS);
    }

    private void exchangeAudio() {
        var frame = audioFrame;
        if (frame == null) return;
        try {
            if (!outgoingAudio.isEmpty()) {
                var batch = new ArrayList<ZoneSoundEvent>();
                outgoingAudio.drainTo(batch, ZoneSoundEvent.BATCH_LIMIT);
                channel.publishSounds(batch);
            }
            if (!frame.ownsAuthority) return;
            for (var delivery : channel.soundsAfter(audioCursor)) {
                audioCursor = delivery.sequence;
                if (!incomingAudio.offer(delivery.sound)) {
                    incomingAudio.poll();
                    incomingAudio.offer(delivery.sound);
                }
            }
        } catch (IOException | RuntimeException failed) {
            Nexus.bridge().diagnostics.put("zoneAudioRelayError", failed.toString());
        }
    }

    static ZoneFrameWire.RenderFrame audioFrame() {
        var current = session;
        return current == null ? null : current.audioFrame;
    }

    static void relaySound(ZoneSoundEvent sound) {
        var current = session;
        if (current != null && current.channel != null && !current.outgoingAudio.offer(sound)) {
            current.outgoingAudio.poll();
            current.outgoingAudio.offer(sound);
        }
    }

    static ZoneSoundEvent pollSound() {
        var current = session;
        return current == null ? null : current.incomingAudio.poll();
    }

    static void begin(Minecraft client) {
        ZoneInputRouter.pump(client);
        drawing = null;
        nativeCamera = null;
        configuredFov = Float.NaN;
        if (!ZoneLocalSession.live() || client.level == null || !client.level.dimension().equals(Level.OVERWORLD)
            || !WorldAccess.zonePlayerAttached() && WorldAccess.zoneProjection() == null) {
            detach();
            return;
        }
        var sync = ZoneLocalSession.frames();
        var config = sync == null ? null : sync.config();
        if (config == null) {
            detach();
            return;
        }
        boolean special = WorldAccess.zoneProjection() != null;
        if (session != null && (session.special != special || session.sync != sync
            || (session.channel == null) != config.bounds().isBlockBox())) detach();
        if (WorldAccess.zoneBoundaryBlocked()) {
            if (session != null) session.audioFrame = null;
            ZoneRenderCapture.begin(null);
            return;
        }
        // Each box world keeps its own native sound instances, including mod-only resources and loops.
        if (session == null && config.bounds().isBlockBox()) session = new ZoneCameraClient(null, sync, special);
        if (session == null) {
            String root = System.getProperty("nexus.ipcAuthority", "");
            String id = System.getProperty("nexus.sessionId", "");
            String instance = System.getProperty("nexus.instanceId", "");
            if (root.isEmpty() || id.isEmpty() || instance.isEmpty()) return;

            try {
                var service = WorldService.open(Path.of(root), System.getProperty("nexus.worldId", ""));
                session = new ZoneCameraClient(new ZoneViewChannel(service, id, instance), sync, special);
            } catch (RuntimeException | LinkageError failure) {
                Nexus.bridge().diagnostics.put("zoneCameraRelayError", failure.toString());
                return;
            }
        }
        boolean owns = sync.ownsAuthority(config);
        var latest = sync.camera(config);
        ZoneFramePresenter.prepare(client, sync, config, special, latest);
        ZoneRenderCapture.configure(config);
        var shared = owns ? null : sync.camera(config);
        if (shared != null && config.bounds().isBlockBox()) ClientAudio.follow(client, shared);
        session.audioFrame = new ZoneFrameWire.RenderFrame(config.layout(), config.bounds(), config.epoch(), special, owns, shared);
        drawing = session.audioFrame;
        ZoneRenderCapture.begin(drawing);
        Nexus.bridge().diagnostics.remove("zoneCameraRelayError");
    }

    static void end() {
        if (drawing != null) ZoneRenderCapture.begin(null);
        drawing = null;
    }

    static void fieldOfView(double fov) {
        if (drawing != null && fov > 0 && fov < 180) configuredFov = (float) fov;
    }

    static ZoneCameraMath.CameraFramePacket camera(Camera camera, float yaw, float pitch, float roll, float partial, float far) {
        var frame = drawing;
        var current = session;
        if (frame == null || current == null) return null;
        var shared = frame.camera;
        var position = camera.getPosition();
        if (shared == null && frame.ownsAuthority && !WorldAccess.zoneObserver()
            && ZoneNativeInput.playerEpoch() == frame.playerEpoch
            && Float.isFinite(configuredFov) && far > 0.05f && Float.isFinite(far)) {
            nativeCamera = new NativeCamera(new ZoneCameraMath.Vec3(position.x, position.y, position.z),
                yaw, pitch, -roll, Math.max(0, Math.min(1, partial)), far);
        }
        if (shared != null) {
            try {
                NativePose.POSITION.invoke(camera, shared.position.x, shared.position.y, shared.position.z);
                // Forge's setAnglesInternal only writes the two angles. Billboards, particles and
                // camera near-plane samples also consume the native quaternion and basis vectors.
                NativePose.ROTATION.invoke(camera, shared.yaw, shared.pitch);
            } catch (ReflectiveOperationException failure) { throw new IllegalStateException("时区无法应用原生相机位姿", failure); }
        }
        return shared;
    }

    static boolean shouldPublishView() { return nativeCamera != null; }

    static void publishView(ZoneViewTransform transform) {
        var local = nativeCamera;
        nativeCamera = null;
        var frame = drawing;
        if (local == null || frame == null) return;
        var layout = frame.layout;
        var player = Minecraft.getInstance().player;
        if (player == null) return;
        var motion = player.getDeltaMovement();
        var published = session.sync.publish(new ZoneCameraMath.CameraFramePacket(0, local.position, local.yaw, local.pitch,
            local.roll, configuredFov, 0.05f, local.far, layout.width, layout.height, local.partial,
            frame.playerEpoch, layout.resourceEpoch, layout.borderRevision, frame.bounds, transform),
            player.getX(), player.getY(), player.getZ(), (frame.bounds.isBlockBox() ? Math.hypot(Math.hypot(motion.x, motion.z), motion.y)
                : Math.hypot(motion.x, motion.z)) * 20);
        if (published == null) return;
        drawing = new ZoneFrameWire.RenderFrame(layout, frame.bounds, frame.playerEpoch, frame.special, true, published);
        session.audioFrame = drawing;
        ZoneRenderCapture.begin(drawing);
    }

    static ZoneCameraMath.CameraFramePacket sharedCamera() { return drawing == null ? null : drawing.camera; }

    static boolean rejectHit(Minecraft game) {
        if (WorldAccess.zoneObserver()) return true;
        if (game.player == null || game.level == null || game.level.dimension() != Level.OVERWORLD) return false;
        var server = game.getSingleplayerServer();
        if (game.hitResult instanceof net.minecraft.world.phys.EntityHitResult hit)
            return !ZoneTicketManager.clientOwns(server, hit.getEntity().getRootVehicle().blockPosition());
        return game.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit
            && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
            && !ZoneTicketManager.clientOwns(server, hit.getBlockPos());
    }

    static boolean rejectHit(Minecraft game, boolean use) {
        return rejectHit(game) && !(use && localBoxPlacement(game));
    }

    static boolean localBoxPlacement(Minecraft game) {
        var server = game.getSingleplayerServer();
        if (server == null || game.player == null || WorldAccess.zoneObserver()
            || !(game.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit) || hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK
            || !ZoneTicketManager.hasBox(server.overworld()) || ZoneTicketManager.clientOwns(server, hit.getBlockPos())) return false;
        return ZoneTicketManager.localBoxPlacement(game.player, net.minecraft.world.InteractionHand.MAIN_HAND, hit,
            pos -> ZoneTicketManager.clientOwns(server, pos))
            || ZoneTicketManager.localBoxPlacement(game.player, net.minecraft.world.InteractionHand.OFF_HAND, hit,
                pos -> ZoneTicketManager.clientOwns(server, pos));
    }

    static boolean rejectPlacement(net.minecraft.world.entity.player.Player player, net.minecraft.world.InteractionHand hand,
                                   net.minecraft.world.phys.BlockHitResult hit) {
        var server = Minecraft.getInstance().getSingleplayerServer();
        if (!ZoneTicketManager.controlsClient(server) || player.getCommandSenderWorld().dimension() != Level.OVERWORLD) return false;
        if (ZoneTicketManager.hasBox(server.overworld()))
            return player.getItemInHand(hand).getItem() instanceof net.minecraft.world.item.BlockItem
                && !ZoneTicketManager.localBoxPlacement(player, hand, hit, pos -> ZoneTicketManager.clientOwns(server, pos));
        return ZoneTicketManager.rejectPlacement(player, hand, hit, pos -> ZoneTicketManager.clientOwns(server, pos));
    }

    static ZoneFrameWire.RenderFrame renderFrame() { return drawing; }

    static void detach() {
        if (session != null) {
            session.close();
            session = null;
            ZoneRenderCapture.detach();
        }
        drawing = null;
    }

    @Override public void close() {
        if (audioRelay != null) audioRelay.shutdownNow();

    }

    private static final class NativePose {
        static final Method ROTATION = ObfuscationReflectionHelper.findMethod(Camera.class, "m_90572_", float.class, float.class);
        static final Method POSITION = ObfuscationReflectionHelper.findMethod(Camera.class, "m_90584_", double.class, double.class, double.class);
    }
}
