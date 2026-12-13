package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneSoundEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;

final class ZoneNativeSound {
    static SoundInstance playback(ZoneSoundEvent sound) {
        return new SimpleSoundInstance(new ResourceLocation(sound.event),
            SoundSource.valueOf(sound.category.name()), sound.volume, sound.pitch, RandomSource.create(sound.id.getLeastSignificantBits()),
            false, 0, sound.linearAttenuation ? SoundInstance.Attenuation.LINEAR : SoundInstance.Attenuation.NONE,
            sound.x, sound.y, sound.z, false);
    }

    private ZoneNativeSound() {}
}
