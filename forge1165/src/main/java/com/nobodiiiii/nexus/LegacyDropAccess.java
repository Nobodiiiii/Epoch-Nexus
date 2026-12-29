package com.nobodiiiii.nexus;

import net.minecraft.entity.item.ItemEntity;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.world.server.ServerWorld;
import net.minecraft.util.math.AxisAlignedBB;
import java.util.List;

final class LegacyDropAccess {
    private LegacyDropAccess() {}
    static void load(ItemEntity item, CompoundNBT tag, java.util.UUID id) {
        item.setUUID(id);
        item.readAdditionalSaveData(tag);
    }
    static boolean using(ServerPlayerEntity p) { return p.isUsingItem(); }
    static boolean attached(ItemEntity e) { return e.isPassenger() || e.isVehicle(); }
    static ItemStack stack(ItemEntity e) { return e.getItem(); }
    static boolean spawn(ServerWorld w, ItemEntity e) { return w.addFreshEntity(e); }
    static boolean delayed(ItemEntity e) { return e.hasPickUpDelay(); }
    static int delay(ItemEntity e, CompoundNBT tag) { return tag.getShort("PickupDelay"); }
    static void delay(ItemEntity e, int delay) { e.setPickUpDelay(delay); }
    static List<ItemEntity> nearby(ServerWorld w, double x, double y, double z, double endX, double endY, double endZ) {
        return w.getEntitiesOfClass(ItemEntity.class, new AxisAlignedBB(x,y,z,endX,endY,endZ));
    }
    static List<ItemEntity> touching(ServerWorld w, ServerPlayerEntity player) {
        return w.getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(1, .5, 1));
    }
}
