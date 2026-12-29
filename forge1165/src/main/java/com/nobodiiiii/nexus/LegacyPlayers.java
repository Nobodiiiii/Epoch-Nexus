package com.nobodiiiii.nexus;

import net.minecraft.entity.player.*;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.potion.EffectInstance;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;
import net.minecraft.potion.Effect;
import net.minecraft.world.server.ServerWorld;
import net.minecraft.world.GameType;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.network.play.server.SHeldItemChangePacket;
import net.minecraft.network.play.server.SEntityVelocityPacket;
import net.minecraftforge.registries.ForgeRegistries;

final class LegacyPlayers {
    private LegacyPlayers() {}

    static int mode(ServerPlayerEntity p) { return p.gameMode.getGameModeForPlayer().getId(); }
    static void mode(ServerPlayerEntity p, int value) { if (mode(p) != value) p.setGameMode(GameType.byId(value)); }
    static double feet(PlayerEntity p) { return p.getBoundingBox().minY; }
    static boolean using(PlayerEntity p) { return p.isUsingItem(); }
    static void endUse(ServerPlayerEntity p) { if (p.isUsingItem()) p.releaseUsingItem(); }
    static void clearUse(PlayerEntity p) { p.stopUsingItem(); }
    static boolean fallFlying(PlayerEntity p) { return p.isFallFlying(); }
    static void fallFlying(ServerPlayerEntity p,boolean value) {
        if (value) p.startFallFlying();
        else if (p.isFallFlying()) p.stopFallFlying();
    }
    static void stop(ServerPlayerEntity p) { endUse(p); if (p.isPassenger()) p.stopRiding(); }
    static void teleport(ServerPlayerEntity p, double x, double y, double z, float yaw, float pitch) {
        p.connection.teleport(x,y,z,yaw,pitch);
    }
    static void track(ServerWorld world, ServerPlayerEntity p) {
        world.getChunkSource().move(p);
    }
    static void notifySlot(ServerPlayerEntity p) {
        p.connection.send(new SHeldItemChangePacket(p.inventory.selected));
    }
    static void notifyState(ServerPlayerEntity p) {
        notifySlot(p);
        p.connection.send(new SEntityVelocityPacket(p));
    }
    static boolean clear(ServerWorld w, ServerPlayerEntity p, double x, double y, double z) {
        AxisAlignedBB box=p.getBoundingBox().move(x-p.getX(),y-feet(p),z-p.getZ());
        return w.getWorldBorder().isWithinBounds(box) && w.noCollision(p,box);
    }
    private static AxisAlignedBB landingBox(Point foot,ZonePlayerMotion state) {
        net.minecraft.entity.Pose pose=state.has(ZonePlayerMotion.FALL_FLYING) ? net.minecraft.entity.Pose.FALL_FLYING :
            state.has(ZonePlayerMotion.SHIFT) ? net.minecraft.entity.Pose.CROUCHING : net.minecraft.entity.Pose.STANDING;
        PlayerEntity player=LegacyHooks.integrated().resident();
        return player.getDimensions(pose).makeBoundingBox(foot.x,foot.y,foot.z);
    }
    static boolean landingReady(ServerWorld world,Point foot,ZonePlayerMotion state) {
        AxisAlignedBB b=landingBox(foot,state).inflate(1.0+1.0E-7);
        return ZoneWorld.landingReady(world,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }
    static boolean clear(ServerWorld world,ServerPlayerEntity p,LegacyAvatar landing) {
        AxisAlignedBB box=landingBox(landing.at,landing.movement);
        return world.getWorldBorder().isWithinBounds(box) &&
            world.noCollision(p,landing.inPlace ? box.deflate(ZonePlayerSwitch.CONTACT_EPSILON) : box);
    }
    static void continueMovement(ServerPlayerEntity p,double x,double y,double z) {
        net.minecraft.util.math.vector.Vector3d velocity=p.getDeltaMovement();
        p.move(net.minecraft.entity.MoverType.SELF,new net.minecraft.util.math.vector.Vector3d(x-p.getX(),y-feet(p),z-p.getZ()));
        teleport(p,p.getX(),feet(p),p.getZ(),p.yRot,p.xRot);
        p.setDeltaMovement(velocity);
        notifyState(p);
    }
    static void retireDetachedEntities(net.minecraft.server.MinecraftServer server,ServerPlayerEntity player) {
        if (!player.getGameProfile().getName().equals(server.getSingleplayerName())) return;
        CompoundNBT saved=server.getPlayerList().getSingleplayerData();
        if (saved==null) saved=server.getWorldData().getLoadedPlayerTag();
        if (saved==null || !saved.hasUUID("UUID") || !player.getUUID().equals(saved.getUUID("UUID"))) return;
        if (!player.isPassenger()) saved.remove("RootVehicle");
        if (player.getShoulderEntityLeft().isEmpty()) saved.remove("ShoulderEntityLeft");
        if (player.getShoulderEntityRight().isEmpty()) saved.remove("ShoulderEntityRight");
    }
    static String effectName(EffectInstance effect) { return effect.getEffect().getRegistryName().toString(); }
    static boolean sameEffect(EffectInstance a,EffectInstance b) { return a.getEffect()==b.getEffect(); }
    static void mergeData(CompoundNBT dest,CompoundNBT source) {
        dest.merge(source);
    }
    static String effect(int id) {
        Effect effect = Effect.byId(id);
        return effect == null || effect.getRegistryName() == null ? null : effect.getRegistryName().toString();
    }
    static int effect(String name) {
        Effect effect = ForgeRegistries.POTIONS.getValue(new ResourceLocation(name));
        return effect == null ? -1 : Effect.getId(effect);
    }
}
