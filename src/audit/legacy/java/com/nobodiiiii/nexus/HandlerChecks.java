package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.PortableItem;
import net.minecraft.item.ItemStack;

final class HandlerChecks {
    private HandlerChecks() {}

    static void exchange(ItemStack wool,ItemStack egg,ItemStack sword) throws Exception {
        NativeItemFixture.exchange(LegacyBindings.VERSION,new NativeItemFixture.Adapter<ItemStack>() {
            public Resource capture(ItemStack stack) { return LegacyItems.resource(stack,LegacyStacks.count(stack)); }
            public ItemStack machine(Resource resource) { return LegacyItems.item(resource,(int)resource.amount()); }
            public ItemStack inventory(PortableItem input) throws Exception {
                int size="1.7.10".equals(LegacyBindings.VERSION) ? 40 : 41;
                return new LegacyItems.Prepared(size,"["+input.encoded()+"]").contents[7];
            }
            public boolean sealed(ItemStack stack) { return stack.getItem()==LegacyContent.STORED; }
        },wool,egg,sword,null);
    }

    static void virtual() {
        NativePortFixture lease = new NativePortFixture();
        LegacyProxyTile tile = new LegacyProxyTile();
        tile.virtual(lease,null);
        check(tile.active(Kind.ITEM,2) && !tile.active(Kind.ITEM,1) && tile.active(Kind.FLUID,0)
            && !tile.active(Kind.FLUID,-1),"wrong virtual port sides");
        net.minecraft.item.ItemStack item = tile.preview(0,2);
        check(LegacyStacks.count(item)==7 && LegacyStacks.empty(tile.peek(0,2)), "preview became credited stock");
        check(LegacyStacks.empty(tile.extract(0,2,7,true)) && lease.pulls==0, "simulated extraction debited a preview");
        check(LegacyStacks.empty(tile.insert(0,2,item,true)) && lease.changes==0,"simulated insertion changed custody");
        check(LegacyStacks.empty(tile.insert(0,2,item,false)) && lease.changes==1
            && lease.outgoing.items().get(0).amount()==7,"committed inventory never reached the local chunk");
        lease.writable=false;
        check(LegacyStacks.empty(tile.extract(0,1,7,false)) && LegacyStacks.count(tile.extract(0,2,7,false))==7
            && LegacyStacks.empty(tile.extract(0,2,7,false)) && lease.changes==2,"provider removal refund");
        lease.writable=true;
        net.minecraft.item.ItemStack bulk = LegacyStacks.copy(item,4096);
        check(LegacyStacks.empty(tile.insert(0,2,bulk,true)) && !tile.hasCustody()
            && LegacyStacks.empty(tile.insert(0,2,bulk,false)) && tile.outgoing(Kind.ITEM,false).amount()==4096,
            "bulk inventory clamped to a stack");
        lease.writable=false;
        check(LegacyStacks.count(tile.extract(0,2,4096,false))==4096 && !tile.hasCustody(),"bulk item round trip");
        check(lease.changes==4, "each committed bulk change must dirty the chunk once");
        lease.open=false;
        check(!tile.active(Kind.ITEM,2) && LegacyStacks.empty(tile.preview(0,2))
            && tile.insert(0,2,item,false)==item && lease.changes==4,"expired handler still usable");
        setter(item);
        System.out.println("PASS scoped legacy world ports and uncredited native previews");
    }

