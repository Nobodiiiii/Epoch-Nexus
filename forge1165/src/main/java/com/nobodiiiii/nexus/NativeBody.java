package com.nobodiiiii.nexus;

import net.minecraft.nbt.CompoundNBT;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.world.World;

abstract class NativeBody extends Entity {
    NativeBody(World level) { super(EntityType.AREA_EFFECT_CLOUD,level); }
    @Override protected void defineSynchedData() {}
    @Override protected void readAdditionalSaveData(CompoundNBT tag) {}
    @Override protected void addAdditionalSaveData(CompoundNBT tag) {}
    @Override public net.minecraft.network.IPacket<?> getAddEntityPacket() {
        throw new IllegalStateException("Untracked actor reference");
    }
}
