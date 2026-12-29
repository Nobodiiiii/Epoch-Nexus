package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import net.minecraft.block.Block;
import net.minecraft.item.*;
import net.minecraft.nbt.NBTTagCompound;
import java.io.IOException;
import static com.nobodiiiii.nexus.LegacyItems.*;

/** Encodes metadata variants and the original pre-flattening registry name. */
final class LegacyItemCodec {
    private static final String VERSION = LegacyBindings.VERSION;
    private LegacyItemCodec() {}

    static SnbtFields capture(ItemStack stack, int count) throws IOException {
        String original = LegacyStacks.name(stack.getItem());
        int damage = stack.getItemDamage();
        SnbtFields tag = stack.hasTagCompound() ? fields(stack.getTagCompound()) : new SnbtFields();
        String variant = LegacyItemVariants.capture(VERSION, original, damage, tag.compound("EntityTag").get("id"));
        // Forge serializes persistent stack capabilities alongside the normal tag.
        NBTTagCompound nativeStack = stack.writeToNBT(new NBTTagCompound());
        boolean keepNative = !ItemIdentity.sharedRegistryName(original) || nativeStack.hasKey("ForgeCaps");
        if (!keepNative && variant == null && stack.getItem() instanceof ItemBlock) {
            Block block = Block.getBlockFromItem(stack.getItem());
            int id = Block.getIdFromBlock(block);
            if (id > 0 && id < 256 && damage >= 0 && damage < 16)
                try { variant = LegacyPalette.itemName((id << 4) | damage); }
                catch (IOException unmapped) { keepNative = damage != 0; }
        }
        if (variant == null && damage != 0 && !stack.isItemStackDamageable()) keepNative = true;
        String id = variant != null ? variant : original;
        SnbtFields result = new SnbtFields();
        if (keepNative) {
            id = original.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") ? original : ModIdentity.ID + ":legacy_item";
            result.put(LegacyItemVariants.SOURCE_VERSION, VERSION);
            result.put("NexusRegistryName", original);
            result.number("NexusMeta", damage);
            nativeStack.removeTag("id");
            nativeStack.removeTag("Count");
            nativeStack.removeTag("Slot");
            result.raw("NexusStack", fields(nativeStack).toString());
        } else {
            if (stack.isItemStackDamageable()) tag.number("Damage", damage);
            if (!tag.empty()) result.raw("tag", ItemMetadata.captureLegacy(tag.toString(), VERSION, id));
        }
        result.put("id", id);
        result.raw("Count", count + "b");
        return result;
    }

    static ItemStack project(SnbtFields entry, String id, int count) throws IOException {
        if (entry.has(LegacyItemVariants.SOURCE_VERSION)) {
            if (VERSION.equals(entry.get(LegacyItemVariants.SOURCE_VERSION))) {
                Item item = LegacyStacks.lookup(entry.get("NexusRegistryName"));
                if (item != null) {
                    NBTTagCompound nativeStack = nativeTag(entry.compound("NexusStack"));
                    ItemStack restored = LegacyStacks.restore(nativeStack, item, count);
                    if (!LegacyStacks.empty(restored)) return restored;
                }
            }
        } else if (ItemIdentity.sharedRegistryName(id) && !entry.has("ForgeCaps")) {
            LegacyItemVariants.Form variant = LegacyItemVariants.project(VERSION, id);
            Item item = LegacyStacks.lookup(variant == null ? id : variant.item);
            int meta = variant == null ? 0 : variant.damage;
            if (item == null) {
                int state = LegacyPalette.item(id);
                if (state >= 0) {
                    Block b = Block.getBlockById(state >> 4);
                    if (b != null && Block.getIdFromBlock(b) == state >> 4 && LegacyBlocks.name(b).startsWith("minecraft:")
                            && LegacyBlocks.variant(b, state & 15))
                        item = Item.getItemFromBlock(b);
                    meta = state & 15;
                }
            }
            if (item != null && item != LegacyContent.STORED) {
                SnbtFields tag = entry.compound("tag");
                if (variant != null && variant.spawnEntity != null) {
                    SnbtFields entity = tag.compound("EntityTag");
                    entity.put("id", variant.spawnEntity);
                    tag.raw("EntityTag", entity.toString());
                }
                if (item.isDamageable() && tag.has("Damage")) {
                    meta = tag.integer("Damage", 0);
                    tag.remove("Damage");
                }
                ItemStack stack = new ItemStack(item, count, meta);
                if (!tag.empty()) stack.setTagCompound(nativeTag(SnbtFields.parse(ItemMetadata.project(tag.toString(), VERSION,
                    id, LegacyStacks::knownBlock, key -> ItemMetadata.legacyAttributeRegistered(key, VERSION)))));
                if (!LegacyStacks.empty(stack)) return stack;
            }
        }
        return LegacyStacks.EMPTY;
    }
}
