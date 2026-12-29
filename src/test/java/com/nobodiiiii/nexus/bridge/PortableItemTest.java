package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class PortableItemTest {
    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    private static PortableItem read(String value) throws Exception { return PortableItem.read(SnbtFields.parse(value)); }
    private static void refuse(String value) throws Exception {
        try { read(value); throw new AssertionError("Bad portable stack admitted " + value); }
        catch (IOException | IllegalArgumentException expected) {}
    }

    public static void main(String[] args) throws Exception {
        String key="1.20.1-"+"a".repeat(64);
        var stack=read("{Slot:6b,id:'fixture:sheet',Count:20b,tag:{a:1b,v:[{x:'v',y:[B;1B,2B]}]}}").withView(key,16);
        var other=read("{Count:2b,Slot:-106b,tag:{v:[{y:[B;1b,2b],x:\"v\"}],a:1B},id:\"fixture:sheet\"}");
        check(stack.identity().equals(other.identity()) && !ItemView.preserves(stack,other), "Identity contains quantity, slot or icon");
        for (String value : new String[]{"{tag:{a:1,v:[{x:'v',y:[B;1B,2B]}]}}",
                "{tag:{a:1b,v:[{x:'v',y:[B;2B,1B]}]}}", "{tag:{a:1b,v:[{x:'v',y:[1b,2b]}]}}",
                "{tag:{a:1b,v:[{x:'v',y:[I;1,2]}]}}"}) {
            check(!stack.identity().equals(new ItemIdentity("fixture:sheet",value)), "Tag type or order collapsed");
        }
        var sealed=stack.sealed();
        check(stack.withView("",16).equals(PortableItem.read(sealed)) && stack.equals(PortableItem.read(stack.encoded())),
            "View hints lost on the wire or leaked into native stacking");
        check(stack.withView("",16).sealed().toString().equals(sealed.toString())
            && stack.withView("1.18.2-"+"b".repeat(64),16).sealed().toString().equals(sealed.toString()),
            "Changing icon producer split the native stack");
        sealed.raw("Count","3b");
        sealed.raw("Slot","-106b");
        var split=PortableItem.read(sealed);
        check(split.identity().equals(stack.identity()) && split.count()==3 && split.slot()==-106, "Split resurrected old count");
        check(!split.original().has(PortableItem.ICON) && !split.original().has(PortableItem.LIMIT), "Hint became gameplay data");

        var patch=read("{id:'fixture:gadget',Count:1b,NexusLegacyItemVersion:'1.21.1',NexusComponents:{'!minecraft:rarity':{},'fixture:data':[L;1L,2L]}}");
        check(patch.equals(PortableItem.read(patch.sealed())), "Component removal lost");
        var large=read("{id:'fixture:large',Count:1b,tag:{text:'"+"中".repeat(42000)+"'}}");
        check(large.sealed().compound("tag").has(PortableItem.PARTS) && large.equals(PortableItem.read(large.sealed())), "Large payload lost");

        var codec=new ItemView.Codec<SnbtFields,Boolean>() {
            public SnbtFields nativeView(PortableItem in,Boolean local) throws Exception {
                if (local) return in.original();
                var lossy=in.original();
                lossy.remove("tag");
                return lossy;
            }
            public SnbtFields sealedView(PortableItem in,Boolean local) throws Exception { return in.sealed(); }
            public PortableItem capture(SnbtFields data,Boolean local) throws Exception { return PortableItem.read(data); }
        };
        var hidden=ItemView.project(stack,false,codec);
        check(hidden.form()==ItemView.Form.SEALED && PortableItem.read(hidden.value()).equals(stack.withView("",16)),
            "Lossy native accepted");
        try { hidden.requireNative(); throw new AssertionError("A sealed item acquired native behaviour"); }
        catch (IOException expected) {}
        var nativeView=ItemView.project(PortableItem.read(hidden.value()),true,codec);
        check(nativeView.form()==ItemView.Form.NATIVE && ItemView.preserves(stack,PortableItem.read(nativeView.requireNative())), "Original did not reopen");
        refuse("{id:'minecraft:air',Count:1b}");
        refuse("{id:'fixture:test',Count:0b}");
        refuse("{id:'fixture:test',Count:1b,tag:{a:1,a:2}}");
        refuse("{id:'fixture:test',Count:1b,Slot:2}");
        refuse("{id:'fixture:test',Count:1b,NexusItemLimit:'16'}");
        refuse("{id:'fixture:test',Count:1b,NexusItemLimit:-1}");
        String base="{id:'epoch_nexus:unavailable_item',Count:1b,tag:{NexusItemFormat:1,NexusUnavailableItem:";
        for (String field : new String[]{"Count:2b","Slot:1b","NexusItemView:'foo'","NexusItemLimit:2"})
            refuse(base+SnbtFields.quote("{id:'fixture:sheet',"+field+"}")+"}}");
        refuse(base+SnbtFields.quote("{id:'epoch_nexus:unavailable_item'}")+"}}");
        refuse(base+SnbtFields.quote("{id:'fixture:sheet'}")+",NexusOriginalId:'fixture:other'}}");
        refuse(base+SnbtFields.quote("{id:'fixture:sheet'}")+",NexusUnavailableItemParts:['a','b']}}");
        System.out.println("PASS stable typed identity, independent count, hints, lossless views and invalid envelopes");
    }
}
