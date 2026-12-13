package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.DroppedItemPayload;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;

/** Checks the fields used by the actual target drop before the actor may join the world. */
final class NativeDroppedItem {
    private NativeDroppedItem() {}

    static void verify(WorldObjects.Actor actor, Entity entity, CompoundTag expected, CompoundTag saved) throws IOException {
        if (Nexus.VERSION.equals(actor.version) || !DroppedItemPayload.ID.equals(WorldObjects.canonicalType(actor.type, actor.version))) return;
        if (!(entity instanceof ItemEntity item) || entity.getClass() != ItemEntity.class || entity.getType() != EntityType.ITEM)
            throw new IOException("Dropped stack did not load as the stock native item entity");
        for (String key : List.of("Health", "Age", "PickupDelay")) {
            if (!expected.contains(key, Tag.TAG_SHORT) || !expected.get(key).equals(saved.get(key)))
                throw new IOException("Native dropped stack changed " + key);
        }
        if (item.getAge() != expected.getShort("Age") || (expected.contains("Lifespan")
                && (!expected.contains("Lifespan", Tag.TAG_INT) || item.lifespan != expected.getInt("Lifespan")
                || !expected.get("Lifespan").equals(saved.get("Lifespan")))))
            throw new IOException("Native dropped stack changed its expiry cursor");
        for (String key : List.of("Owner", "Thrower")) {
            if ((expected.contains(key) && !expected.hasUUID(key)) || !Objects.equals(expected.get(key), saved.get(key)))
                throw new IOException("Native dropped stack changed " + key);
        }
        CompoundTag stack = item.getItem().save(new CompoundTag());
        CompoundTag pending = expected.getCompound("Item");
        if (!expected.contains("Item", Tag.TAG_COMPOUND) || item.getItem().isEmpty()
                || !pending.contains("Count", Tag.TAG_BYTE) || pending.getByte("Count") != item.getItem().getCount()
                || !pending.getString("id").equals(stack.getString("id"))
                || !Nexus.preservesNbt(pending, stack) || !stack.equals(saved.get("Item")))
            throw new IOException("Native dropped entity changed its exact stack");
    }
}
