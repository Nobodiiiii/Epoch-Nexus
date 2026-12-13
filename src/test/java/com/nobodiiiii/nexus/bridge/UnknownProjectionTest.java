package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class UnknownProjectionTest {
    static void verify(boolean condition,String message) {
        if(!condition)throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        verify(UnknownPhysics.source("{Name:'minecraft:stone'}")==0,"Historical solid/dark default changed");
        int soul=UnknownPhysics.source("{Name:'minecraft:soul_wall_torch'}");
        verify(UnknownPhysics.passable(soul) && UnknownPhysics.light(soul)==10,"Wrong torch physics");
        verify(UnknownPhysics.passable(UnknownPhysics.source("{Name:'minecraft:moss_carpet'}")),"Carpet blocks passage");
        verify(UnknownPhysics.light(UnknownPhysics.source("{Name:'minecraft:lava'}"))==15,"Lava did not emit light");
        int dark=UnknownPhysics.source("{Name:'minecraft:redstone_wall_torch',Properties:{lit:'false'}}");
        verify(UnknownPhysics.passable(dark) && UnknownPhysics.light(dark)==0,"Unlit torch emitted light");
        String item="{id:'fixture:stack',Slot:0b,Count:12b}";
        verify(BlockPayloads.genericContainerSlots("{id:'fixture:store',Items:["+item+"]}")==128,"Standard slots were rejected");
        for(String fields:new String[]{"Items:["+item+","+item+"]","Items:["+item.replace("0b","-1b")+"]",
                "Items:["+item+"],LootTable:'fixture:pending'","Items:[{id:'fixture:stack',Slot:0b,Count:0b}]"}) {
            try {
                BlockPayloads.genericContainerSlots("{"+fields+"}");
                throw new AssertionError("Unsafe container was accepted: "+fields);
            } catch(IOException expected) { }
        }
    }
}
