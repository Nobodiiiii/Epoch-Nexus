package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIdentityFixture;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraftforge.registries.ForgeRegistries;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;

public final class ItemIdentityTest {
    public static void main(String[] args) throws Exception {
        RegistryAudit.bootstrap();
        UnknownNbtPlatform.registerUnavailableItem();
        ProjectileFixturePlatform.registerEntityDependencies();
        NativeProjectileTest.seedEvents();
        ServerLevel level = NativeProjectileTest.allocate(ServerLevel.class);
        ProjectileFixturePlatform.initLevel(level);
        singleBlockInventory(level);
        ItemIconsTest.verify();
        var drops = new ModernDrops(level, java.nio.file.Path.of("."), java.util.UUID.randomUUID(), 1, false,
            Nexus.VERSION.equals("1.20.1") ? "1.18.2" : "1.20.1");
        ModernHotbar bar = new ModernHotbar();
        var preview = bar.decode("[{Slot:5b,id:\"minecraft:cherry_planks\",Count:11b}]");
        ItemStack displayed = preview.get(5);
        check(preview.size() == 9 && displayed.getCount() == 11 && preview.get(0).isEmpty(),
            "Remote hotbar must keep empty slots and the current quantity");
        check(Nexus.VERSION.equals("1.20.1") ? "minecraft:cherry_planks".equals(String.valueOf(ForgeRegistries.ITEMS.getKey(displayed.getItem())))
            : displayed.is(Nexus.UNAVAILABLE_ITEM.get()), "Native hotbar chose the wrong item");
        check(ItemStack.matches(displayed, bar.decode(bar.encode(preview)).get(5)), "Hotbar round trip");
        System.out.println("PASS " + Nexus.VERSION + " native hotbar icon and count in slot 5");
        ItemIdentityFixture.verify(Nexus.VERSION, new ItemIdentityFixture.NativeAccess() {
            public String inventoryAndDrop(String portableStack, boolean unavailable) throws Exception {
                CompoundTag portable = TagParser.parseTag(portableStack);
                ListTag inventory = new ListTag();
                inventory.add(portable);
                CompoundTag decoded = ItemTransfer.decodeList(inventory).getCompound(0);
                ItemStack stack = ItemStack.of(decoded);
                check(!stack.isEmpty() && (stack.getItem() == Nexus.UNAVAILABLE_ITEM.get()) == unavailable
                        && decoded.getByte("Slot") == portable.getByte("Slot"),
                        "Item projected to the wrong native inventory representation: " + portableStack);
                ItemEntity drop = new ItemEntity(EntityType.ITEM, level);
                drop.setPos(0, 64, 0);
                drop.setItem(stack);
                drop.setPickUpDelay(19);
                drop.lifespan = 7100;
                drop.setDeltaMovement(.23, -.03, .017);
                var p = new com.nobodiiiii.nexus.zone.ZoneUse.Point(0,64,0);
                var portableDrop = drops.capture(drop,p,p);
                var projected = drops.prepare(portableDrop);
                check(drops.capture(projected,p,p).equals(portableDrop), "Drop timers, stack, UUID or motion changed");
                return NativeDynamics.capture(projected).item;
            }

            public String chest(String portableItems, boolean edit) throws Exception {
                ChestBlockEntity chest = new ChestBlockEntity(new BlockPos(0, 64, 0), Blocks.CHEST.defaultBlockState());
                TerrainTransfer.readPayload(chest, TagParser.parseTag("{id:'minecraft:chest',Items:" + portableItems + "}"),
                        id -> false, null);
                if (edit) {
                    chest.setItem(ItemIdentityFixture.MOVED, chest.removeItem(ItemIdentityFixture.REPLACED, 2));
                    chest.setItem(ItemIdentityFixture.REPLACED, new ItemStack(Items.STICK));
                    chest.removeItemNoUpdate(ItemIdentityFixture.CLEARED);
                }
                return TerrainTransfer.capturePayload(chest).toString();
            }
        });
    }

    private static void singleBlockInventory(ServerLevel level) throws Exception {
        // Feed either adapter the same native creative stack and its representation on a missing registry.
        var original = TagParser.parseTag("{Slot:2b,id:'minecraft:cherry_planks',Count:5b,tag:{fixture:'opaque'}}");
        var enclosed = new CompoundTag();
        var metadata = new CompoundTag();
        metadata.putInt("NexusItemFormat", 1);
        metadata.putString("NexusOriginalId", original.getString("id"));
        var payload = original.copy();
        payload.remove("Slot");
        payload.remove("Count");
        metadata.putString(ItemTransfer.PAYLOAD, payload.toString());
        enclosed.putString("id", ItemTransfer.ID);
        enclosed.putByte("Slot", (byte) 2);
        enclosed.putByte("Count", (byte) 5);
        enclosed.put("tag", metadata);
        for (var raw : java.util.List.of(original, enclosed)) {
            var projected = ZoneObserverSession.projectInventory(level, "[" + raw + "]").getCompound(0);
            check(projected.getByte("Slot") == 2 && ItemTransfer.original(projected).equals(original), "same player slot and opaque NBT");
            var stack = ItemStack.of(projected);
            boolean local = "1.20.1".equals(Nexus.VERSION);
            check((stack.getItem() instanceof net.minecraft.world.item.BlockItem) == local
                && ZoneCrossInteraction.placementItem(stack, true)
                && ZoneCrossInteraction.placementItem(stack, false) == !local, "only the native registry handles the block");
            stack.shrink(1);
            var returned = stack.save(new CompoundTag());
            returned.putByte("Slot", (byte) 2);
            var expected = original.copy();
            expected.putByte("Count", (byte) 4);
            check(ItemTransfer.original(returned).equals(expected), "placement debit does not resurrect the original count");
        }
        check(ZoneCrossInteraction.placementItem(new ItemStack(Items.STONE), true)
            && !ZoneCrossInteraction.placementItem(new ItemStack(Items.STONE), false)
            && !ZoneCrossInteraction.placementItem(new ItemStack(Items.STICK), true), "shared blocks use the selected version");
        System.out.println("PASS native and enveloped creative stack, slot selection, payload and count on " + Nexus.VERSION);
    }
}
