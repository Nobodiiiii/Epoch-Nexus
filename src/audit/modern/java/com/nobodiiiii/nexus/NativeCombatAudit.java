package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import com.nobodiiiii.nexus.actor.ActorDirectory;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import java.util.ArrayList;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraftforge.event.entity.living.*;
import static com.nobodiiiii.nexus.NativeTerrainFixture.check;
import static com.nobodiiiii.nexus.actor.ActorCall.Method.*;

/** Run the real LivingEntity damage, armour, cooldown, impulse and death methods in a detached
 * level. Neither the source nor the target needs an entity manager, connection or world tick. */
final class NativeCombatAudit {
    private static final class Target extends Sheep {
        int drops,attempts;
        boolean cancel,blocking;
        DamageSource last;
        Target(ServerLevel level) {
            super(EntityType.SHEEP,level);
            getAttribute(Attributes.ARMOR).setBaseValue(10);
            setPos(.5,64,.5);
        }
        @Override public void gameEvent(GameEvent type,Entity source) {}
        @Override public void gameEvent(GameEvent type) {}
        @Override public boolean isBlocking() { return blocking; }
        @Override public boolean onClimbable() { return false; }
        @Override public net.minecraft.world.scores.Team getTeam() { return null; }
        @Override protected void dropAllDeathLoot(DamageSource source) { drops++; }
        @Override public boolean hurt(DamageSource source,float amount) {
            last=source;
            attempts++;
            return !cancel && super.hurt(source,amount);
        }
    }

    static void verify()throws Exception {
        var world=NativeProjectileTest.allocate(AttackTestLevel.class);
        ProjectileFixturePlatform.initLevel(world);
        var manifest=new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.blockBox(0,64,0,1,65,1),
            "origin","receiver","1.20.1",BlockBoxManifest.State.ACTIVE,1,1);
        try (var fixture=new NativeTerrainFixture(ModernTerrain.class,ServerLevel.class,world,true,manifest)) {
            var state=fixture.state;
            var peer=new ActorDirectory();
            peer.begin(state.view.layout());state.actors.begin(state.view.layout());
            var source=new ActorBody(peer.identify(new Object(),4,new UUID(14,1),0),ActorBody.LIVING|ActorBody.PUSH,
                4,0,"","",-.5,64,.5,new ActorBody.Box(-.8,64,0,-.2,65.8,1),null,0,0,0,0,0,.1f,14,20);
            peer.add(source);
            peer.finish();
            var pages=new ArrayList<byte[]>();
            peer.publish(pages::add);
            for (byte[] page:pages) state.actors.receive(page);
            var ref=(LivingEntity)NativeActorFixture.reference(state,world,source,"Living");
            var local=new Target(world);
            var remote=new Target(world);
            Object previous=state.beginActor(local);
            try {
                var bounds=ref.getBoundingBox();
                var exact=NativeActors.merge(new ArrayList<>(),world,EntityType.ARMOR_STAND,bounds,
                    (java.util.function.Predicate<Object>)v->{throw new AssertionError("Invoked wrong typed predicate");});
                var common=NativeActors.merge(new ArrayList<>(),world,
                    net.minecraft.world.level.entity.EntityTypeTest.forClass(LivingEntity.class),bounds,null);
                check(exact.isEmpty() && common.size()==1 && common.get(0)==ref,"Reference type leaked into a query");
                var prior=new Object();
                var limited=new ArrayList<Object>();
                limited.add(prior);
                NativeActors.append(limited,world,null,bounds,null,1);
                check(limited.size()==1 && limited.get(0)==prior,"Bounded query changed previous results");
                NativeActors.append(limited,world,null,bounds,null,2);
                check(limited.size()==2 && limited.get(1)==ref,"Missing bounded result");
            } finally { state.endActor(previous); }
            var original=world.control(ref);
            new LivingAttackEvent(local,original,1).getListenerList();
            new LivingHurtEvent(local,original,1).getListenerList();
            new LivingDamageEvent(local,original,1).getListenerList();
            new LivingKnockBackEvent(local,1,1,1).getListenerList();
            new LivingDeathEvent(local,original).getListenerList();
            var arg=new ActorDamage.Subject(source,false);
            var attack=new ActorDamage("","mob",NativeDamage.flags(original),arg,arg,null);
            var receiver=NativeBodies.describe(state,remote);
            float start=remote.getHealth();
            for (int i=0;i<4;i++) {
                local.cancel=remote.cancel=i==0;
                local.setInvulnerable(i==1);
                remote.setInvulnerable(i==1);
                var call=ActorCall.create(manifest,false,null,receiver,source,HURT,4,0,0,attack);
                boolean expected=local.hurt(original,4);
                Boolean actual=NativeActors.invoke(state,remote,ActorCall.read(call.encode()));
                check(actual!=null && expected==actual && actual==(i==2),"Damage return or cooldown mismatch at "+i);
                check(remote.last.getDirectEntity()==ref && remote.last.getEntity()==ref,"Lost native attacker");
                check(local.getHealth()==remote.getHealth() && local.invulnerableTime==remote.invulnerableTime
                    && local.getDeltaMovement().equals(remote.getDeltaMovement()),"Divergent native state");
            }
            check(remote.attempts==4 && remote.getHealth()>start-4 && remote.getHealth()<start,"Armour bypass");
            local.knockback(.5,1,-1);
            check(NativeActors.invoke(state,remote,ActorCall.create(manifest,false,null,receiver,source,KNOCKBACK,.5,1,-1,null))
                && local.getDeltaMovement().equals(remote.getDeltaMovement()),"Extra knockback");
            var missing=new ActorDamage("example:missing","mob",0,arg,arg,null);
            check(NativeActors.invoke(state,remote,ActorCall.create(manifest,false,null,receiver,source,HURT,4,0,0,missing))==null
                && remote.attempts==4,"Unknown damage reached the target");
            for (int pierce=0;pierce<2;pierce++) {
                var arrow=new ActorBody(peer.identify(new Object(),6+pierce,new UUID(14,2+pierce),0),
                    ActorBody.PROJECTILE|ActorBody.ARROW,6+pierce,pierce,"","",.5,64,1.5,
                    new ActorBody.Box(.4,64,1.4,.6,64.2,1.6),null,0,0,-1,0,0,0,0,0);
                var projectile=NativeActorFixture.reference(state,world,arrow,"ArrowView");
                var target=new Target(world);
                var shot=new ActorDamage("","arrow",ActorDamage.PROJECTILE,new ActorDamage.Subject(arrow,false),arg,null);
                var request=ActorCall.create(manifest,false,null,NativeBodies.describe(state,target),arrow,HURT,2,0,0,shot);
                check(NativeActors.invoke(state,target,ActorCall.read(request.encode())),"Projectile rejected");
                check(target.last.getDirectEntity()==projectile && target.last.getEntity()==ref
                    && (NativeDamage.flags(target.last)&ActorDamage.PROJECTILE)!=0,"Projectile and shooter conflated");
                target.blocking=true;
                target.setYRot(0);
                check(target.isDamageSourceBlocked(target.last)==(pierce==0),"Native shield pierce test");
            }
            var victim=new Target(world);
            var fatal=new ActorDamage("","mob",0,null,null,null);
            check(NativeActors.invoke(state,victim,ActorCall.create(manifest,false,null,NativeBodies.describe(state,victim),
                source,HURT,50,0,0,fatal)) && victim.isDeadOrDying() && victim.drops==1,"Death loot dispatch");
            System.out.println("PASS "+Nexus.VERSION+" native attack vs reference, cancellation, immunity, armour, cooldown, knockback, projectile, shield and death");
        }
    }
}
