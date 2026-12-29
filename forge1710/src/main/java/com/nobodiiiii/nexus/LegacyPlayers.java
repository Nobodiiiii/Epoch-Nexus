package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.PlayerCompatibility;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.potion.PotionEffect;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldSettings.GameType;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.network.play.server.S09PacketHeldItemChange;
import net.minecraft.network.play.server.S12PacketEntityVelocity;

final class LegacyPlayers {
    private LegacyPlayers() {}

    static int mode(EntityPlayerMP p) { return p.theItemInWorldManager.getGameType().getID(); }
    static void mode(EntityPlayerMP p, int value) { p.setGameType(GameType.getByID(value == 3 ? 1 : value)); }
    static double feet(EntityPlayer p) { return p.boundingBox.minY; }
    static boolean fallFlying(EntityPlayer p) { return false; }
    static void fallFlying(EntityPlayerMP p, boolean value) {}
    static boolean using(EntityPlayer p) { return p.isUsingItem(); }
    static void clearUse(EntityPlayer p) { p.clearItemInUse(); }
    static void endUse(EntityPlayerMP p) { if (p.isUsingItem()) p.stopUsingItem(); }
    static void stop(EntityPlayerMP p) { endUse(p); if (p.isRiding()) p.mountEntity(null); }
    static void teleport(EntityPlayerMP p, double x, double y, double z, float yaw, float pitch) {
        p.playerNetServerHandler.setPlayerLocation(x, y, z, yaw, pitch);
    }
    static void track(WorldServer world, EntityPlayerMP p) {
        world.getPlayerManager().updatePlayerPertinentChunks(p);
    }
    static void retireDetachedEntities(net.minecraft.server.MinecraftServer server,EntityPlayerMP player) {
        if (!LegacyBindings.playerName(player).equals(server.getServerOwner()) || player.isRiding()) return;
        NBTTagCompound saved = server.getConfigurationManager().getHostPlayerData();
        if (saved == null) saved = LegacyBindings.overworld(server).getWorldInfo().getPlayerNBTTagCompound();
        if (saved != null && saved.hasKey("UUIDMost",4) && saved.hasKey("UUIDLeast",4)
                && saved.getLong("UUIDMost") == player.getUniqueID().getMostSignificantBits()
                && saved.getLong("UUIDLeast") == player.getUniqueID().getLeastSignificantBits())
            saved.removeTag(LegacyBindings.VEHICLE);
    }
    static void notifySlot(EntityPlayerMP p) {
        p.playerNetServerHandler.sendPacket(new S09PacketHeldItemChange(p.inventory.currentItem));
    }
    static void notifyState(EntityPlayerMP p) {
        notifySlot(p);
        p.playerNetServerHandler.sendPacket(new S12PacketEntityVelocity(p));
    }
    static boolean clear(WorldServer w, EntityPlayerMP p, double x, double y, double z) {
        return w.getCollidingBoundingBoxes(p, AxisAlignedBB.getBoundingBox(x - .29, y + .01, z - .29, x + .29, y + 1.79, z + .29)).isEmpty();
    }
    private static AxisAlignedBB landingBox(Point foot) {
        // EntityPlayer keeps its standing box while sneaking in 1.7.
        double r = .6f * .5;
        return AxisAlignedBB.getBoundingBox(foot.x-r,foot.y,foot.z-r,foot.x+r,foot.y+1.8f,foot.z+r);
    }
    static boolean landingReady(WorldServer w,Point foot,ZonePlayerMotion movement) {
        double pad=1.0+1.0E-7;
        AxisAlignedBB scan=landingBox(foot).expand(pad,pad,pad);
        return ZoneWorld.landingReady(w,scan.minX,scan.minY,scan.minZ,scan.maxX,scan.maxY,scan.maxZ);
    }
    static boolean clear(WorldServer w, EntityPlayerMP p, LegacyAvatar landing) {
        AxisAlignedBB box = landingBox(landing.at);
        double e = ZonePlayerSwitch.CONTACT_EPSILON;
        return w.getCollidingBoundingBoxes(p,landing.inPlace ? box.contract(e,e,e) : box).isEmpty();
    }
    static void continueMovement(EntityPlayerMP p, double x, double y, double z) {
        double vx = p.motionX, vy = p.motionY, vz = p.motionZ;
        p.moveEntity(x - p.posX, y - feet(p), z - p.posZ);
        teleport(p, p.posX, feet(p), p.posZ, p.rotationYaw, p.rotationPitch);
        p.motionX = vx;
        p.motionY = vy;
        p.motionZ = vz;
        notifyState(p);
    }
    static String effectName(PotionEffect potion) { return effect(potion.getPotionID()); }
    static boolean sameEffect(PotionEffect a,PotionEffect b) { return a.getPotionID()==b.getPotionID(); }
    static void mergeData(NBTTagCompound dest,NBTTagCompound source) {
        for (String key:LegacyBlocks.keys(source)) {
            if (source.hasKey(key,10) && dest.hasKey(key,10)) mergeData(dest.getCompoundTag(key),source.getCompoundTag(key));
            else dest.setTag(key,source.getTag(key).copy());
        }
    }
    static String effect(int id) {
        return id > 0 && id < PlayerCompatibility.LEGACY_EFFECTS.length ? "minecraft:" + PlayerCompatibility.LEGACY_EFFECTS[id] : null;
    }
    static int effect(String name) {
        for (int i = 1; i < PlayerCompatibility.LEGACY_EFFECTS.length; i++) if (name.equals(effect(i))) return i;
        return -1;
    }
}
