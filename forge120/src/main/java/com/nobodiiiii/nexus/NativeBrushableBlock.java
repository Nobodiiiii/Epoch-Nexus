package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ArchaeologyPayloads;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Objects;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrushableBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

/** Keeps the one native archaeology result or the still-pending table, plus verified server progress. */
public final class NativeBrushableBlock {
    static final String RUNTIME="NexusBrushRuntime";
    private static final String ITEM="item", LOOT="LootTable", SEED="LootTableSeed", HIT="hit_direction";
    private static final Set<String> ITEM_FIELDS=Set.of("id",ITEM,LOOT,SEED,HIT);
    private static final Set<String> TILE_FIELDS=Set.of("id","x","y","z",ITEM,LOOT,SEED,HIT,RUNTIME);
    private static final Set<String> RUNTIME_FIELDS=Set.of("Count","ResetAt","CooldownEndsAt","Direction");
    private static final Field COUNT=field("brushCount","f_276531_");
    private static final Field RESET=field("brushCountResetsAtTick","f_276679_");
    private static final Field COOLDOWN=field("coolDownEndsAtTick","f_276557_");
    private static final Field DIRECTION=field("hitDirection","f_276638_");

    private NativeBrushableBlock() {}

    static void capture(BlockEntity entity,CompoundTag payload) {
        if (entity.getClass()!=BrushableBlockEntity.class) return;
        BrushableBlockEntity tile=(BrushableBlockEntity)entity;
        if (!tile.getItem().isEmpty() && payload.contains(ITEM,Tag.TAG_COMPOUND)) try {
            payload.put(ITEM,ItemTransfer.original(payload.getCompound(ITEM)));
        } catch (Exception malformed) {
            // Keep the genuine native stack so an incompatible target can park the full tile.
        }
        Progress current=progress(tile);
        if (current!=null) {
            if (current.count()!=0 && tile.getLevel() instanceof ServerLevel) {
                payload.put(RUNTIME,current.encode());
            } else if (current.count()==0 && current.direction()!=null) {
                payload.putInt(HIT,current.direction().get3DDataValue());
            }
        }
    }

    static void verifyMissingPayload(BlockEntity entity) throws IOException {
        BrushableBlockEntity tile=brushable(entity);
        if (dusted(tile)!=0) throw new IOException("Dusted archaeology block has no original payload");
    }

    static void read(BlockEntity entity,CompoundTag payload,ItemTransfer.Destination destination) throws Exception {
        BrushableBlockEntity tile=brushable(entity);
        CompoundTag nativeTag=verifiedContent(payload,destination,true);
        Progress runtime=payload.contains(RUNTIME)?verifiedProgress(tile,payload,destination):null;
        nativeTag.remove(RUNTIME);
        tile.load(nativeTag);
        verifyNative(tile,nativeTag,true);
        if (runtime!=null) restoreProgress(tile,runtime);
    }

    /** Parses only authored placement NBT. Nexus runtime fields belong to an existing placed block. */
    static CompoundTag verifyItem(CompoundTag inner,ItemTransfer.Destination destination) throws Exception {
        CompoundTag projected=verifiedContent(inner,destination,false);
        BrushableBlockEntity tile=new BrushableBlockEntity(BlockPos.ZERO,Blocks.SUSPICIOUS_SAND.defaultBlockState());
        tile.load(projected);
        verifyNative(tile,projected,false);
        return projected;
    }

    private static BrushableBlockEntity brushable(BlockEntity entity) throws IOException {
        if (entity.getClass()!=BrushableBlockEntity.class) throw new IOException("Unexpected archaeology block entity type");
        return (BrushableBlockEntity)entity;
    }

    private static CompoundTag verifiedContent(CompoundTag input,ItemTransfer.Destination destination,boolean placed) throws Exception {
        CompoundTag projected=input.copy();
        if (placed && projected.contains("keepPacked",Tag.TAG_BYTE) && projected.getByte("keepPacked")==0)
            projected.remove("keepPacked");
        if (!(placed?TILE_FIELDS:ITEM_FIELDS).containsAll(projected.getAllKeys())
                || (placed || input.contains("id")) && !ArchaeologyPayloads.BRUSHABLE_BLOCK.equals(input.getString("id")))
            throw new IOException("Unrecognized archaeology block entity payload");
        if (input.contains(HIT) && (!input.contains(HIT,Tag.TAG_INT) || !validDirection(input.getInt(HIT))))
            throw new IOException("Invalid archaeology hit direction");
        if (input.contains(LOOT)) {
            ResourceLocation table=input.contains(LOOT,Tag.TAG_STRING)?ResourceLocation.tryParse(input.getString(LOOT)):null;
            if (table==null || input.contains(ITEM) || input.contains(SEED) && !input.contains(SEED,Tag.TAG_LONG)
                    || !BuiltInLootTables.EMPTY.equals(table) && !destination.registeredLoot().test(table))
                throw new IOException("Unavailable or conflicting archaeology loot table");
            if (projected.contains(SEED) && projected.getLong(SEED)==0L) projected.remove(SEED);
        } else if (input.contains(ITEM)) {
            if (!input.contains(ITEM,Tag.TAG_COMPOUND) || input.contains(SEED))
                throw new IOException("Invalid archaeology result stack");
            CompoundTag item=input.getCompound(ITEM);
            if (!item.equals(ItemStack.EMPTY.save(new CompoundTag()))) {
                if (item.contains("Slot")) throw new IOException("Archaeology result is a single unnumbered stack");
                CompoundTag nativeItem=ItemTransfer.decode(item,destination);
                ItemStack stack=ItemStack.of(nativeItem);
                if (stack.isEmpty() || ItemTransfer.ID.equals(nativeItem.getString("id"))
                        || !ForgeWorldAdapter.itemEnabled(stack,destination.level()))
                    throw new IOException("Archaeology result cannot remain a native item");
                projected.put(ITEM,nativeItem);
            }
        } else if (placed || input.contains(SEED)) throw new IOException("Missing archaeology result or loot table");
        return projected;
    }