    private static void setter(net.minecraft.item.ItemStack input) {
        NativePortFixture lease=new NativePortFixture();
        LegacyProxyTile tile=new LegacyProxyTile();
        tile.virtual(lease,null);
        int[] units={0};
        lease.direct=query -> {
            if (query.writes()) units[0]+=28;
            return com.nobodiiiii.nexus.box.PortCall.Result.number(query.writes() ? 28 : 40);
        };
        net.minecraft.item.ItemStack stack=LegacyStacks.copy(input,40);
        check(!tile.acceptsSetter(0,1,stack) && tile.acceptsSetter(0,2,stack) && units[0]==0 && lease.changes==0,
            "Void setter probe changed ownership");
        tile.acceptSetter(0,2,stack);
        check(lease.changes==1 && units[0]==28 && !tile.returnDue(Kind.ITEM,2000),"Unexpected automatic return");
        com.nobodiiiii.nexus.box.PortStorage page=new com.nobodiiiii.nexus.box.PortStorage();
        page.update(new com.nobodiiiii.nexus.box.PortStorage.Balance(java.util.UUID.randomUUID(),lease.ports(),
            lease.outgoing,lease.incoming,lease.routes,lease.expiry));
        LegacyProxyTile fresh=new LegacyProxyTile();
        fresh.virtual(lease,com.nobodiiiii.nexus.box.PortStorage.read(page.snapshot(),0,0).get(0));
        check(!fresh.returnDue(Kind.ITEM,3000) && LegacyStacks.empty(fresh.peek(0,1))
            && LegacyStacks.count(fresh.peek(0,2))==12 && LegacyStacks.count(fresh.extract(0,2,3,false))==3
            && !fresh.returnDue(Kind.ITEM,7000) && LegacyStacks.count(fresh.extract(0,2,16,false))==9
            && !fresh.hasCustody() && units[0]==28,"Partial insertion was lost, doubled or forwarded to a new provider");
    }

    static void exercise(Object handler, Resource original, int amount) {
        roundTrip(handler,original,amount);
        if (original.kind()!=Kind.ITEM) return;
        String icon=com.nobodiiiii.nexus.bridge.ItemIconStore.key("1.20.1","audit","part");
        Resource foreign=Resource.item(new PortableItem(new ItemIdentity("fixture:part",
            "{tag:{grade:4b,opaque:[I;7,8]}}"),1,null,icon,16),4);
        net.minecraft.item.ItemStack sealed=LegacyItems.item(foreign,4);
        check(LegacyResources.represents(foreign) && sealed.getItem()==LegacyContent.STORED
            && sealed.getMaxStackSize()==16 && foreign.equals(LegacyItems.resource(sealed,4)),
            "A sealed item must keep its original identity, image and stack limit");
        roundTrip(handler,foreign,4);
        LegacyStacks.count(sealed,2);
        check(foreign.withAmount(2).equals(LegacyItems.resource(sealed,2)),"Split restored old quantity");
        System.out.println("PASS legacy inventory and capability share the sealed item view");
    }

    private static void roundTrip(Object handler, Resource original, int amount) {
        java.util.List<Resource> samples = new java.util.ArrayList<>();
        int side = 2;
        Kind type = original.kind();
        check(LegacyHandlers.move(handler, side, original, amount, true, true) == amount, "Simulate credit " + type);
        LegacyHandlers.sample(handler, type, side, samples);
        check(samples.isEmpty(), "Simulated credit mutated " + type);
        check(LegacyHandlers.move(handler, side, original, amount, true, false) == amount, "Credit " + type);
        LegacyHandlers.sample(handler, type, side, samples);
        check(samples.size() == 1 && samples.get(0).equals(original), "Read credited sample " + type);
        com.nobodiiiii.nexus.box.PortCall.Query request=com.nobodiiiii.nexus.box.PortCall.Query.move(
            type,side,0,amount,original,false,true);
        for (int i=0;i<16;i++) check(LegacyHandlers.dispatch(handler,request).value()==amount,"Exact face simulation "+type);
        samples.clear();
        LegacyHandlers.sample(handler,type,side,samples);
        check(samples.size()==1 && samples.get(0).equals(original),"Probe changed native quantity "+type);
        check(LegacyHandlers.move(handler, side, original, amount, false, true) == amount, "Simulate debit " + type);
        check(LegacyHandlers.move(handler, side, original, amount, false, false) == amount, "Debit " + type);
        samples.clear();
        LegacyHandlers.sample(handler, type, side, samples);
        check(samples.isEmpty() && LegacyHandlers.move(handler, side, original, amount, false, true) == 0, "Double debit " + type);
    }

    private static void check(boolean ok, String failure) {
        if (!ok) throw new AssertionError(failure);
    }
}
