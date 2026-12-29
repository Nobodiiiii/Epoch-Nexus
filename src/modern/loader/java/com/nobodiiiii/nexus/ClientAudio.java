package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.minecraftforge.client.event.sound.PlaySoundEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/** Let each instance play native sounds; keep background audio on the host and align the observer listener. */
public final class ClientAudio {
    private static boolean managed;
    private static boolean observerPaused;
    private static ListenerCamera lastListener;

    static void update(Minecraft client) {
        boolean isManaged = AutoRuntime.managed();
        if (!Features.AUDIO) {
            boolean silent = WorldAccess.zoneObserver();
            if (silent && !managed) client.getSoundManager().stop();
            managed = silent;
            return;
        }
        if (Features.DEDUPLICATE && isManaged && !managed) {
            var sounds = client.getSoundManager();
            sounds.stop(null, SoundSource.MUSIC);
            sounds.stop(null, SoundSource.WEATHER);
            sounds.stop(null, SoundSource.AMBIENT);
        }
        managed = isManaged;
        boolean paused = peerPaused(client);
        if (paused == observerPaused) return;
        observerPaused = paused;
        if (paused) client.getSoundManager().pause();
        else if (!client.isPaused()) client.getSoundManager().resume();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void play(PlaySoundEvent event) {
        var sound = event.getSound();
        if (sound == null) return;
        if (!allow(AutoRuntime.managed(), WorldAccess.mayPublish(), peerPaused(Minecraft.getInstance()), sound.getSource()))
            event.setSound(null);
        else if (ZoneNativeUse.dispatching())
            ZoneHeldUse.played(sound.getSource(),sound.getLocation(),sound.getX(),sound.getY(),sound.getZ());
    }

    static boolean allow(boolean managed, boolean mayPublish, boolean peerPaused, SoundSource source) {
        if (!Features.AUDIO) return !WorldAccess.zoneObserver();
        if (managed && (!mayPublish || Features.DEDUPLICATE && isBackground(source))) return false;
        return !peerPaused;
    }

    private static boolean isBackground(SoundSource source) {
        return source == SoundSource.MUSIC || source == SoundSource.WEATHER || source == SoundSource.AMBIENT;
    }

    private static boolean peerPaused(Minecraft client) {
        var session = ZoneLocalSession.state();
        return session != null && session.pausedByPeer() && client.level != null;
    }

    /** Single per-frame OpenAL listener source; active owner keeps vanilla camera, observer follows peer view. */
    public static Camera listenerCamera(Camera nativeCamera) {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.level == null || !client.level.dimension().equals(Level.OVERWORLD)) return nativeCamera;
        var session = ZoneLocalSession.state();
        var current = session == null ? null : session.current();
        if (current == null || session.ownsAuthority(current)) return nativeCamera;
        var sync = ZoneRenderSession.frames();
        var config = sync == null ? null : sync.config();
        if (config != null && !sync.ownsAuthority(config)) {
            var shared = sync.camera(config);
            if (shared != null) return cachedListener(shared.position.x, shared.position.y, shared.position.z, shared.yaw, shared.pitch);
        }
        var pose = session.peerPose(current);
        if (pose != null) return cachedListener(pose.x(), pose.y(), pose.z(), pose.yaw(), pose.pitch());
        return nativeCamera;
    }

    private static ListenerCamera cachedListener(double x, double y, double z, float yaw, float pitch) {
        ListenerCamera cached = lastListener;
        if (cached != null && cached.matches(x, y, z, yaw, pitch)) return cached;
        ListenerCamera next = new ListenerCamera(x, y, z, yaw, pitch);
        lastListener = next;
        return next;
    }

    static final class ListenerCamera extends Camera {
        private final double lx, ly, lz;
        private final float lyaw, lpitch;

        ListenerCamera(double x, double y, double z, float yaw, float pitch) {
            lx = x; ly = y; lz = z; lyaw = yaw; lpitch = pitch;
            setPosition(x, y, z);
            setRotation(yaw, pitch);
        }

        ListenerCamera(ZoneCameraMath.CameraFramePacket camera) {
            this(camera.position.x, camera.position.y, camera.position.z, camera.yaw, camera.pitch);
        }

        boolean matches(double x, double y, double z, float yaw, float pitch) {
            return lx == x && ly == y && lz == z && lyaw == yaw && lpitch == pitch;
        }

        @Override public boolean isInitialized() { return true; }
    }

    private ClientAudio() {}
}
