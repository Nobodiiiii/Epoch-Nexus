package com.nobodiiiii.nexus;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.PAYLOADS;
import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;
import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.fitsString;

public final class ChestItemsTest {
    private static final BlockPos POS = new BlockPos(0, 64, 0);
    private static final int RECOVERY_SLOT = 2;
    private static final int STICK_SLOT = 5;
    private static final int UNAVAILABLE_SLOT = 8;
    private static final int MOVED_SLOT = 11;
    private static final String RECOVERY = "minecraft:recovery_compass";
    private static final String UNAVAILABLE = "minecraft:nexus_unavailable_fixture";
    private static final ResourceLocation REGISTERED_LOOT = new ResourceLocation(ModIdentity.ID, "fixtures/device_loot");

    public static void main(String[] args) throws Exception {
        RegistryAudit.bootstrap();
        UnknownNbtPlatform.registerUnavailableItem();
        verifyGenericContainer();
        for (BlockState state : new BlockState[] {Blocks.CHEST.defaultBlockState(), Blocks.TRAPPED_CHEST.defaultBlockState()})
            verifyChest(state);
        verifyDevice(Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.ENABLED, false), "minecraft:hopper", 5);
        verifyDevice(Blocks.DISPENSER.defaultBlockState().setValue(DispenserBlock.TRIGGERED, true), "minecraft:dispenser", 9);
        verifyDevice(Blocks.DROPPER.defaultBlockState().setValue(DispenserBlock.TRIGGERED, true), "minecraft:dropper", 9);
        verifyDevice(Blocks.BARREL.defaultBlockState().setValue(BarrelBlock.OPEN, true), "minecraft:barrel", 27);
        System.out.println("PASS " + Nexus.VERSION + " native container items, timers, loot and live slot edits");
    }

    /** An independently implemented tile with vanilla-format Items and a small native capacity. */
    private static final class Bag extends net.minecraft.world.level.block.entity.BlockEntity {
        final net.minecraft.core.NonNullList<ItemStack> items=
            net.minecraft.core.NonNullList.withSize(4,ItemStack.EMPTY);
        int marker;
        Bag(){super(net.minecraft.world.level.block.entity.BlockEntityType.SIGN,POS,Blocks.OAK_SIGN.defaultBlockState());}
        @Override public void load(CompoundTag tag){
            super.load(tag);
            net.minecraft.world.ContainerHelper.loadAllItems(tag,items);
            marker=tag.getInt("Marker");
        }
        @Override protected void saveAdditional(CompoundTag tag){
            super.saveAdditional(tag);
            net.minecraft.world.ContainerHelper.saveAllItems(tag,items);
            tag.putInt("Marker",marker);
        }
    }

    private static void verifyGenericContainer() throws Exception {
        Bag tile=new Bag();
        CompoundTag source=tile.saveWithFullMetadata();
        source.putInt("Marker",17);
        ListTag inventory=new ListTag();
        CompoundTag part=item(UNAVAILABLE,1,4);
        part.putInt("NexusItemLimit",16);
        inventory.add(part);
        source.put("Items",inventory);
        TerrainTransfer.readPayload(tile,source,id->false,null);
        check(tile.items.get(1).getItem()==Nexus.UNAVAILABLE_ITEM.get() && tile.items.get(1).getMaxStackSize()==16
                && tile.marker==17,"Generic tile lost its item, stack limit or root marker");
        ItemStack split=tile.items.get(1).split(2);
        tile.items.set(2,split);
        ListTag restored=TerrainTransfer.capturePayload(tile).getList("Items",10);
        check(restored.size()==2 && restored.getCompound(1).getString("id").equals(UNAVAILABLE)
                && restored.getCompound(1).getByte("Slot")==2 && restored.getCompound(1).getByte("Count")==2
                && restored.getCompound(0).getInt("NexusItemLimit")==16 && restored.getCompound(1).getInt("NexusItemLimit")==16,
                "Generic tile restored the old slot or count");
        tile.items.set(3,new ItemStack(Items.EGG,3));
        check(TerrainTransfer.capturePayload(tile).getList("Items",10).getCompound(2).getInt("NexusItemLimit")==16,
                "Native item limit was missing from a container capture");
        inventory.clear();inventory.add(item(UNAVAILABLE,8,1));source.put("Items",inventory);
        try {
            TerrainTransfer.readPayload(tile,source,id->false,null);
            throw new AssertionError("Generic native tile silently truncated an out-of-range slot");
        } catch(IOException expected) { }
        System.out.println("PASS "+Nexus.VERSION+" generic Items tile readback, split, move and native capacity guard");
    }

    private static void verifyChest(BlockState state) throws Exception {
        CompoundTag recovery = item(RECOVERY, RECOVERY_SLOT, 3);
        CompoundTag unavailable = TagParser.parseTag(PAYLOADS[2])
                .getList("Items", Tag.TAG_COMPOUND).getCompound(0);
        unavailable.putString("id", UNAVAILABLE);
        unavailable.putByte("Slot", (byte) UNAVAILABLE_SLOT);
        unavailable.putByte("Count", (byte) 4);
        check(!fitsString(unavailable.toString()), "Expected an oversized payload");
        CompoundTag source = fresh(state).saveWithFullMetadata();
        source.putString("Lock", "Vault");
        ListTag items = new ListTag();
        items.add(unavailable);
        items.add(historicEnvelope(recovery));
        items.add(item("minecraft:stick", STICK_SLOT, 6));
        source.put("Items", items);

        ChestBlockEntity chest = fresh(state);
        readPayload(chest, source);
        check(chest.getItem(STICK_SLOT).getItem() == Items.STICK && chest.getItem(STICK_SLOT).getCount() == 6,
                "Normal stack was not usable alongside the unavailable stack");
        boolean supportsRecovery = Nexus.VERSION.equals("1.20.1");
        check((chest.getItem(RECOVERY_SLOT).getItem() != Nexus.UNAVAILABLE_ITEM.get()) == supportsRecovery,
                "Historical string envelope restored to the wrong native item");

        CompoundTag persisted = binary(chest.saveWithFullMetadata());
        CompoundTag persistedLong = at(persisted, UNAVAILABLE_SLOT).getCompound("tag");
        check(persistedLong.contains(ItemTransfer.PAYLOAD_PARTS, Tag.TAG_LIST)
                && !persistedLong.contains(ItemTransfer.PAYLOAD), "Native save did not retain long item parts");
        chest = fresh(state);
        chest.load(persisted);
        CompoundTag canonical = TerrainTransfer.capturePayload(chest);
        check(recovery.equals(at(canonical, RECOVERY_SLOT)), "Recovery compass payload did not round-trip");
        check(unavailable.equals(at(canonical, UNAVAILABLE_SLOT)), "Oversized Unicode payload did not round-trip");
        check("Vault".equals(canonical.getString("Lock")), "Chest lock was lost");

        chest.setItem(MOVED_SLOT, chest.removeItem(UNAVAILABLE_SLOT, 2));
        chest.setItem(UNAVAILABLE_SLOT, new ItemStack(Items.STICK));
        CompoundTag moved = TerrainTransfer.capturePayload(chest);
        CompoundTag expectedMoved = unavailable.copy();
        expectedMoved.putByte("Slot", (byte) MOVED_SLOT);
        expectedMoved.putByte("Count", (byte) 2);
        check(expectedMoved.equals(at(moved, MOVED_SLOT)), "Archived slot or count overrode the live item");
        check(item("minecraft:stick", UNAVAILABLE_SLOT, 1).equals(at(moved, UNAVAILABLE_SLOT)),
                "Displaced item came back in the overwritten slot");
        chest = fresh(state);
        readPayload(chest, moved);
        check(moved.equals(TerrainTransfer.capturePayload(chest)), "Reprojection duplicated or changed an edited item");
        chest.removeItemNoUpdate(MOVED_SLOT);
        CompoundTag deleted = TerrainTransfer.capturePayload(chest);
        chest = fresh(state);
        readPayload(chest, deleted);
        CompoundTag reloaded = TerrainTransfer.capturePayload(chest);
        check(at(reloaded, MOVED_SLOT) == null && deleted.equals(reloaded),
                "Reprojection resurrected a deleted item");

        CompoundTag malformed = deleted.copy();
        malformed.putString("Items", "invalid list");
        expectRejected(state, malformed);
        CompoundTag duplicate = deleted.copy();
        ListTag duplicateItems = duplicate.getList("Items", Tag.TAG_COMPOUND);
        duplicateItems.add(duplicateItems.getCompound(0).copy());
        expectRejected(state, duplicate);
        CompoundTag opaque = deleted.copy();
        opaque.putString("UnrecognizedTileField", "preserve entire tile");
        expectRejected(state, opaque);
        verifyPendingLoot(state, deleted);
    }

    private static void verifyDevice(BlockState state, String id, int capacity) throws Exception {
        int last = capacity - 1;
        int movedSlot = 2;
        BaseContainerBlockEntity tile = freshInventory(state);
        Container items = tile;
        CompoundTag source = tile.saveWithFullMetadata();
        check(items.getContainerSize() == capacity && source.getString("id").equals(id), "Wrong native device type or capacity for " + id);
        source.putString("Lock", "Vault");
        source.putString("CustomName", "{\"text\":\"Device Vault\"}");
        if (tile instanceof HopperBlockEntity) source.putInt("TransferCooldown", 17);
        CompoundTag unavailable = item(UNAVAILABLE, last, 4);
        unavailable.put("tag", TagParser.parseTag("{preserve:{counter:65L}}"));
        ListTag contents = new ListTag();
        contents.add(unavailable);
        contents.add(historicEnvelope(item(RECOVERY, 1, 1)));
        contents.add(item("minecraft:stick", 0, 6));
        source.put("Items", contents);

        readPayload(tile, source);
        boolean supportsRecovery = Nexus.VERSION.equals("1.20.1");
        check(items.getItem(last).getItem() == Nexus.UNAVAILABLE_ITEM.get()
                && (items.getItem(1).getItem() != Nexus.UNAVAILABLE_ITEM.get()) == supportsRecovery
                && !items.getItem(1).isEmpty() && items.getItem(0).getItem() == Items.STICK && items.getItem(0).getCount() == 6,
                "Live and unavailable stacks did not coexist in " + id);
        check(tile.getCustomName().getString().equals("Device Vault") && tile.getBlockState() == state,
                "Native device block state or custom name did not load for " + id);
        if (tile instanceof HopperBlockEntity hopper) {
            check(hopper.isOnCustomCooldown(), "Hopper did not consume the restored cooldown");
            hopper.setCooldown(3);
        }
        items.setItem(movedSlot, items.removeItem(last, 2));
        items.setItem(last, new ItemStack(Items.STICK));
        CompoundTag edited = TerrainTransfer.capturePayload(tile);
        CompoundTag moved = unavailable.copy();
        moved.putByte("Slot", (byte) movedSlot);
        moved.putByte("Count", (byte) 2);
        check(moved.equals(at(edited, movedSlot)) && item("minecraft:stick", last, 1).equals(at(edited, last))
                && item(RECOVERY, 1, 1).equals(at(edited, 1)), "Edited slots recovered a stale identity or count in " + id);
        check(edited.getString("id").equals(id) && edited.getString("Lock").equals("Vault"), "Device fields were lost for " + id);
        if (tile instanceof HopperBlockEntity) check(edited.getInt("TransferCooldown") == 3, "Hopper cooldown edit was lost");
        tile = freshInventory(state);
        readPayload(tile, edited);
        check(edited.equals(TerrainTransfer.capturePayload(tile)), "Native reload changed the edited container " + id);
        tile.removeItemNoUpdate(movedSlot);
        CompoundTag deleted = TerrainTransfer.capturePayload(tile);
        tile = freshInventory(state);
        readPayload(tile, deleted);
        check(tile.getItem(movedSlot).isEmpty() && deleted.equals(TerrainTransfer.capturePayload(tile)),
                "Deleted unavailable stack returned in " + id);

        CompoundTag outside = deleted.copy();
        outside.getList("Items", Tag.TAG_COMPOUND).add(item(UNAVAILABLE, capacity, 1));
        expectRejected(state, outside);
        CompoundTag wrongId = deleted.copy();
        wrongId.putString("id", id.equals("minecraft:dispenser") ? "minecraft:dropper" : "minecraft:dispenser");
        expectRejected(state, wrongId);
        verifyPendingLoot(state, deleted);
    }

    private static void verifyPendingLoot(BlockState state, CompoundTag withItems) throws Exception {
        CompoundTag loot = withItems.copy();
        loot.putString("LootTable", REGISTERED_LOOT.toString());
        loot.putLong("LootTableSeed", 12345678901234L);
        expectRejected(state, loot);
        loot.remove("Items");
        BaseContainerBlockEntity tile = freshInventory(state);
        readPayload(tile, loot);
        check(loot.equals(TerrainTransfer.capturePayload(tile)), "Registered loot table or seed changed");

        CompoundTag absent = loot.copy();
        absent.putString("LootTable", "minecraft:chests/simple_dungeon");
        try {
            readPayload(tile, absent);
            throw new AssertionError("Unregistered loot table was accepted");
        } catch (IOException expected) {
            check(loot.equals(TerrainTransfer.capturePayload(tile)), "Unregistered loot changed native state before rejection");
        }
        CompoundTag invalid = loot.copy();
        invalid.putString("LootTable", "minecraft:Bad ID");
        expectRejected(state, invalid);

        CompoundTag empty = loot.copy();
        empty.putString("LootTable", "minecraft:empty");
        tile = freshInventory(state);
        readPayload(tile, empty);
        check(empty.equals(TerrainTransfer.capturePayload(tile)), "Intentional empty loot table or seed changed");
    }

    private static void readPayload(BaseContainerBlockEntity tile, CompoundTag data) throws Exception {
        TerrainTransfer.readPayload(tile, data, REGISTERED_LOOT::equals, null);
    }

    private static void expectRejected(BlockState state, CompoundTag tag) throws Exception {
        try {
            readPayload(freshInventory(state), tag);
        } catch (IllegalArgumentException | IOException expected) {
            return;
        }
        throw new AssertionError("Incompatible container payload was applied");
    }

    private static ChestBlockEntity fresh(BlockState state) {
        return (ChestBlockEntity) freshInventory(state);
    }

    private static BaseContainerBlockEntity freshInventory(BlockState state) {
        return (BaseContainerBlockEntity) ((EntityBlock) state.getBlock()).newBlockEntity(POS, state);
    }

    private static CompoundTag at(CompoundTag chest, int slot) {
        for (Tag tag : chest.getList("Items", Tag.TAG_COMPOUND)) {
            CompoundTag item = (CompoundTag) tag;
            if (item.getByte("Slot") == slot) return item;
        }
        return null;
    }

    private static CompoundTag item(String id, int slot, int count) {
        CompoundTag item = new CompoundTag();
        item.putString("id", id);
        item.putByte("Slot", (byte) slot);
        item.putByte("Count", (byte) count);
        return item;
    }

    private static CompoundTag historicEnvelope(CompoundTag item) {
        CompoundTag payload = item.copy();
        payload.remove("Count");
        payload.remove("Slot");
        CompoundTag metadata = new CompoundTag();
        metadata.putInt("NexusItemFormat", 1);
        metadata.putString(ItemTransfer.PAYLOAD, payload.toString());
        metadata.putString("NexusOriginalId", item.getString("id"));
        CompoundTag envelope = item(ItemTransfer.ID, item.getByte("Slot"), item.getByte("Count"));
        envelope.put("tag", metadata);
        return envelope;
    }

    private static CompoundTag binary(CompoundTag tag) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.write(tag, new DataOutputStream(bytes));
        return NbtIo.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
    }

}
