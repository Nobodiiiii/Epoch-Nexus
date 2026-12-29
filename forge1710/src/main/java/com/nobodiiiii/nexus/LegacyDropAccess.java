package com.nobodiiiii.nexus;

import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.WorldServer;
import net.minecraft.util.AxisAlignedBB;
import java.util.List;

final class LegacyDropAccess {
    private LegacyDropAccess() {}
    static void load(EntityItem item, NBTTagCompound data, java.util.UUID id) {
        // 1.7 exposes the UUID only through the base entity's native save format.
        data.setLong("UUIDMost", id.getMostSignificantBits());
        data.setLong("UUIDLeast", id.getLeastSignificantBits());
        item.readFromNBT(data);
    }
    static boolean using(EntityPlayerMP p) { return p.isUsingItem(); }
    static boolean attached(EntityItem e) { return e.isRiding() || e.riddenByEntity != null; }
    static ItemStack stack(EntityItem e) { return e.getEntityItem(); }
    static boolean spawn(WorldServer w, EntityItem e) { return w.spawnEntityInWorld(e); }
    static boolean delayed(EntityItem e) { return e.delayBeforeCanPickup > 0; }
    static int delay(EntityItem e, NBTTagCompound tag) { return e.delayBeforeCanPickup; }
    static void delay(EntityItem e, int delay) { e.delayBeforeCanPickup = delay; }
    @SuppressWarnings("unchecked")
    static List<EntityItem> nearby(WorldServer w, double x, double y, double z, double endX, double endY, double endZ) {
        return w.getEntitiesWithinAABB(EntityItem.class, AxisAlignedBB.getBoundingBox(x,y,z,endX,endY,endZ));
    }
    @SuppressWarnings("unchecked")
    static List<EntityItem> touching(WorldServer w, EntityPlayerMP player) {
        return w.getEntitiesWithinAABB(EntityItem.class, player.boundingBox.expand(1, .5, 1));
    }
}
