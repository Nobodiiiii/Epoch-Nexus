package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.util.*;
import java.io.IOException;
import net.minecraft.commands.arguments.ParticleArgument;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.nbt.*;

/** Captures roots once, preserving nested passengers in the source NBT. */
final class NativeDynamics {
    static WorldObjects.Actor capture(Entity entity) throws Exception {
        if (entity instanceof net.minecraft.world.entity.player.Player || entity.isPassenger() || ModernTerrain.retained(entity)) return null;
        CompoundTag tag=new CompoundTag();
        if (!saveNativeState(entity,tag)) return null;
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

    /** A proof is valid only for the exact actor tree registered in this native world. */
    static final class Evidence {
        private static final int BUDGET=16*1024*1024;
        private static final class Entry {
            final WorldObjects.Actor actor;
            final java.lang.ref.WeakReference<Entity> live;
            final byte[] nativeTag;
            final int size;
            Entry(WorldObjects.Actor actor,Entity live,byte[] tag,int size) {
                this.actor=actor; this.live=new java.lang.ref.WeakReference<>(live); nativeTag=tag; this.size=size;
            }
        }
        final Map<UUID,Entry> actors=new LinkedHashMap<>();
        int retained,opaqueHits;
        final Set<ChunkKey> untouchedOpaquePages=java.util.concurrent.ConcurrentHashMap.newKeySet();
        private Object registry,resources;
        private void profile(ServerLevel world) {
            if(registry!=world.registryAccess() || resources!=world.getServer().getResourceManager()) {
                registry=world.registryAccess();resources=world.getServer().getResourceManager();
                actors.clear();retained=0;
            }
        }
        private boolean sameRecord(WorldObjects.Actor before,WorldObjects.Actor actor) {
            return Objects.equals(before.uuid,actor.uuid) && Objects.equals(before.type,actor.type)
                    && Objects.equals(before.version,actor.version) && Objects.equals(before.source,actor.source)
                    && Objects.equals(before.payload,actor.payload) && Objects.equals(before.item,actor.item)
                    && Objects.equals(before.portableItems,actor.portableItems)
                    && Objects.equals(before.portableVehicleDisplay,actor.portableVehicleDisplay)
                    && Objects.equals(before.ridingNodes,actor.ridingNodes)
                    && Objects.equals(before.particle,actor.particle) && Objects.equals(before.arrowAnchor,actor.arrowAnchor)
                    && Objects.equals(before.dragonState,actor.dragonState) && Objects.equals(before.fireballState,actor.fireballState)
                    && Objects.equals(before.fireballOrigin,actor.fireballOrigin) && Objects.equals(before.throwableState,actor.throwableState)
                    && Objects.equals(before.experienceState,actor.experienceState) && Objects.equals(before.experienceImpact,actor.experienceImpact)
                    && Objects.equals(before.eggOrigin,actor.eggOrigin) && Objects.equals(before.pearlArrival,actor.pearlArrival)
                    && Objects.equals(before.pearlOwner,actor.pearlOwner) && Objects.equals(before.pearlMiteOrigin,actor.pearlMiteOrigin);
        }
        boolean knownOpaque(ServerLevel world,WorldObjects.Actor actor) {
            if (actor.arrowAnchor != null || DragonActorState.isDragon(actor.type)) return false;
            profile(world);
            UUID id=UUID.fromString(actor.uuid);
            Entry old=actors.get(id);
            if(old==null || old.nativeTag!=null || !sameRecord(old.actor,actor) || world.getEntity(id)!=null) return false;
            opaqueHits++;return true;
        }
        private byte[] bytes(CompoundTag tag) throws IOException {
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            NbtIo.write(tag,new java.io.DataOutputStream(bytes)); return bytes.toByteArray();
        }
        private static int length(String value) { return value==null ? 0 : value.length(); }
        void remember(WorldObjects.Actor actor,Entity live,CompoundTag nativeTag) throws IOException {
            // These actors require terrain or live controller evidence beyond the native saved tag.
            if (actor.arrowAnchor != null || DragonActorState.isDragon(actor.type)) return;
            byte[] tag=nativeTag==null?null:bytes(nativeTag);
            long size=(tag==null?0:tag.length)+2L*(length(actor.payload)+length(actor.item)+length(actor.portableItems)+length(actor.particle)
                    +length(actor.portableVehicleDisplay)+length(actor.ridingNodes)
                    +length(actor.arrowAnchor)+length(actor.fireballState)+length(actor.fireballOrigin)+length(actor.throwableState)
                    +length(actor.experienceState)+length(actor.experienceImpact)+length(actor.eggOrigin)
                    +length(actor.pearlArrival)+length(actor.pearlOwner)+length(actor.pearlMiteOrigin)
                    +length(actor.type)+length(actor.uuid)+length(actor.version)+length(actor.source))+256;
            UUID id=UUID.fromString(actor.uuid);
            Entry old=actors.remove(id); if(old!=null) retained-=old.size;
            if(size>BUDGET) return;
            while(actors.size()>=2048 || retained+size>BUDGET) {
                Iterator<Entry> entries=actors.values().iterator();
                retained-=entries.next().size; entries.remove();
            }
            actors.put(id,new Entry(actor,live,tag,(int)size));
            retained+=(int)size;
        }
        boolean unchanged(ServerLevel world,WorldObjects.Actor actor,Entity live) throws IOException {
            if (actor.arrowAnchor != null || DragonActorState.isDragon(actor.type) || NativeExperienceOrb.applies(actor)
                    || NativeEnderPearl.stock(live)) return false;
            profile(world);
            Entry proof=actors.get(live.getUUID());
            if(proof==null || proof.live.get()!=live || live.isRemoved() || live.isPassenger()) return false;
            WorldObjects.Actor before=proof.actor;
            if(!sameRecord(before,actor)) return false;
            if(!live.getSelfAndPassengers().allMatch(member->world.getEntity(member.getUUID())==member)) return false;
            CompoundTag actual=new CompoundTag();
            return saveNativeState(live,actual) && Arrays.equals(proof.nativeTag,bytes(actual));
        }
    }

    static Entity project(ServerLevel world,WorldObjects.Actor actor,Evidence proof,ActorArrowAnchor.Terrain terrain) throws Exception {
        if(proof!=null && proof.knownOpaque(world,actor)) return null;
        Entity fresh=ActorRidingTrees.project(actor,Nexus.VERSION,record->decode(world,record,record==actor?proof:null,terrain),
                (rider,mount)->rider.startRiding(mount,true),root-> {
                    CompoundTag tag=new CompoundTag();
                    return saveNativeState(root,tag)?tag.toString():null;
                },ZoneTicketManager.hasZone(world));
        if(fresh==null && proof!=null) proof.remember(actor,null,null);
        return fresh;
    }

    private static Entity decode(ServerLevel world,WorldObjects.Actor actor,Evidence proof,ActorArrowAnchor.Terrain terrain) throws Exception {
        ActorNbt view=new ActorNbt(actor,Nexus.VERSION,terrain,(raw,allowUnavailable)-> {
            var item=ModernItems.project(TagParser.parseTag(raw),ItemTransfer.destination(world));
            return (allowUnavailable ? item.value() : item.requireNative()).toString();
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
        if (!saveNativeState(fresh,again)) return null;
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
        if(proof!=null) { if(retained!=null) saveNativeState(fresh,again); proof.remember(actor,fresh,again); }
        return fresh;
    }

    static void verifyCloudParticle(ActorNbt view, Entity cloud, CompoundTag expected, CompoundTag observed)
            throws Exception {
        NativeCloudParticles.verifyBlockOption(view, cloud, expected, observed, ParticleArgument::readParticle);
        NativeCloudParticles.verifyItemOption(view, cloud, expected, observed, ParticleArgument::readParticle);
    }

    static boolean saveNativeState(Entity entity, CompoundTag tag) {
        if (!entity.save(tag)) return false;
        NativeCloudParticles.captureItemOption(entity, tag);
        return true;
    }

    static List<Entity> projected(ServerLevel world,WorldObjects objects,ChunkKey key,Evidence proof,
            NativeArrowAnchors.Deferred deferred,NativeArrowAnchors.TerrainLookup terrain) throws Exception {
        List<WorldObjects.Actor> page=objects.actors(key);
        if (page==null) return null;
        List<Entity> live=new ArrayList<>();
        List<WorldObjects.Actor> hidden=new ArrayList<>();
        for(WorldObjects.Actor actor:page) {
            Entity entity;
            try { entity=deferred.project(actor,key,terrain,(record,admitted)->project(world,record,proof,admitted)); }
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
    static void captureLoaded(ServerLevel world,WorldObjects objects,ChunkStore.Lease lease,Collection<ChunkKey> loaded,Evidence proof) throws Exception {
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
            writeActors(objects,proof,key,region.getValue(),lease);
            objects.actorCoverage.add(key);
        }
    }

    private static boolean owns(ServerLevel world, ChunkStore.Lease lease, ChunkKey key) {
        return lease.scopeId == null || ZoneTicketManager.canTick(world, net.minecraft.world.level.ChunkPos.asLong(key.x,key.z));
    }

    static void writeActors(WorldObjects objects,Evidence proof,ChunkKey key,List<WorldObjects.Actor> live,ChunkStore.Lease lease) throws IOException {
        // This final-basis page contained only suspended opaque payloads. Neither membership nor NBT
        // can change locally while no native root exists. Any intervening nonempty publication invalidates it.
        if(live.isEmpty() && proof.untouchedOpaquePages.contains(key)) return;
        proof.untouchedOpaquePages.remove(key);
        objects.actors(key,live,lease);
    }

    static void reconcileActors(ServerLevel world,WorldObjects objects,Collection<ChunkKey> loaded,Evidence proof,
            NativeArrowAnchors.Deferred deferred,NativeArrowAnchors.TerrainLookup terrain) throws Exception {
        Map<ChunkKey,Map<UUID,Entity>> existing=new HashMap<>();
        for(Entity entity:world.getAllEntities()) {
            if(!(entity instanceof net.minecraft.world.entity.player.Player) && !entity.isPassenger() && !entity.isRemoved()
                    && !ModernTerrain.retained(entity))
                existing.computeIfAbsent(location(entity),unused->new HashMap<>()).put(entity.getUUID(),entity);
        }
        Set<ChunkKey> regions=new LinkedHashSet<>(loaded);
        regions.addAll(existing.keySet());
        regions.removeAll(objects.projectedActors);
        regions.removeIf(key->!world.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong(key.x,key.z)));
        if(regions.isEmpty()) return;
        List<Entity> remove=new ArrayList<>(), add=new ArrayList<>();
        int reused=0;
        for(ChunkKey key:objects.recordedActors(regions)) {
            if(!world.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong(key.x,key.z))) continue;
            List<WorldObjects.Actor> page=objects.actors(key);
            if(page==null) continue;
            Map<UUID,Entity> nativeRoots=existing.getOrDefault(key,Collections.emptyMap());
            List<WorldObjects.Actor> hidden=new ArrayList<>();
            for(WorldObjects.Actor actor:page) {
                UUID id;
                try { id=UUID.fromString(actor.uuid); }
                catch(RuntimeException invalid) { hidden.add(actor); continue; }
                Entity live=nativeRoots.get(id);
                Entity present = world.getEntity(id);
                if (present != null && ModernTerrain.retained(present.getRootVehicle())) continue;
                if(live!=null && proof!=null && proof.unchanged(world,actor,live)) {
                    nativeRoots.remove(id); reused++; continue;
                }
                Entity restored;
                try { restored=deferred.project(actor,key,terrain,(record,admitted)->project(world,record,proof,admitted)); }
                catch(Exception unsupported) { restored=null; }
                if(restored==null) hidden.add(actor); else add.add(restored);
            }
            remove.addAll(nativeRoots.values());
            objects.suspendActors(key,hidden); objects.projectedActors.add(key);
            if(proof!=null && !page.isEmpty() && hidden.size()==page.size()
                    && hidden.stream().noneMatch(actor->actor.arrowAnchor!=null)) proof.untouchedOpaquePages.add(key);
            if(!page.isEmpty()) objects.activeActors.add(key);
            objects.actorCoverage.add(key);
        }
        // Remove old memberships across *all* authoritative pages before registering a moved UUID.
        for(Entity root:remove) root.getSelfAndPassengers().forEach(Entity::discard);
        for(Entity root:add)
            if(!world.tryAddFreshEntityWithPassengers(root)) throw new IOException("Failed to restore entity "+root.getUUID());
        if(proof!=null && world==world.getServer().overworld()) {
            Nexus.bridge().diagnostics.put("hotOpaqueActorHits",proof.opaqueHits);
            Nexus.bridge().diagnostics.put("hotReusedActors",reused);
            Nexus.bridge().diagnostics.put("hotAddedActors",add.size());
            Nexus.bridge().diagnostics.put("hotRemovedActors",remove.size());
        }
    }
}
