package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.util.*;
import java.io.IOException;
import net.minecraft.commands.arguments.ParticleArgument;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.nbt.*;

/** Captures roots once, preserving nested passengers in the source NBT. */
final class NativeDynamics {
    static WorldObjects.Actor capture(Entity entity) throws Exception {
        if (entity instanceof net.minecraft.world.entity.player.Player || entity.isPassenger()) return null;
        CompoundTag tag=new CompoundTag();
        if (!entity.save(tag)) return null;
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.uuid=entity.getUUID().toString(); actor.version=Nexus.VERSION;
        actor.source=System.getProperty("nexus.instanceId","");
        actor.type=WorldObjects.canonicalType(tag.getString("id"),Nexus.VERSION);
        actor.payload=tag.toString();
        captureNodeItems(actor);
        ActorRidingTrees.capture(actor,NativeDynamics::captureNodeItems);
        captureItem(actor,tag);
        NativeEnderDragon.capture(actor,entity);
        NativeDragonFireball.capture(actor,entity,tag);
        NativeThrownProjectile.capture(actor,entity,tag);
        EnderPearlPayload.captureOwner(actor);
        NativeExperienceOrb.capture(actor,entity,tag);
        ExperienceOrbPayload.captureImpact(actor);
        EggPayload.captureOrigin(actor);
        EnderPearlPayload.captureArrival(actor);
        DragonFireballState.captureCloud(actor);
        NativeArrowAnchors.capture(actor,entity,tag);
        return actor;
    }

    private static void captureNodeItems(WorldObjects.Actor actor) {
        ActorNbt.captureItems(actor,(raw,allowUnavailable)->ItemTransfer.original(TagParser.parseTag(raw)).toString());
    }

    private static void captureItem(WorldObjects.Actor actor,CompoundTag entity) throws Exception {
        if (NativeProjectileItems.thrownPotion(actor)) {
            NativeProjectileItems.capture(actor,entity);
            return;
        }
        if (!"minecraft:item".equals(actor.type)) return;
        CompoundTag item=entity.getCompound("Item");
        try {
            actor.item=ItemTransfer.original(item).toString();
        } catch (Exception unsupported) {
            // A modded stack can still reload its original native payload.
        }
    }

    static Entity project(ServerLevel world,WorldObjects.Actor actor,ActorArrowAnchor.Terrain terrain) throws Exception {
        return ActorRidingTrees.project(actor,Nexus.VERSION,record->projectNode(world,record,terrain),
                (rider,mount)->rider.startRiding(mount,true),root-> {
                    CompoundTag tag=new CompoundTag();
                    return root.save(tag)?tag.toString():null;
                },ZoneTicketManager.hasZone(world));
    }

    private static Entity projectNode(ServerLevel world,WorldObjects.Actor actor,ActorArrowAnchor.Terrain terrain) throws Exception {
        ActorNbt view=new ActorNbt(actor,Nexus.VERSION,terrain,(raw,allowUnavailable)-> {
            CompoundTag stack=ItemTransfer.decode(TagParser.parseTag(raw),ItemTransfer.destination(world));
            if(!allowUnavailable&&ItemTransfer.ID.equals(stack.getString("id")))
                throw new IOException("Native actor slot or trade requires its original item");
            return stack.toString();
        },NativeStates::vehicleDisplay);
        CompoundTag tag=TagParser.parseTag(view.input());
        boolean potion=NativeProjectileItems.thrownPotion(actor);
        boolean throwable=NativeThrownProjectile.applies(actor);
        if (potion) NativeProjectileItems.apply(actor,view,tag);
        else if (throwable) NativeThrownProjectile.prepare(world,actor,view,tag);
        else if (view.item!=null && !Nexus.VERSION.equals(actor.version))
            tag.put("Item",ItemTransfer.decode(TagParser.parseTag(view.item), ItemTransfer.destination(world)));
        else if ("minecraft:item".equals(actor.type) && ItemTransfer.requiresPlacementValidation(tag.getCompound("Item")))
            tag.put("Item",ItemTransfer.decode(tag.getCompound("Item"), ItemTransfer.destination(world)));
        UUID id=UUID.fromString(actor.uuid);
        tag.remove("UUID"); tag.remove("UUIDMost"); tag.remove("UUIDLeast");
        tag.putUUID("UUID",id);
        tag.putString("id",WorldObjects.localType(actor,Nexus.VERSION));
        NativeEnderDragon.verifyInput(view,tag);
        NativeDragonFireball.verifyInput(view,tag);
        Entity fresh=EntityType.loadEntityRecursive(tag,world,e->e);
        if (fresh==null || fresh instanceof net.minecraft.world.entity.player.Player || !id.equals(fresh.getUUID())) return null;
        // Loading the synchronized command invokes setCommand and resets the saved count.
        if (fresh instanceof net.minecraft.world.entity.vehicle.MinecartCommandBlock && tag.contains("SuccessCount",Tag.TAG_INT))
            ((net.minecraft.world.entity.vehicle.MinecartCommandBlock)fresh).getCommandBlock().setSuccessCount(tag.getInt("SuccessCount"));
        CompoundTag again=new CompoundTag();
        if (!fresh.save(again)) return null;
        if (potion) NativeProjectileItems.verify(fresh,tag);
        if (throwable) NativeThrownProjectile.verifyAndBind(view,fresh,tag,again);
        if (NativeExperienceOrb.applies(actor)) NativeExperienceOrb.verify(view,fresh,again);
        NativeDroppedItem.verify(actor,fresh,tag,again);
        verifyCloudParticle(view,fresh,tag,again);
        if (!Nexus.preservesNbt(tag,again)) {
            CompoundTag required=TagParser.parseTag(view.expected(tag.toString(),again.toString(),NativeZombieSpeed.read(fresh)));
            if (!Nexus.preservesNbt(required,again)) {
                return null;
            }
        }
        NativeArrowAnchors.install(view,fresh,tag,again);
        NativeEnderDragon.install(view,fresh);
        NativeDragonFireball.install(view,fresh,tag,again);
        String retained=view.remainder();
        if (retained!=null) fresh.getPersistentData().putString(ActorNbt.CARRY,retained);
        return fresh;
    }