    private static void verifyNative(BrushableBlockEntity tile,CompoundTag expected,boolean placed) throws IOException {
        CompoundTag observed=placed?tile.saveWithFullMetadata():tile.saveWithId();
        CompoundTag disk=expected.copy();
        disk.remove(HIT);
        if (!Nexus.preservesNbt(disk,observed)) throw new IOException("Native archaeology load changed its saved content");
        Direction direction=expected.contains(HIT)?Direction.from3DDataValue(expected.getInt(HIT)):null;
        if (tile.getHitDirection()!=direction || direction!=null && !Objects.equals(expected.get(HIT),tile.getUpdateTag().get(HIT)))
            throw new IOException("Native archaeology load changed its hit direction");
        if (expected.contains(LOOT) && (!tile.getItem().isEmpty() || observed.contains(ITEM))
                || expected.contains(ITEM) && !expected.getCompound(ITEM).equals(tile.getItem().save(new CompoundTag())))
            throw new IOException("Native archaeology load changed the current item or pending table");
    }

    private static int dusted(BrushableBlockEntity tile) {
        return tile.getBlockState().getValue(BlockStateProperties.DUSTED);
    }

    private static Progress verifiedProgress(BrushableBlockEntity tile,CompoundTag payload,ItemTransfer.Destination destination)
            throws IOException {
        CompoundTag runtime=payload.getCompound(RUNTIME);
        if (!runtime.getAllKeys().equals(RUNTIME_FIELDS) || !runtime.contains("Count",Tag.TAG_INT)
                || !runtime.contains("ResetAt",Tag.TAG_LONG) || !runtime.contains("CooldownEndsAt",Tag.TAG_LONG)
                || !runtime.contains("Direction",Tag.TAG_INT)
                || !payload.contains(ITEM,Tag.TAG_COMPOUND) || payload.contains(LOOT))
            throw new IOException("Invalid archaeology brush runtime payload");
        int count=runtime.getInt("Count"), direction=runtime.getInt("Direction");
        long reset=runtime.getLong("ResetAt"), cooldown=runtime.getLong("CooldownEndsAt");
        if (count<1 || count>9 || !validDirection(direction) || payload.contains(HIT) && payload.getInt(HIT)!=direction
                || cooldown<10L || reset<40L || cooldown>reset
                || destination.level()!=null && reset-Integer.MAX_VALUE>destination.level().getGameTime()
                || dusted(tile)!=(count<3?1:count<6?2:3))
            throw new IOException("Archaeology brush count, deadlines or dusted state disagree");
        return new Progress(count,reset,cooldown,Direction.from3DDataValue(direction));
    }

    private static boolean validDirection(int ordinal) { return ordinal>=0 && ordinal<6; }

    private static void restoreProgress(BrushableBlockEntity tile,Progress expected) throws IOException {
        if (!hasRuntimeFields()) throw new IOException("Native archaeology brush fields are unavailable");
        try {
            COUNT.setInt(tile,expected.count());
            RESET.setLong(tile,expected.resetAt());
            COOLDOWN.setLong(tile,expected.cooldownEndsAt());
            DIRECTION.set(tile,expected.direction());
        } catch (IllegalAccessException inaccessible) {
            throw new IOException("Cannot set native archaeology brush progress",inaccessible);
        }
        if (!expected.equals(progress(tile))) throw new IOException("Native archaeology brush progress did not roundtrip");
    }

    /** Begin a native brush or decay call. The instrumentation never changes vanilla's decisions. */
    public static Progress beforeRuntimeMutation(BrushableBlockEntity tile) {
        return tile.getLevel() instanceof ServerLevel?progress(tile):null;
    }

    /** Count and deadlines can change while DUSTED stays constant, and the last decay clears them. */
    public static void afterRuntimeMutation(BrushableBlockEntity tile,Progress before) {
        if (before!=null && !tile.isRemoved() && tile.getLevel() instanceof ServerLevel level
                && !Objects.equals(before,progress(tile))) level.blockEntityChanged(tile.getBlockPos());
    }

    public record Progress(int count,long resetAt,long cooldownEndsAt,Direction direction) {
        CompoundTag encode() {
            CompoundTag tag=new CompoundTag();
            tag.putInt("Count",count);
            tag.putLong("ResetAt",resetAt);
            tag.putLong("CooldownEndsAt",cooldownEndsAt);
            if (direction!=null) tag.putInt("Direction",direction.get3DDataValue());
            return tag;
        }
    }

    private static Progress progress(BrushableBlockEntity tile) {
        if (!hasRuntimeFields()) return null;
        try {
            return new Progress(COUNT.getInt(tile),RESET.getLong(tile),COOLDOWN.getLong(tile),tile.getHitDirection());
        } catch (IllegalAccessException inaccessible) {
            return null;
        }
    }

    private static boolean hasRuntimeFields() {
        return COUNT!=null && RESET!=null && COOLDOWN!=null && DIRECTION!=null;
    }

    private static Field field(String mapped,String srg) {
        for (String name:new String[]{mapped,srg}) try {
            Field field=BrushableBlockEntity.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException unavailable) { }
        return null;
    }
}
