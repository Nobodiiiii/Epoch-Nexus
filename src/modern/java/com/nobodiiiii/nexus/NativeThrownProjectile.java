package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ActorNbt;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ThrowableItemProjectile;
import net.minecraft.world.entity.projectile.ThrownEnderpearl;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Native item, owner and collision state shared by the admitted stock throwables. */
public final class NativeThrownProjectile {
    private NativeThrownProjectile() {}

    static boolean applies(WorldObjects.Actor actor) {
        String type = WorldObjects.canonicalType(actor.type, actor.version);
        return NativeSnowball.ID.equals(type) || NativeExperienceBottle.ID.equals(type) || NativeEgg.ID.equals(type)
                || NativeEnderPearl.ID.equals(type);
    }

    private static boolean stock(Entity entity) {
        return NativeSnowball.stock(entity) || NativeExperienceBottle.stock(entity) || NativeEgg.stock(entity) || NativeEnderPearl.stock(entity);
    }

    private static Item defaultItem(ThrowableItemProjectile projectile) {
        if (NativeSnowball.stock(projectile)) return Items.SNOWBALL;
        if (NativeEgg.stock(projectile)) return Items.EGG;
        if (NativeEnderPearl.stock(projectile)) return Items.ENDER_PEARL;
        return Items.EXPERIENCE_BOTTLE;
    }

    static void capture(WorldObjects.Actor actor, Entity entity, CompoundTag nativeTag) {
        if (!stock(entity)) return;
        CompoundTag state = new CompoundTag();
        state.putBoolean("OwnerKnown", true);
        if (nativeTag.hasUUID("Owner")) state.putString("Owner", nativeTag.getUUID("Owner").toString());
        state.putBoolean("LeftOwner", nativeTag.getBoolean("LeftOwner"));
        state.putBoolean("HasBeenShot", nativeTag.getBoolean("HasBeenShot"));
        if (NativeEnderPearl.stock(entity)) {
            NativeEnderPearl.capturePortal((ThrownEnderpearl) entity, state);
            NativeEnderPearl.captureOwnerKind((ThrownEnderpearl) entity, state);
        }
        actor.throwableState = state.toString();
        if (!nativeTag.contains("Item", Tag.TAG_COMPOUND)) return;
        try {
            CompoundTag render = nativeTag.getCompound("Item");
            requireRenderStack(render);
            actor.item = ItemTransfer.original(render).toString();
        } catch (Exception unavailable) {
            // The original native actor still carries its complete render payload.
        }
    }

    static void prepare(ServerLevel level, WorldObjects.Actor actor, ActorNbt view, CompoundTag target) throws Exception {
        if (view.throwableState == null) throw new IOException("Missing verified throwable flight state");
        if (view.item != null && !Nexus.VERSION.equals(actor.version)) {
            CompoundTag portable = TagParser.parseTag(view.item);
            requireRenderStack(portable);
            target.put("Item", ItemTransfer.decode(portable, ItemTransfer.destination(level)));
        }
        if (target.contains("Item")) {
            if (!target.contains("Item", Tag.TAG_COMPOUND)) throw new IOException("Invalid native throwable render item");
            requireRenderStack(target.getCompound("Item"));
        }
    }

    static void verifyAndBind(ActorNbt view, Entity entity, CompoundTag expected, CompoundTag observed) throws Exception {
        if (!stock(entity)) throw new IOException("Expected an exact native throwable");
        ThrowableItemProjectile projectile = (ThrowableItemProjectile) entity;
        CompoundTag state = TagParser.parseTag(view.throwableState);
        UUID owner = ownerId(state);
        if (!flag(state, "OwnerKnown") || !Objects.equals(owner, nativeOwner(expected))
                || !Objects.equals(owner, nativeOwner(observed))
                || flag(state, "LeftOwner") != nativeLeftOwner(expected)
                || flag(state, "LeftOwner") != nativeLeftOwner(observed)
                || flag(state, "HasBeenShot") != flag(expected, "HasBeenShot")
                || flag(state, "HasBeenShot") != flag(observed, "HasBeenShot"))
            throw new IOException("Native throwable changed its owner or collision state");

        ItemStack item = projectile.getItem();
        if (item.getCount() != 1 || !NativeStates.itemEnabled(item, projectile.getCommandSenderWorld()))
            throw new IOException("Native throwable cannot render its item");
        CompoundTag seen = item.save(new CompoundTag());
        requireRenderStack(seen);
        if (expected.contains("Item")) {
            CompoundTag intended = expected.getCompound("Item");
            if (!ItemTransfer.original(intended).equals(ItemTransfer.original(seen)))
                throw new IOException("Native throwable changed its exact render item");
            // An explicit untagged stock item renders identically to the omitted vanilla default.
            expected.remove("Item");
        } else if (item.getItem() != defaultItem(projectile) || item.hasTag() || observed.contains("Item"))
            throw new IOException("Native throwable changed its implicit default render item");
        if (NativeEnderPearl.stock(projectile)) {
            NativeEnderPearl.restorePortal((ThrownEnderpearl) projectile, state);
        }
    }

    private static void requireRenderStack(CompoundTag item) throws IOException {
        if (!item.contains("id", Tag.TAG_STRING) || ItemTransfer.ID.equals(item.getString("id")) || item.contains("Slot")
                || !item.contains("Count", Tag.TAG_BYTE) || item.getByte("Count") != 1
                || item.contains("tag") && !item.contains("tag", Tag.TAG_COMPOUND))
            throw new IOException("Unavailable or malformed throwable render stack");
    }

    private static UUID ownerId(CompoundTag state) throws IOException {
        if (!state.contains("Owner")) return null;
        String value = state.getString("Owner");
        try {
            UUID owner = UUID.fromString(value);
            if (owner.toString().equals(value)) return owner;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid portable throwable owner", invalid);
        }
        throw new IOException("Invalid portable throwable owner");
    }

    private static UUID nativeOwner(CompoundTag tag) throws IOException {
        if (!tag.contains("Owner")) return null;
        if (!tag.hasUUID("Owner")) throw new IOException("Invalid native throwable owner");
        return tag.getUUID("Owner");
    }

    private static boolean nativeLeftOwner(CompoundTag tag) throws IOException {
        return tag.contains("LeftOwner") && flag(tag, "LeftOwner");
    }

    private static boolean flag(CompoundTag tag, String key) throws IOException {
        if (!tag.contains(key, Tag.TAG_BYTE) || tag.getByte(key) < 0 || tag.getByte(key) > 1)
            throw new IOException("Invalid native throwable flag " + key);
        return tag.getBoolean(key);
    }

}
