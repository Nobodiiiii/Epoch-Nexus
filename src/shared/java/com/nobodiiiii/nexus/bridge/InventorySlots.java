package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Validates serialized player slots before Minecraft can ignore or overwrite an entry. */
public final class InventorySlots {
    private final boolean supportsOffhand;
    private final Set<Integer> occupied = new HashSet<Integer>();

    public InventorySlots(boolean supportsOffhand) {
        this.supportsOffhand = supportsOffhand;
    }

    public int claim(byte encodedSlot) {
        int slot = encodedSlot & 255;
        if (!(slot < 36 || slot >= 100 && slot <= 103 || supportsOffhand && slot == 150))
            throw new IllegalArgumentException("Unsupported player inventory slot " + slot);
        if (!occupied.add(slot))
            throw new IllegalArgumentException("Duplicate player inventory slot " + slot);
        return slot;
    }

    public static final class Projection {
        public final String inventory, offhand;
        private Projection(List<String> items, String offhand) {
            this.inventory="["+String.join(",",items)+"]";
            this.offhand=offhand;
        }
    }

    public static Projection withoutOffhand(String inventory) throws IOException {
        InventorySlots slots=new InventorySlots(true);
        List<String> items=new ArrayList<>();
        String offhand=null;
        for(String item:SnbtFields.list(inventory)) {
            SnbtFields stack=SnbtFields.parse(item);
            String slot=stack.raw("Slot");
            if(slot==null || !slot.matches("-?[0-9]+[bB]"))throw new IOException("Inventory Slot must be a byte");
            int encoded=stack.integer("Slot",0);
            if(encoded<Byte.MIN_VALUE || encoded>Byte.MAX_VALUE)throw new IOException("Invalid inventory Slot");
            if(slots.claim((byte)encoded)==150)offhand=item;
            else items.add(item);
        }
        return new Projection(items,offhand);
    }

    public static String withOffhand(String inventory, String offhand) throws IOException {
        if(offhand==null)return inventory;
        List<String> items=SnbtFields.list(inventory);
        items.add(offhand);
        String combined="["+String.join(",",items)+"]";
        if(!offhand.equals(withoutOffhand(combined).offhand))throw new IOException("Invalid carried offhand slot");
        return combined;
    }
}