    static void verifyCloudParticle(ActorNbt view, Entity cloud, CompoundTag expected, CompoundTag observed)
            throws Exception {
        NativeCloudParticles.verifyBlockOption(view, cloud, expected, observed,
                reader -> ParticleArgument.readParticle(reader, BuiltInRegistries.PARTICLE_TYPE.asLookup()));
    }

    static List<Entity> projected(ServerLevel world,WorldObjects objects,ChunkKey key,
            NativeArrowAnchors.Deferred deferred,NativeArrowAnchors.TerrainLookup terrain) throws Exception {
        List<WorldObjects.Actor> page=objects.actors(key);
        if (page==null) return null;
        List<Entity> live=new ArrayList<>();
        List<WorldObjects.Actor> hidden=new ArrayList<>();
        for(WorldObjects.Actor actor:page) {
            Entity entity;
            try { entity=deferred.project(actor,key,terrain,(record,admitted)->project(world,record,admitted)); }
            catch (Exception incompatible) { entity=null; }
            if (entity==null) hidden.add(actor); else live.add(entity);
        }
        objects.suspendActors(key,hidden);
        objects.projectedActors.add(key);
        if (!page.isEmpty()) objects.activeActors.add(key);
        return live;
    }

    static List<WorldObjects.Actor> captured(Iterable<?> entities) throws Exception {
        List<WorldObjects.Actor> result=new ArrayList<>();
        for(Object entity:entities) {
            WorldObjects.Actor actor=capture((Entity)entity);
            if (actor!=null) result.add(actor);
        }
        return result;
    }

    static ChunkKey location(Entity entity) {
        return ChunkKey.at(entity.getX(),entity.getZ());
    }
    static void captureLoaded(ServerLevel world,WorldObjects objects,ChunkStore.Lease lease,Collection<ChunkKey> loaded) throws Exception {
        Map<ChunkKey,List<WorldObjects.Actor>> regions=new LinkedHashMap<>();
        for(Object item:world.getAllEntities()) {
            Entity entity=(Entity)item;
            if (entity.isRemoved()) continue;
            ChunkKey key=location(entity);
            if (!owns(world,lease,key)) continue;
            WorldObjects.Actor actor=capture(entity);
            if(actor!=null) regions.computeIfAbsent(key,k->new ArrayList<>()).add(actor);
        }
        for(ChunkKey key:loaded) if (!objects.actorCoverage.contains(key)) regions.computeIfAbsent(key,k->new ArrayList<>());
        for(ChunkKey key:new ArrayList<>(objects.activeActors)) regions.computeIfAbsent(key,k->new ArrayList<>());
        for(Map.Entry<ChunkKey,List<WorldObjects.Actor>> region:regions.entrySet()) {
            ChunkKey key=region.getKey();
            if (!owns(world,lease,key) || !world.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong(key.x,key.z))) continue;
            objects.actors(key,region.getValue(),lease);
            objects.actorCoverage.add(key);
        }
    }

    private static boolean owns(ServerLevel world, ChunkStore.Lease lease, ChunkKey key) {
        return lease.scopeId == null || ZoneTicketManager.canTick(world, net.minecraft.world.level.ChunkPos.asLong(key.x,key.z));
    }

    private static boolean sameNativeState(Entity live,Entity restored) {
        CompoundTag before=new CompoundTag(), after=new CompoundTag();
        if (!live.save(before) || !restored.save(after) || !before.equals(after)
                || !NativeEnderDragon.sameState(live,restored) || !NativeExperienceOrb.sameState(live,restored)
                || !NativeEnderPearl.samePortalState(live,restored)) return false;
        return true;
    }

    static void reconcileActors(ServerLevel world,WorldObjects objects,Collection<ChunkKey> loaded,
            NativeArrowAnchors.Deferred deferred,NativeArrowAnchors.TerrainLookup terrain) throws Exception {
        Map<ChunkKey,List<Entity>> existing=new HashMap<>();
        for(Object item:world.getAllEntities()) {
            Entity entity=(Entity)item;
            if (!entity.isRemoved() && !(entity instanceof net.minecraft.world.entity.player.Player) && !entity.isPassenger())
                existing.computeIfAbsent(location(entity),k->new ArrayList<>()).add(entity);
        }
        Set<ChunkKey> regions=new LinkedHashSet<>(loaded);
        regions.addAll(existing.keySet());
        regions.removeIf(key -> !world.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong(key.x,key.z)));
        regions.removeAll(objects.projectedActors);
        if (regions.isEmpty()) return;
        WorldObjects.ActorChanges<Entity> changes=new WorldObjects.ActorChanges<>();
        for (ChunkKey key:objects.recordedActors(regions)) {
            changes.compare(existing.getOrDefault(key,Collections.emptyList()),projected(world,objects,key,deferred,terrain),
                    Entity::getUUID,NativeDynamics::sameNativeState);
        }
        for (Entity entity:changes.remove) entity.getSelfAndPassengers().forEach(Entity::discard);
        for (Entity entity:changes.add) {
            if (!world.tryAddFreshEntityWithPassengers(entity)) throw new IOException("Failed to restore entity "+entity.getUUID());
        }
    }
}
