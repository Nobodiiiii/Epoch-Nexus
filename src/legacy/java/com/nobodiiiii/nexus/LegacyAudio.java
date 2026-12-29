package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import net.minecraft.client.audio.ISound;
import net.minecraft.entity.Entity;

/** Let each instance play native sounds; keep background audio on the host and align the observer listener. */
final class LegacyAudio {
    private final LegacyRuntime runtime;
    private boolean managed;
    private boolean observerPaused;

    LegacyAudio(LegacyRuntime runtime) {
        this.runtime = runtime;
    }

    void update() {
        boolean isManaged = AutoRuntime.managed();
        if (!Features.AUDIO) {
            boolean silent = WorldAccess.zoneObserver();
            if (silent && !managed) runtime.mc.getSoundHandler().stopSounds();
            managed = silent;
            return;
        }
        if (Features.DEDUPLICATE && isManaged && !managed) LegacyBindings.stopBackground(runtime.mc);
        managed = isManaged;
        boolean paused = peerPaused();
        if (paused == observerPaused) return;
        observerPaused = paused;
        if (paused) runtime.mc.getSoundHandler().pauseSounds();
        else if (!runtime.mc.isGamePaused()) runtime.mc.getSoundHandler().resumeSounds();
    }

    boolean allow(ISound sound, boolean background) {
        if (sound == null) return true;
        if (!Features.AUDIO) return !WorldAccess.zoneObserver();
        if (AutoRuntime.managed() && (!WorldAccess.mayPublish() || Features.DEDUPLICATE && background)) return false;
        return !peerPaused();
    }

    void listen(Object handler, Object entity, float partial) {
        if (entity instanceof Entity && LegacyBindings.inOverworld(runtime.mc)) {
            ZoneSessionState session = ZoneLocalSession.state();
            ZoneSessionState.State view = session == null ? null : session.current();
            if (view != null && !session.ownsAuthority(view)) {
                ZoneFrameSync sync = ZoneRenderSession.frames();
                ZoneFrameSync.Config config = sync == null ? null : sync.config();
                CameraFramePacket shared = config != null && !sync.ownsAuthority(config) ? sync.camera(config) : null;
                ZoneSessionState.PlayerPose pose = shared == null ? session.peerPose(view) : null;
                if (shared != null || pose != null) {
                    LegacyView saved = new LegacyView((Entity) entity);
                    try {
                        if (shared != null) saved.apply(shared);
                        else saved.apply(pose.x(), pose.y(), pose.z(), pose.yaw(), pose.pitch());
                        LegacyBindings.listen(handler, entity, 1f);
                        return;
                    } finally {
                        saved.restore();
                    }
                }
            }
        }
        LegacyBindings.listen(handler, entity, partial);
    }

    private boolean peerPaused() {
        ZoneSessionState session = ZoneLocalSession.state();
        return session != null && session.pausedByPeer() && LegacyBindings.hasLevel(runtime.mc);
    }
}
