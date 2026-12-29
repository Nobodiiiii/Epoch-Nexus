package com.nobodiiiii.nexus;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;

abstract class NativeBody extends Entity {
    NativeBody(Level level) { super(EntityType.MARKER,level); }
    @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder data) {}
    @Override protected void readAdditionalSaveData(CompoundTag tag) {}
    @Override protected void addAdditionalSaveData(CompoundTag tag) {}
}
