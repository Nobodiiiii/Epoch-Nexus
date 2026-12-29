package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorDirectory;
import java.util.*;
import java.lang.reflect.*;

import static com.nobodiiiii.nexus.NativeTerrainFixture.check;
import static com.nobodiiiii.nexus.actor.ActorBody.*;

/** Offscreen only. Test the actual typed view classes with no world/entity manager; the release
 * constructor guards are separately applied to both mapped and runtime bytecode. */
final class NativeActorFixture {
    static ActorReference reference(ZoneWorld state,Object level,ActorBody body,String role)throws Exception {
        ActorLink link=new ActorLink(state,body);
        Constructor<?> factory=Arrays.stream(Class.forName("com.nobodiiiii.nexus.NativeActors$"+role)
            .getDeclaredConstructors()).filter(c->c.getParameterCount()==2).findFirst().get();
        factory.setAccessible(true);
        ActorReference ref=(ActorReference)factory.newInstance(level,link);
        ref.nexusRefresh();
        Field table=ZoneWorld.class.getDeclaredField("references");
        table.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<ActorBody.Key,ActorReference> refs=(Map<ActorBody.Key,ActorReference>)table.get(state);
        refs.put(body.key(),ref);
        return ref;
    }

    static void verify(ZoneWorld state,Object level)throws Exception {
        // Legacy constructors read the dimension before any entity hooks run. A cold audit level
        // has no provider until one is supplied, unlike a running overworld.
        if (level.getClass().getName().equals("net.minecraft.world.WorldServer")) {
            Field provider=level.getClass().getField("provider");
            provider.setAccessible(true);
            if (provider.get(level)==null) provider.set(level,Class.forName("net.minecraft.world.WorldProviderSurface")
                .getDeclaredConstructor().newInstance());
            Field owner=Arrays.stream(provider.getType().getDeclaredFields())
                .filter(f->f.getType()==level.getClass().getSuperclass()).findFirst().get();
            owner.setAccessible(true);
            owner.set(provider.get(level),level);
            Field info=level.getClass().getSuperclass().getDeclaredField("worldInfo");
            info.setAccessible(true);
            if (info.get(level)==null) info.set(level,NativeTerrainFixture.allocate(info.getType()));
            for (Field f:level.getClass().getSuperclass().getDeclaredFields()) if (f.getName().equals("worldBorder")) {
                f.setAccessible(true);
                if (f.get(level)==null) f.set(level,f.getType().getDeclaredConstructor().newInstance());
            }
        }
        if (level.getClass().getName().equals("net.minecraft.world.server.ServerWorld")) {
            Field attributes=Class.forName("net.minecraftforge.common.ForgeMod").getDeclaredField("ATTRIBUTES");
            attributes.setAccessible(true);
            Object registry=attributes.get(null);
            Field entries=registry.getClass().getDeclaredField("entries");
            entries.setAccessible(true);
            Map<?,?> registrations=(Map<?,?>)entries.get(registry);
            Field value=Class.forName("net.minecraftforge.fml.RegistryObject").getDeclaredField("value");
            value.setAccessible(true);
            for (Map.Entry<?,?> entry:registrations.entrySet()) {
                if (value.get(entry.getKey())==null) value.set(entry.getKey(),((java.util.function.Supplier<?>)entry.getValue()).get());
            }
        }
        long layout=state.view.layout();
        ActorDirectory peer=new ActorDirectory();
        state.actors.begin(layout);peer.begin(layout);
        ActorBody.Box box=new ActorBody.Box(15.8,64,0,16.4,65.8,.6);
        ActorBody living=new ActorBody(peer.identify(new Object(),21,new UUID(2,1),0),
            PUSH|PICK|LIVING,21,0,"","",16.1,64,.3,box,null,.1,.2,.3,0,0,.1f,12,20);
        peer.add(living);peer.finish();
        List<byte[]> packets=new ArrayList<>();
        peer.publish(packets::add);
        for(byte[] packet:packets)state.actors.receive(packet);
        check(ZoneWorld.querying(level)==null,"Outside entity scope");
        Object prior=state.beginActor(new Object());
        try {
            check(ZoneWorld.querying(level)==state && state.actors.lookup(living.key()).equals(living),"Missing reference scope");
            ActorReference ref=reference(state,level,living,"Living");
            ActorLink link=ref.nexusLink();
            check(link.valid() && state.reference(living)==ref,"Reference changed");
            Object local=new Object();
            List<Object> original=Collections.singletonList(local);
            int[] filtered={0};
            List<?> merged=ActorQueries.merge(original,state,null,false,15,64,-1,17,65,1,x->true,
                obj -> { filtered[0]++;return obj==ref; });
            check(merged.size()==2 && merged.get(0)==local && merged.get(1)==ref && filtered[0]==1 && original.size()==1,
                "Duplicate filter or polluted manager");
            check(ActorQueries.merge(original,state,ref,false,15,64,-1,17,65,1,x->true,x->true)==original,"Self collision");
            check(ActorQueries.merge(original,state,null,false,0,64,0,8,65,1,x->true,x->true)==original,"Hit empty space");
            ActorBody hit=new ActorBody(peer.identify(new Object(),22,new UUID(2,2),0),
                ARROW|PROJECTILE,22,2,"","",16.2,64,.3,box,null,.1,.2,.3,0,0,.1f,0,0);
            ActorReference arrow=reference(state,level,hit,"ArrowView");
            check(state.argument(hit)==arrow && arrow.nexusLink().valid(),"Missing direct projectile reference");
            if (level.getClass().getName().equals("net.minecraft.world.server.ServerWorld") ||
                    level.getClass().getName().equals("net.minecraft.server.level.ServerLevel"))
                check(((Number)arrow.getClass().getMethod("getPierceLevel").invoke(arrow)).intValue()==2,"Lost pierce level");
            ActorBody player=new ActorBody(peer.identify(new Object(),23,new UUID(2,3),4),
                PLAYER|LIVING|PUSH|PICK,23,0,"NexusOwner","",16.1,64,.3,box,null,.1,.2,.3,0,0,.1f,19,20);
            ActorReference avatar=reference(state,level,player,"Avatar");
            check(state.argument(player)==avatar && avatar.nexusLink().body().key().playerEpoch()==4,"Lost player authority");
            link.invalidate();
            check(!link.valid(),"Old reference survived removal");
            check(ActorQueries.merge(original,state,null,false,15,64,-1,17,65,1,x->true,x->true)==original,
                "Removed actor visible before the next directory update");
            System.out.println("PASS native actor references, projectile, responsible player, query scope, bounds, filter and identity");
        } finally { state.endActor(prior); }
    }
}
