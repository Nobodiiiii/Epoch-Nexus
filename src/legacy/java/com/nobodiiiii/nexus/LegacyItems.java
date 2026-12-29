package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.bridge.*;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.*;
import net.minecraft.nbt.*;

import java.io.*;
import java.util.*;

/** Portable inventory entries. A missing or lossy projection becomes a sealed, count-independent stack. */
final class LegacyItems {
    static final ItemIcons<ItemStack> ICONS = new ItemIcons<>(LegacyBindings.VERSION);
    private LegacyItems() {}

    static NBTTagCompound nativeTag(SnbtFields fields) throws IOException { return LegacyPlatform.nativeTag(fields); }
    static SnbtFields fields(NBTTagCompound data) throws IOException { return LegacyPlatform.fields(data); }

    static List<String> stored(IInventory source) {
        List<String> items = new ArrayList<>();
        for (int slot = 0; slot < source.getSizeInventory(); slot++) {
            ItemStack stack = source.getStackInSlot(slot);
            if (LegacyStacks.empty(stack) || stack.getItem() != LegacyContent.STORED) continue;
            String id = stack.hasTagCompound() ? stack.getTagCompound().getString("NexusOriginalId") : "";
            items.add((id.isEmpty() ? ModIdentity.STORED_ITEM : id) + " × " + LegacyStacks.count(stack));
        }
        return items;
    }

    static String inventory(IInventory source, String offhand) throws IOException {
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < source.getSizeInventory(); i++) {
            ItemStack stack = source.getStackInSlot(i);
            if (LegacyStacks.empty(stack)) continue;
            SnbtFields item = display(stack);
            int slot = i == 40 ? 150 : i >= 36 ? 100 + i - 36 : i;
            item.raw("Slot", (byte) slot + "b");
            entries.add(item.toString());
        }
        return InventorySlots.withOffhand("[" + String.join(",", entries) + "]", offhand);
    }

    static final class Prepared {
        final ItemStack[] contents;
        final String offhand;

        Prepared(IInventory storage, String encoded) throws IOException {
            this(storage.getSizeInventory(), encoded);
            for (ItemStack stack : contents)
                if (!LegacyStacks.empty(stack) && LegacyStacks.count(stack) > storage.getInventoryStackLimit())
                    throw new IOException("原生容器装入时会截断物品数量");
        }

        Prepared(int size, String encoded) throws IOException {
            InventorySlots.Projection projection = size == 40 ? InventorySlots.withoutOffhand(encoded) : null;
            offhand = projection == null ? null : projection.offhand;
            contents = new ItemStack[size];
            boolean[] filled = new boolean[size];
            Arrays.fill(contents, LegacyStacks.EMPTY);
            for (String raw : SnbtFields.list(projection == null ? encoded : projection.inventory)) {
                SnbtFields entry = SnbtFields.parse(raw);
                int id = entry.integer("Slot", -1) & 255;
                int slot = id == 150 ? 40 : id >= 100 && id < 104 ? id - 64 : id < 36 ? id : -1;
                if (slot < 0 || slot >= size || filled[slot]) throw new IOException("物品槽位重复或越界 " + id);
                contents[slot] = project(entry);
                filled[slot] = true;
            }
        }

        void install(IInventory target) {
            if (target.getSizeInventory() != contents.length) throw new IllegalArgumentException("Inventory size changed");
            for (int slot = 0; slot < contents.length; slot++)
                target.setInventorySlotContents(slot, LegacyStacks.copy(contents[slot]));
            target.markDirty();
        }
    }

    private static final ItemView.Codec<ItemStack,Void> CODEC = new ItemView.Codec<ItemStack,Void>() {
        public ItemStack nativeView(PortableItem item, Void unused) throws IOException {
            try {
                ItemStack stack = LegacyItemCodec.project(item.original(), item.identity().id(), item.count());
                return LegacyStacks.empty(stack) || stack.getItem() == LegacyContent.STORED ? null : stack;
            } catch (IOException | IllegalArgumentException unsupported) { return null; }
        }
        public ItemStack sealedView(PortableItem item, Void unused) throws IOException {
            ItemStack result = new ItemStack(LegacyContent.STORED,item.count());
            result.setTagCompound(nativeTag(item.sealed().compound("tag")));
            if (Features.ITEM_APPEARANCE) ICONS.sources.remember(item);
            return result;
        }
        public PortableItem capture(ItemStack value, Void unused) throws IOException { return captureStack(value); }
    };

    private static PortableItem captureStack(ItemStack stack) throws IOException {
        int count = LegacyStacks.count(stack);
        if (count < 1 || count > 127) throw new IOException("物品数量越界");
        if (stack.getItem() != LegacyContent.STORED) return PortableItem.read(LegacyItemCodec.capture(stack,count));
        if (!stack.hasTagCompound()) throw new IOException("封存物品缺少原始数据");
        SnbtFields envelope = new SnbtFields();
        envelope.put("id",ModIdentity.STORED_ITEM);
        envelope.raw("Count",count+"b");
        envelope.raw("tag",fields(stack.getTagCompound()).toString());
        return PortableItem.read(envelope);
    }

    static PortableItem carried(ItemStack stack) throws IOException {
        PortableItem item = captureStack(stack);
        if (!Features.ITEM_APPEARANCE) return item.withView("",stack.getMaxStackSize());
        String key = item.icon();
        if (stack.getItem() != LegacyContent.STORED)
            key = ICONS.offer(item.identity(), () -> LegacyStacks.copy(stack));
        else if (key.isEmpty()) key = ICONS.sources.peek(item.identity().reference());
        return item.withView(key,stack.getMaxStackSize());
    }

    static SnbtFields display(ItemStack stack) throws IOException { return carried(stack).encoded(); }

    static SnbtFields capture(ItemStack stack) throws IOException { return captureStack(stack).original(); }

    static ItemStack project(SnbtFields entry) throws IOException {
        return project(PortableItem.read(entry));
    }

    static ItemStack project(PortableItem item) throws IOException {
        try { return ItemView.project(item,null,CODEC).value(); }
        catch (IOException invalid) { throw invalid; }
        catch (Exception invalid) { throw new IOException("无法生成本版物品视图",invalid); }
    }

    static Resource resource(ItemStack stack, int amount) {
        if (LegacyStacks.empty(stack) || amount < 1) return null;
        try {
            return Resource.item(carried(LegacyStacks.copy(stack, 1)),amount);
        } catch (IOException | IllegalArgumentException ignored) { return null; }
    }

    static ItemStack item(Resource resource, int amount) {
        if (resource == null || resource.item() == null || amount <= 0) return LegacyStacks.EMPTY;
        try {
            PortableItem unit = resource.item();
            ItemStack stack = project(unit);
            return unit.acceptsLimit(stack.getMaxStackSize()) ? LegacyStacks.copy(stack,amount) : LegacyStacks.EMPTY;
        } catch (IOException invalid) { return LegacyStacks.EMPTY; }
    }
}
