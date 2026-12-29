package com.nobodiiiii.nexus;

import net.minecraft.entity.item.EntityItem;
import net.minecraft.nbt.NBTTagCompound;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import java.nio.file.Path;
import java.io.*;
import net.minecraft.nbt.CompressedStreamTools;
import com.nobodiiiii.nexus.bridge.SnbtFields;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;

final class LegacyPlatform {
    private LegacyPlatform() {}

    static net.minecraft.nbt.NBTTagString string(String value) { return new net.minecraft.nbt.NBTTagString(value); }
    // The four native metadata bits carry two collision bits, light blocking
    // and tile presence. EMPTY and PASSABLE have the same native collision.
    static int proxyMeta(ProxyBlockFlags flags) {
        return proxyShape(flags.collisionShape().ordinal(), flags.opaque()) | (flags.capabilityMask() == 0 ? 0 : 8);
    }
    static int proxyShape(int shape, boolean opaque) {
        return (shape & 3) | (opaque ? 4 : 0);
    }
    static int proxyOpacity(int meta) { return (meta & 4) != 0 ? 15 : 0; }

    static Path savePath(MinecraftServer server, WorldServer level) {
        return level.getSaveHandler().getWorldDirectory().toPath();
    }
    static void save(WorldServer level) throws Exception {
        // Match the native server save. The incremental pass stops at 24 chunks
        // and WorldServer discards its incomplete result. Flushing is separate.
        level.saveAllChunks(true, null);
    }
    static void stopMotion(EntityPlayerMP p) { p.motionX = p.motionY = p.motionZ = 0; }
    static void motion(EntityPlayerMP p, ZonePlayerMotion movement) {
        p.motionX = movement.vx;
        p.motionY = movement.vy;
        p.motionZ = movement.vz;
        p.onGround = movement.has(ZonePlayerMotion.ON_GROUND);
    }

    static NBTTagCompound nativeTag(SnbtFields fields) throws IOException {
        return CompressedStreamTools.readCompressed(new ByteArrayInputStream(PortableNbt.encode(fields)));
    }

    static SnbtFields fields(NBTTagCompound data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(data, out);
        return PortableNbt.decode(out.toByteArray());
    }

    static String dropPlayer(EntityPlayerMP p) { return p.getGameProfile().getName(); }
    static String dropOwner(NBTTagCompound tag, String key) { return tag.getString(key); }
    static void dropOwner(NBTTagCompound tag, String key, String value) { tag.setString(key,value); }
    static void velocity(EntityItem item, Point v) { item.motionX = v.x(); item.motionY = v.y(); item.motionZ = v.z(); }
}
