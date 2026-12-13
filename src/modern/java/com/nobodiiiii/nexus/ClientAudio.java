package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ClientAudioGate;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderFrame;
import com.nobodiiiii.nexus.zone.ZoneSoundEvent;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.sound.PlaySoundEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.UUID;
import java.util.LinkedHashSet;

@Mod.EventBusSubscriber(modid = ModIdentity.ID, value = Dist.CLIENT)
public final class ClientAudio {
    private static final ClientAudioGate OUTPUT = new ClientAudioGate(
            () -> WorldAccess.mayPublish() && !WorldAccess.zoneObserver() && !Nexus.audioHeld(), ClientAudio::setMasterGain,
            () -> Minecraft.getInstance().getSoundManager().stop());
    private static SoundEngine engine;
    private static final ThreadLocal<SoundInstance> RELAYED = new ThreadLocal<>();
    private static final LinkedHashSet<UUID> PLAYED = new LinkedHashSet<>();

    static void update(Minecraft client) {
        boolean paused = isPaused(client);
        float master = client.options.getSoundSourceVolume(SoundSource.MASTER);
        var frame = ZoneCameraClient.audioFrame();
        var sync = ZoneLocalSession.frames();
        if (sync != null && frame != null && frame.bounds.isBlockBox()) {
            sync.localMaster(master);
            float gain = spatialGain(client, frame, sync);
            if (gain >= 0) {
                OUTPUT.update(paused || sync.pausedByPeer(), Math.min(master, gain), true);
                return;
            }
        }
        OUTPUT.update(paused, master);
        for (ZoneSoundEvent sound = ZoneCameraClient.pollSound(); sound != null; sound = ZoneCameraClient.pollSound()) {
            if (OUTPUT.blocksNewSounds(paused) || frame == null || !frame.ownsAuthority || sound.playerEpoch != frame.playerEpoch
                || sound.playerEpoch != ZoneNativeInput.playerEpoch() || !PLAYED.add(sound.id)) continue;
            if (PLAYED.size() > 512) PLAYED.remove(PLAYED.iterator().next());
            var nativeSound = ZoneNativeSound.playback(sound);
            RELAYED.set(nativeSound);
            try { client.getSoundManager().play(nativeSound); }
            finally { RELAYED.remove(); }
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void play(PlaySoundEvent event) {
        engine = event.getEngine();
        Minecraft client = Minecraft.getInstance();
        var sound = event.getSound();
        if (sound == null) return;
        var frame = ZoneCameraClient.audioFrame();
        if (frame != null && frame.bounds.isBlockBox() && !frame.ownsAuthority) {
            var sync = ZoneLocalSession.frames();
            if (sync == null || !OUTPUT.allowsSpatial(isPaused(client)) || sync.pausedByPeer()
                || spatialGain(client, frame, sync) <= 0 || !boxSound(frame, sound)) event.setSound(null);
            return;
        }
        if (!route(client, sound, event.getOriginalSound(), frame) || OUTPUT.blocksNewSounds(isPaused(client))) event.setSound(null);
    }

    private static float spatialGain(Minecraft client, RenderFrame frame, ZoneFrameSync sync) {
        if (frame.ownsAuthority || frame.camera == null || !WorldAccess.zoneObserver() || !WorldAccess.mayPublish()
            || WorldAccess.zoneBoundaryBlocked() || Nexus.audioHeld() || client.level == null
            || client.level.dimension() != Level.OVERWORLD) return -1;
        var config = sync.config();
        if (config == null || config.bounds() != frame.bounds || config.epoch() != frame.playerEpoch
            || sync.camera(config) == null) return -1;
        return sync.peerMaster(config);
    }

    static boolean boxSound(RenderFrame frame, SoundInstance sound) {
        if (sound.isRelative() || sound.getSource() == SoundSource.MUSIC || sound.getSource() == SoundSource.MASTER)
            return frame.ownsAuthority;
        return frame.ownsScene(sound.getX(), sound.getY(), sound.getZ());
    }

    // The observer can skip world draws. Refresh its OpenAL listener even on those frames.
    static void follow(Minecraft client, ZoneCameraMath.CameraFramePacket camera) {
        client.getSoundManager().updateSource(new ListenerCamera(camera));
    }

    static final class ListenerCamera extends Camera {
        ListenerCamera(ZoneCameraMath.CameraFramePacket camera) {
            setPosition(camera.position.x, camera.position.y, camera.position.z);
            setRotation(camera.yaw, camera.pitch);
        }

        @Override public boolean isInitialized() { return true; }
    }

    private static boolean route(Minecraft client, SoundInstance sound, SoundInstance original, RenderFrame frame) {
        if (RELAYED.get() == original || sound.isRelative() || client.level == null || !client.level.dimension().equals(Level.OVERWORLD)) return true;
        if (frame == null || WorldAccess.zoneBoundaryBlocked()) return true;
        if (frame.bounds.isBlockBox()) return boxSound(frame, sound);
        if (sound.getSource() == SoundSource.MUSIC || sound.getSource() == SoundSource.MASTER) return true;
        boolean local = frame.special == frame.bounds.owns(sound.getX(), sound.getZ());
        if (frame.ownsAuthority && !WorldAccess.zoneObserver()) return local;
        if (local) {
            try {
                ZoneSoundEvent relay = relaySnapshot(client.getSoundManager(), sound, frame.playerEpoch);
                if (relay != null) ZoneCameraClient.relaySound(relay);
            } catch (IllegalArgumentException invalid) {
                Nexus.bridge().diagnostics.put("zoneAudioUnsupportedSound", sound.getLocation().toString());
            }
        }
        return false;
    }

    static ZoneSoundEvent relaySnapshot(SoundManager manager, SoundInstance sound, long playerEpoch) {
        if (sound.isLooping() || !sound.canPlaySound()) return null;
        // Forge posts PlaySoundEvent before SoundEngine resolves the chosen sample.
        if (sound.getSound() == null && sound.resolve(manager) == null) return null;
        var sample = sound.getSound();
        if (sample == null || sample == SoundManager.EMPTY_SOUND) return null;
        float volume = sound.getVolume();
        if (volume <= 0) return null;
        return new ZoneSoundEvent(UUID.randomUUID(), sound.getLocation().toString(),
            ZoneSoundEvent.Category.valueOf(sound.getSource().name()), playerEpoch, sound.getX(), sound.getY(), sound.getZ(),
            volume, sound.getPitch(), sound.getAttenuation() == SoundInstance.Attenuation.LINEAR);
    }

    private static boolean isPaused(Minecraft client) {
        return client.isPaused() || client.hasSingleplayerServer() && !client.getSingleplayerServer().isPublished()
                && (client.screen != null && client.screen.isPauseScreen()
                    || client.getOverlay() != null && client.getOverlay().isPauseScreen());
    }

    private static void setMasterGain(float gain) {
        if (engine != null) engine.updateCategoryVolume(SoundSource.MASTER, gain);
    }

    private ClientAudio() {}
}
