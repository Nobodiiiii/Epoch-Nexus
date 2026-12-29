package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.ItemView;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.bridge.SnbtFields;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;

/** The Forge NBT and NeoForge component codecs provide local representations.
 * Inventories, actors and automation all use the same choice and readback. */
public final class ModernItems {
    private ModernItems() {}

    private static final ItemView.Codec<CompoundTag,ItemTransfer.Destination> CODEC = new ItemView.Codec<>() {
        public CompoundTag nativeView(PortableItem item,ItemTransfer.Destination destination) throws Exception {
            return ItemTransfer.nativeView(original(item),destination);
        }
        public CompoundTag sealedView(PortableItem item,ItemTransfer.Destination destination) throws Exception {
            var result=ItemTransfer.sealedView(item,destination);
            if (Features.ITEM_APPEARANCE) ItemTransfer.ICONS.sources.remember(item);
            return result;
        }
        public PortableItem capture(CompoundTag value,ItemTransfer.Destination destination) throws Exception {
            return ItemTransfer.captureTag(value);
        }
    };

    static PortableItem read(CompoundTag portable) throws Exception {
        // A plain stack needs no SNBT formatting or parsing in the machine loop.
        boolean located=portable.contains("Slot",Tag.TAG_BYTE);
        if (portable.size()==(located ? 3 : 2) && portable.contains("id",Tag.TAG_STRING)
                && portable.contains("Count",Tag.TAG_BYTE))
            return new PortableItem(new ItemIdentity(portable.getString("id"),""),portable.getByte("Count"),
                located ? (int)portable.getByte("Slot") : null,"",0);
        return PortableItem.read(SnbtFields.parse(portable.toString()));
    }

    static CompoundTag tag(SnbtFields entry) throws Exception { return TagParser.parseTag(entry.toString()); }

    static CompoundTag original(PortableItem item) throws Exception {
        if (!item.identity().data().isEmpty()) return tag(item.original());
        var stack=new CompoundTag();
        stack.putString("id",item.identity().id());
        stack.putByte("Count",(byte)item.count());
        if (item.slot()!=null) stack.putByte("Slot",item.slot().byteValue());
        return stack;
    }

    static ItemView<CompoundTag> project(PortableItem item,ItemTransfer.Destination destination) throws Exception {
        return ItemView.project(item,destination,CODEC);
    }

    static ItemView<CompoundTag> project(CompoundTag source,ItemTransfer.Destination destination) throws Exception {
        return project(ItemTransfer.captureTag(source),destination);
    }

    static PortableItem capture(ItemStack stack,ItemTransfer.Destination context,boolean display) throws Exception {
        var item=ItemTransfer.captureStack(stack,context);
        if (!Features.ITEM_APPEARANCE) return item.withView("",stack.getMaxStackSize());
        String key=item.icon();
        if (display) {
            if (!ItemTransfer.ID.equals(String.valueOf(ModernPlatform.itemId(stack))))
                key=ItemTransfer.ICONS.offer(item.identity(),stack::copy);
            else if (key.isEmpty()) key=ItemTransfer.ICONS.sources.peek(item.identity().reference());
        }
        return item.withView(key,stack.getMaxStackSize());
    }

    /** Native quantity is deliberately outside the byte-sized stack codec. */
    public static PortableItem unit(ItemStack stack) {
        if (stack.isEmpty()) throw new IllegalArgumentException("Empty item");
        try {
            var unit=stack.copy();
            unit.setCount(1);
            return capture(unit,ItemTransfer.destination(null),true);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Cannot represent item without data loss",invalid);
        }
    }

    /** Check the materialized stack before passing anything to a native handler. */
    public static ItemStack materialize(PortableItem unit,long amount) {
        if (unit==null || unit.count()!=1 || unit.slot()!=null || amount<=0 || amount>Integer.MAX_VALUE)
            return ItemStack.EMPTY;
        try {
            var context=ItemTransfer.destination(null);
            var stack=ModernPlatform.parse(project(unit,context).value());
            if (stack.isEmpty() || !unit.acceptsLimit(stack.getMaxStackSize())
                    || !ItemView.preserves(unit,ItemTransfer.captureStack(stack,context))) return ItemStack.EMPTY;
            stack.setCount((int)amount);
            return stack;
        } catch (Exception invalid) { return ItemStack.EMPTY; }
    }

    static CompoundTag carried(ItemStack stack) throws Exception {
        return tag(capture(stack,ItemTransfer.destination(null),true).encoded());
    }

    static ListTag inventory(Container inventory,ItemTransfer.Destination context,boolean player) {
        var result=new ListTag();
        for (int i=0;i<inventory.getContainerSize();i++) {
            var stack=inventory.getItem(i);
            if (stack.isEmpty()) continue;
            try {
                var entry=tag(capture(stack,context,true).encoded());
                entry.putByte("Slot",(byte)(!player || i<36 ? i : i==40 ? 150 : i+64));
                result.add(entry);
            } catch (Exception failed) {
                throw new IllegalArgumentException("Cannot encode inventory slot "+i,failed);
            }
        }
        return result;
    }

    static ListTag decodeList(ListTag source,ItemTransfer.Destination destination) throws Exception {
        return decodeList(source,destination,false);
    }

    static ListTag decodeList(ListTag source,ItemTransfer.Destination destination,boolean requireNative) throws Exception {
        var result=new ListTag();
        for (Tag value : source) {
            if (!(value instanceof CompoundTag item)) throw new IllegalArgumentException("Inventory entries must be compounds");
            var view=project(item,destination);
            result.add(requireNative ? view.requireNative() : view.value());
        }
        return result;
    }
}
