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

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;

public final class ItemIdentityTest {
    public static void main(String[] args) throws Exception {
        RegistryAudit.bootstrap();
        UnknownNbtPlatform.registerUnavailableItem();
        ProjectileFixturePlatform.registerEntityDependencies();
        NativeProjectileTest.seedEvents();
        ServerLevel level = NativeProjectileTest.allocate(ServerLevel.class);
        ProjectileFixturePlatform.initLevel(level);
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
                return NativeDynamics.capture(drop).item;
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
}
