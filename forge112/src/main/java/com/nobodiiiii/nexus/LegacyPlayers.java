package com.nobodiiiii.nexus;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.potion.Potion;
import net.minecraft.world.WorldServer;
import net.minecraft.world.GameType;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.network.play.server.SPacketHeldItemChange;
import net.minecraft.network.play.server.SPacketEntityVelocity;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;

final class LegacyPlayers {
    private LegacyPlayers() {}

    static int mode(EntityPlayerMP p) { return p.interactionManager.getGameType().getID(); }
    static void mode(EntityPlayerMP p, int value) { p.setGameType(GameType.getByID(value)); }
    static double feet(EntityPlayer p) { return p.getEntityBoundingBox().minY; }
    static boolean fallFlying(EntityPlayer p) { return p.isElytraFlying(); }
    static void fallFlying(EntityPlayerMP p, boolean value) {
        if (value) p.setElytraFlying();
        else if (p.isElytraFlying()) p.clearElytraFlying();
    }
    static boolean using(EntityPlayer p) { return p.isHandActive(); }
    static void clearUse(EntityPlayer p) { p.resetActiveHand(); }
    static void endUse(EntityPlayerMP p) { if (p.isHandActive()) p.stopActiveHand(); }
    static void stop(EntityPlayerMP p) { endUse(p); if (p.isRiding()) p.dismountRidingEntity(); }
    static void teleport(EntityPlayerMP p, double x, double y, double z, float yaw, float pitch) {
        p.connection.setPlayerLocation(x, y, z, yaw, pitch);
    }
    static void track(WorldServer world, EntityPlayerMP p) {
        world.getPlayerChunkMap().updateMovingPlayer(p);
    }
    static void retireDetachedEntities(net.minecraft.server.MinecraftServer server, EntityPlayerMP player) {
        if (!player.getName().equals(server.getServerOwner())) return;
        net.minecraft.nbt.NBTTagCompound saved = server.getPlayerList().getHostPlayerData();
        if (saved == null) saved = LegacyBindings.overworld(server).getWorldInfo().getPlayerNBTTagCompound();
        if (saved == null || !saved.hasUniqueId("UUID") || !player.getUniqueID().equals(saved.getUniqueId("UUID"))) return;
        if (!player.isRiding()) saved.removeTag("RootVehicle");
        if (player.getLeftShoulderEntity().isEmpty()) saved.removeTag("ShoulderEntityLeft");
        if (player.getRightShoulderEntity().isEmpty()) saved.removeTag("ShoulderEntityRight");
    }

    static void notifySlot(EntityPlayerMP p) {
        p.connection.sendPacket(new SPacketHeldItemChange(p.inventory.currentItem));
    }
    static void notifyState(EntityPlayerMP p) {
        notifySlot(p);
        p.connection.sendPacket(new SPacketEntityVelocity(p));
    }
    static boolean clear(WorldServer w, EntityPlayerMP p, double x, double y, double z) {
        AxisAlignedBB box = p.getEntityBoundingBox().offset(x-p.posX, y-feet(p), z-p.posZ);
        return w.getWorldBorder().contains(box) && w.getCollisionBoxes(p,box).isEmpty();
    }
    private static AxisAlignedBB landingBox(Point foot, ZonePlayerMotion movement) {
        // Match EntityPlayer.updateSize for the arriving posture, not the old observer's posture.
        double height = movement.has(ZonePlayerMotion.FALL_FLYING) ? .6f
            : movement.has(ZonePlayerMotion.SHIFT) ? 1.65f : 1.8f;
        double x = foot.x, y = foot.y, z = foot.z, radius = .6f * .5;
        return new AxisAlignedBB(x-radius,y,z-radius,x+radius,y+height,z+radius);
    }
    static boolean landingReady(WorldServer world, Point foot, ZonePlayerMotion movement) {
        AxisAlignedBB scan = landingBox(foot,movement).grow(1.0 + 1.0E-7);
        return ZoneWorld.landingReady(world,scan.minX,scan.minY,scan.minZ,scan.maxX,scan.maxY,scan.maxZ);
    }
    static boolean clear(WorldServer w, EntityPlayerMP p, LegacyAvatar landing) {
        AxisAlignedBB box = landingBox(landing.at,landing.movement);
        return w.getWorldBorder().contains(box)
            && w.getCollisionBoxes(p,landing.inPlace ? box.shrink(ZonePlayerSwitch.CONTACT_EPSILON) : box).isEmpty();
    }
    static void continueMovement(EntityPlayerMP p, double x, double y, double z) {
        double vx=p.motionX, vy=p.motionY, vz=p.motionZ;
        p.move(net.minecraft.entity.MoverType.SELF, x-p.posX, y-feet(p), z-p.posZ);
        teleport(p,p.posX,feet(p),p.posZ,p.rotationYaw,p.rotationPitch);
        p.motionX=vx;
        p.motionY=vy;
        p.motionZ=vz;
        notifyState(p);
    }
    static String effectName(net.minecraft.potion.PotionEffect effect) { return effect.getPotion().getRegistryName().toString(); }
    static boolean sameEffect(net.minecraft.potion.PotionEffect a,net.minecraft.potion.PotionEffect b) {
        return a.getPotion()==b.getPotion();
    }
    static void mergeData(net.minecraft.nbt.NBTTagCompound dest,net.minecraft.nbt.NBTTagCompound source) { dest.merge(source); }
    static String effect(int id) {
        Potion effect = Potion.getPotionById(id);
        return effect == null || effect.getRegistryName() == null ? null : effect.getRegistryName().toString();
    }
    static int effect(String name) {
        Potion effect = Potion.getPotionFromResourceLocation(name);
        return effect == null ? -1 : Potion.getIdFromPotion(effect);
    }
}
