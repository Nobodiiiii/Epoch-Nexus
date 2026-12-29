package com.nobodiiiii.nexus;

import net.minecraft.entity.item.ItemEntity;
import net.minecraft.nbt.CompoundNBT;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.nbt.StringNBT;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.server.ServerWorld;
import net.minecraft.world.storage.FolderName;
import java.nio.file.Path;
import java.io.IOException;
import net.minecraft.nbt.JsonToNBT;
import com.nobodiiiii.nexus.bridge.SnbtFields;

final class LegacyPlatform {
    private LegacyPlatform() {}

    static StringNBT string(String value) { return StringNBT.valueOf(value); }
    static int proxyMeta(com.nobodiiiii.nexus.box.ProxyBlockFlags flags) {
        return flags.collisionShape().ordinal() | (flags.capabilityMask() == 0 ? 0 : 8)
            | flags.lightLevel() << 4 | (flags.opaque() ? 256 : 0);
    }
    static Path savePath(MinecraftServer server, ServerWorld level) { return server.getWorldPath(FolderName.ROOT); }
    static void save(ServerWorld level) { level.save(null, false, false); }
    static void stopMotion(ServerPlayerEntity player) { player.setDeltaMovement(0, 0, 0); }
    static void motion(ServerPlayerEntity player, ZonePlayerMotion movement) {
        player.setDeltaMovement(movement.vx, movement.vy, movement.vz);
        player.setOnGround(movement.has(ZonePlayerMotion.ON_GROUND));
    }

    static CompoundNBT nativeTag(SnbtFields fields) throws IOException {
        try { return JsonToNBT.parseTag(fields.toString()); }
        catch (com.mojang.brigadier.exceptions.CommandSyntaxException invalid) { throw new IOException(invalid); }
    }
    static SnbtFields fields(CompoundNBT data) throws IOException { return SnbtFields.parse(data.toString()); }

    static String dropPlayer(ServerPlayerEntity p) { return p.getUUID().toString(); }
    static String dropOwner(CompoundNBT tag, String key) { return tag.hasUUID(key) ? tag.getUUID(key).toString() : ""; }
    static void dropOwner(CompoundNBT tag, String key, String value) { tag.putUUID(key,java.util.UUID.fromString(value)); }
    static void velocity(ItemEntity item, Point v) { item.setDeltaMovement(v.x(),v.y(),v.z()); }
}
