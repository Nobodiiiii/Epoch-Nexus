package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkSnapshot;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;

import java.io.IOException;
import java.util.Base64;

/** Converts the authoritative section light samples to the target version's native nibble layout. */
final class ZoneLightBoundary {
    @FunctionalInterface interface Queue {
        void section(LightLayer layer, SectionPos section, DataLayer data);
    }

    static void seed(ChunkSnapshot snapshot, boolean hasSky, Queue queue) throws IOException {
        if (snapshot.portalLight == null) return;
        // Decode the complete sample before queueing any layer of this revision.
        int count = snapshot.sizeY / 16;
        byte[][] samples = new byte[count][];
        for (var entry : snapshot.portalLight.entrySet()) {
            int index = Integer.parseInt(entry.getKey());
            if (index < 0 || index >= count) throw new IOException("Invalid section in zone light snapshot");
            byte[] light = Base64.getDecoder().decode(entry.getValue());
            if (light.length != 4096) throw new IOException("Invalid zone light snapshot size");
            samples[index] = light;
        }
        for (int index = 0; index < count; index++) {
            byte[] sample = samples[index];
            if (sample == null) continue;
            SectionPos position = SectionPos.of(snapshot.chunkX, snapshot.y0 / 16 + index, snapshot.chunkZ);
            queue.section(LightLayer.BLOCK, position, unpack(sample, false));
            if (hasSky) queue.section(LightLayer.SKY, position, unpack(sample, true));
        }
    }

    private static DataLayer unpack(byte[] sample, boolean sky) {
        byte[] nativeLight = new byte[2048];
        int shift = sky ? 4 : 0;
        for (int i = 0; i < nativeLight.length; i++) {
            int first = sample[2 * i] >>> shift & 15;
            int second = sample[2 * i + 1] >>> shift & 15;
            nativeLight[i] = (byte) (first | second << 4);
        }
        return new DataLayer(nativeLight);
    }

    private ZoneLightBoundary() {}
}
