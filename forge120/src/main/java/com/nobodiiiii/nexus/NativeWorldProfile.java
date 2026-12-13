package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldProfile;
import net.minecraft.server.level.ServerLevel;

final class NativeWorldProfile {
    static WorldProfile capture(ServerLevel world) {
        net.minecraft.world.level.storage.WorldData info=world.getServer().getWorldData();
        WorldProfile data=new WorldProfile(); data.seed=world.getSeed();
        data.set("Difficulty",info.getDifficulty().getId());
        data.set("DifficultyLocked",info.isDifficultyLocked());
        data.set("GameType",info.getGameType().getId());
        data.set("hardcore",info.isHardcore());
        data.set("allowCommands",info.getAllowCommands());
        data.set("SpawnX",info.overworldData().getXSpawn());
        data.set("SpawnY",info.overworldData().getYSpawn());
        data.set("SpawnZ",info.overworldData().getZSpawn());
        data.set("SpawnAngle",info.overworldData().getSpawnAngle());
        net.minecraft.world.level.border.WorldBorder border=world.getWorldBorder();
        data.set("BorderCenterX",border.getCenterX());
        data.set("BorderCenterZ",border.getCenterZ());
        data.set("BorderSize",border.getSize());
        data.set("BorderSizeLerpTime",border.getLerpRemainingTime());
        data.set("BorderSizeLerpTarget",border.getLerpTarget());
        data.set("BorderSafeZone",border.getDamageSafeZone());
        data.set("BorderDamagePerBlock",border.getDamagePerBlock());
        data.set("BorderWarningBlocks",border.getWarningBlocks());
        data.set("BorderWarningTime",border.getWarningTime());
        return data;
    }

    static void apply(ServerLevel world, WorldProfile data) throws java.io.IOException {
        data.validate();
        net.minecraft.world.level.storage.WorldData info=world.getServer().getWorldData();
        world.getServer().setDifficulty(net.minecraft.world.Difficulty.byId(data.integer("Difficulty")),true);
        world.getServer().setDifficultyLocked(data.values.containsKey("DifficultyLocked") && data.integer("DifficultyLocked")==1);
        info.setGameType(net.minecraft.world.level.GameType.byId(data.integer("GameType")));
        world.setDefaultSpawnPos(new net.minecraft.core.BlockPos(data.integer("SpawnX"),data.integer("SpawnY"),data.integer("SpawnZ")),
                data.values.containsKey("SpawnAngle")?(float)data.number("SpawnAngle"):0);
        if (!data.values.containsKey("BorderSize")) return;
        net.minecraft.world.level.border.WorldBorder border=world.getWorldBorder();
        border.setCenter(data.number("BorderCenterX"),data.number("BorderCenterZ"));
        long duration=data.time("BorderSizeLerpTime");
        if (duration>0) border.lerpSizeBetween(data.number("BorderSize"),data.number("BorderSizeLerpTarget"),duration);
        else border.setSize(data.number("BorderSize"));
        border.setDamageSafeZone(data.number("BorderSafeZone"));
        border.setDamagePerBlock(data.number("BorderDamagePerBlock"));
        border.setWarningBlocks(data.integer("BorderWarningBlocks"));
        border.setWarningTime(data.integer("BorderWarningTime"));
    }
}
