package com.nobodiiiii.nexus;

import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.WorldServer;
import net.minecraft.util.math.AxisAlignedBB;
import java.util.List;

final class LegacyDropAccess {
    private LegacyDropAccess() {}
    static void load(EntityItem item, NBTTagCompound data, java.util.UUID id) {
        item.setUniqueId(id);
        item.readEntityFromNBT(data);
    }
    static boolean using(EntityPlayerMP p) { return p.isHandActive(); }
    static boolean attached(EntityItem e) { return e.isRiding() || e.isBeingRidden(); }
    static ItemStack stack(EntityItem e) { return e.getItem(); }
    static boolean spawn(WorldServer w, EntityItem e) { return w.spawnEntity(e); }
    static boolean delayed(EntityItem e) { return e.cannotPickup(); }
    static int delay(EntityItem e, NBTTagCompound tag) { return tag.getShort("PickupDelay"); }
    static void delay(EntityItem e, int delay) { e.setPickupDelay(delay); }
    @SuppressWarnings("unchecked")
    static List<EntityItem> nearby(WorldServer w, double x, double y, double z, double endX, double endY, double endZ) {
        return w.getEntitiesWithinAABB(EntityItem.class, new AxisAlignedBB(x,y,z,endX,endY,endZ));
    }
    @SuppressWarnings("unchecked")
    static List<EntityItem> touching(WorldServer w, EntityPlayerMP player) {
        return w.getEntitiesWithinAABB(EntityItem.class, player.getEntityBoundingBox().grow(1, .5, 1));
    }
}
