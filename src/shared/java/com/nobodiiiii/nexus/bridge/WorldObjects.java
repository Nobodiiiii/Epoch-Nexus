package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import java.io.IOException;
import java.util.*;

/** Native adapters own instantiation. Opaque records keep their source payload while a target cannot simulate them. */
public final class WorldObjects {
    public static final class Actor {
        public String uuid, type, version, source, payload, item, particle, arrowAnchor, dragonState, fireballState, fireballOrigin, throwableState;
        public String experienceState, experienceImpact;
        public String chickenState, eggOrigin;
        public String pearlArrival,pearlOwner,pearlMiteOrigin,pearlDeathOrigin;
        public String portableItems;
        public String portableVehicleDisplay;
        public String ridingNodes;
    }

    /** Plan resident pages together so moved UUIDs are unregistered before any additions. */
    public static final class ActorChanges<E> {
        public final List<E> remove=new ArrayList<>(), add=new ArrayList<>();

        public void compare(List<E> current,List<E> desired,java.util.function.Function<E,UUID> identity,
                            java.util.function.BiPredicate<E,E> sameNativeState) {
            if (desired==null) return; // No authoritative page. An explicitly saved empty page does remove its roots.
            Map<UUID,E> remaining=new LinkedHashMap<>();
            for (E entity:current) remaining.put(identity.apply(entity),entity);
            for (E restored:desired) {
                UUID id=identity.apply(restored);
                E live=remaining.get(id);
                if (live!=null && sameNativeState.test(live,restored)) remaining.remove(id);
                else add.add(restored);
            }
            remove.addAll(remaining.values());
        }
    }

    public static final class Tick {
        public String type, domain;
        public int x,y,z,priority;
        public long due, order;
    }
    private static final Map<String,String> LEGACY = new HashMap<>();
    static {
        String[][] pairs={{"Item","item"},{"Pig","pig"},{"Sheep","sheep"},{"Cow","cow"},{"Chicken","chicken"},
            {"Villager","villager"},{"Zombie","zombie"},{"Skeleton","skeleton"},{"Creeper","creeper"},
            {"MinecartRideable","minecart"},{"MinecartChest","chest_minecart"},{"MinecartFurnace","furnace_minecart"},
            {"PigZombie","zombified_piglin"},{"EntityHorse","horse"},{"XPOrb","experience_orb"},
            {"Spider","spider"},{"CaveSpider","cave_spider"},{"Squid","squid"},{"Wolf","wolf"},{"Bat","bat"},
            {"Ghast","ghast"},{"Blaze","blaze"},{"LavaSlime","magma_cube"},{"Slime","slime"},{"Witch","witch"},
            {"Silverfish","silverfish"},{"Enderman","enderman"},{"MushroomCow","mooshroom"},{"Ozelot","ocelot"},
            {"SnowMan","snow_golem"},{"VillagerGolem","iron_golem"},{"Giant","giant"},{"WitherBoss","wither"},
            {"EnderDragon","ender_dragon"},{"Arrow","arrow"},{"Snowball","snowball"},{"Painting","painting"},
            {"ItemFrame","item_frame"},{"LeashKnot","leash_knot"},{"Boat","boat"},{"PrimedTnt","tnt"},
            {"Fireball","fireball"},{"SmallFireball","small_fireball"},{"WitherSkull","wither_skull"},
            {"ThrownEnderpearl","ender_pearl"},{"ThrownPotion","potion"},{"ThrownExpBottle","experience_bottle"},
            {"EyeOfEnderSignal","eye_of_ender"},{"FireworksRocketEntity","firework_rocket"},{"FallingSand","falling_block"},
            {"EnderCrystal","end_crystal"},{"MinecartTNT","tnt_minecart"},{"MinecartHopper","hopper_minecart"},
            {"MinecartSpawner","spawner_minecart"},{"MinecartCommandBlock","command_block_minecart"}};
        for(String[] pair:pairs) LEGACY.put(pair[0],"minecraft:"+pair[1]);
    }
    private static final String[][] FLATTENED_TYPES={
        {"xp_orb","experience_orb"},{"xp_bottle","experience_bottle"},{"zombie_pigman","zombified_piglin"},
        {"snowman","snow_golem"},{"villager_golem","iron_golem"},{"eye_of_ender_signal","eye_of_ender"},
        {"ender_crystal","end_crystal"},{"fireworks_rocket","firework_rocket"},
        {"evocation_illager","evoker"},{"vindication_illager","vindicator"},{"illusion_illager","illusioner"},
        {"evocation_fangs","evoker_fangs"},{"commandblock_minecart","command_block_minecart"}
    };
    public static String canonicalType(String id,String version) {
        if ("1.7.10".equals(version)) return LEGACY.getOrDefault(id,id);
        if ("1.12.2".equals(version)) for(String[] name:FLATTENED_TYPES)
            if(id.equals("minecraft:"+name[0])) return "minecraft:"+name[1];
        return id;
    }
    public static String canonicalType(Actor actor,SnbtFields nativeTag) throws IOException {
        return ActorLifePayloads.canonicalType(canonicalType(actor.type,actor.version),actor.version,nativeTag);
    }
    public static String localType(Actor actor,String target) throws IOException {
        String type=canonicalType(actor.type,actor.version);
        if (!target.equals(actor.version) && ActorLifePayloads.splitSource(type,actor.version) && actor.payload!=null)
            type=canonicalType(actor,SnbtFields.parse(actor.payload));
        String merged=ActorLifePayloads.mergedType(type,target);
        if (merged!=null) return merged;
        if ("1.7.10".equals(target)) for(Map.Entry<String,String> entry:LEGACY.entrySet())
            if(entry.getValue().equals(type)) return entry.getKey();
        if ("1.12.2".equals(target)) for(String[] name:FLATTENED_TYPES)
            if(type.equals("minecraft:"+name[1])) return "minecraft:"+name[0];
        return type;
    }
    public final Set<ChunkKey> tickCoverage = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public final Set<ChunkKey> projectedActors = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public final Set<ChunkKey> actorCoverage = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public final Set<ChunkKey> activeActors = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public final Set<ChunkKey> activeTicks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private ChunkStore store;
    private final Map<ChunkKey,Set<String>> suspended = new HashMap<>();
    private final Map<ChunkKey,List<Tick>> suspendedTicks = new HashMap<>();
    private final LinkedHashMap<String,JsonObject> pending = new LinkedHashMap<>();
    private ChunkStore.Lease pendingLease;
    private final Map<ChunkKey,JsonArray> frozenPages=new HashMap<>();
    private long bytes;

    public WorldObjects(ChunkStore store) { this.store=store; }

    synchronized void rebind(ChunkStore next) throws IOException {
        if (!pending.isEmpty()) throw new IOException("Persist the old object pages before changing scope");
        if (!store.worldId().equals(next.worldId()) || !store.dimension().equals(next.dimension()))
            throw new IOException("Object pages cannot move to a different native projection");
        store = next;
        clearPrefetch();
    }

    private final Map<ChunkKey,List<Actor>> frozenActors=new HashMap<>();

    /** One dimension in one mounted native world. Exact UUID/revision vectors are verified by SQLite. */
    public static final class ActorPages {
        private static final class Page {
            final JsonElement view;
            final List<Actor> actors;
            final int size;
            final Map<String,Long> revisions=new HashMap<>();
            final Map<String,Actor> byUuid=new HashMap<>();
            Page(JsonElement view,JsonElement data,Page base) throws IOException {
                this.view=view;
                if(!view.isJsonArray()) {
                    if(!view.isJsonPrimitive() || view.getAsInt()!=-1 || !data.isJsonNull())
                        throw new IOException("Invalid absent frozen actor page");
                    actors=null;size=128;return;
                }
                boolean delta=data.isJsonObject();
                if(delta && (base==null || base.actors==null)) throw new IOException("Missing frozen actor base");
                JsonArray records=delta?data.getAsJsonObject().getAsJsonArray("delta"):data.getAsJsonArray();
                Map<String,Actor> supplied=new HashMap<>();
                for(JsonElement element:records) {
                    Actor actor=ChunkStore.JSON.fromJson(element,Actor.class);
                    String id=UUID.fromString(actor.uuid).toString();
                    if(supplied.put(id,actor)!=null) throw new IOException("Duplicate frozen actor");
                }
                actors=new ArrayList<>(view.getAsJsonArray().size());
                long weight=256;
                for(JsonElement item:view.getAsJsonArray()) {
                    JsonArray row=item.getAsJsonArray();
                    String id=row.get(0).getAsString(); long rev=row.get(1).getAsLong();
                    if(revisions.put(id,rev)!=null) throw new IOException("Duplicate frozen actor revision");
                    Actor actor;
                    if(delta && Long.valueOf(rev).equals(base.revisions.get(id))) {
                        if(supplied.containsKey(id)) throw new IOException("Unexpected frozen actor replacement");
                        actor=base.byUuid.get(id);
                    } else actor=supplied.remove(id);
                    if(actor==null) throw new IOException("Missing actor in frozen page");
                    byUuid.put(id,actor);actors.add(actor);
                    weight+=640L+2L*(length(actor.payload)+length(actor.item)+length(actor.portableItems)+length(actor.portableVehicleDisplay)+length(actor.ridingNodes)+length(actor.particle)+length(actor.arrowAnchor)+length(actor.dragonState)
                            +length(actor.fireballState)+length(actor.fireballOrigin)+length(actor.throwableState)+length(actor.version)
                            +length(actor.experienceState)+length(actor.experienceImpact)+length(actor.chickenState)+length(actor.eggOrigin)
                            +length(actor.pearlArrival)+length(actor.pearlOwner)+length(actor.pearlMiteOrigin)
                            +length(actor.source)+length(actor.type)+length(actor.uuid));
                }
                if(!supplied.isEmpty()) throw new IOException("Unexpected actor outside frozen page");
                size=(int)Math.min(Integer.MAX_VALUE,weight);
            }
            private static int length(String value) {return value==null?0:value.length();}
        }
        private final Map<ChunkKey,Page> pages=new LinkedHashMap<>();
        private int bytes;
        private Page keep(ChunkKey key,Page page) {
            Page old=pages.remove(key);
            if(old!=null) bytes-=old.size;
            if(page.size<=0 || page.size>16*1024*1024) return page;
            while(pages.size()>=4096 || bytes+page.size>16*1024*1024) {
                Iterator<Page> it=pages.values().iterator(); bytes-=it.next().size; it.remove();
            }
            pages.put(key,page);bytes+=page.size;return page;
        }
    }

    public synchronized void prefetch(Collection<ChunkKey> selected) throws IOException {
        fetch(selected,null,null,false);
    }
    public synchronized void prefetch(Collection<ChunkKey> selected,Set<ChunkKey> registered,ActorPages cache) throws IOException {
        fetch(selected,registered,cache,false);
    }
    public synchronized void warmActorPages(Collection<ChunkKey> selected,ActorPages cache) throws IOException {
        fetch(selected,new HashSet<>(selected),cache,true);
    }

    private void fetch(Collection<ChunkKey> selected,Set<ChunkKey> registered,ActorPages cache,boolean warm) throws IOException {
        if(!warm) clearPrefetch();
        List<ChunkKey> keys=new ArrayList<>(selected);
        int remaining=16*1024*1024;
        JsonObject args=store.at(new ChunkKey(0,0));
        for(int start=0;start<keys.size() && remaining>0;start+=128){
            int end=Math.min(start+128,keys.size());
            JsonArray coords=new JsonArray(),domains=new JsonArray(),known=new JsonArray();
            List<ActorPages.Page> submitted=new ArrayList<>();
            for(int i=start;i<end;i++) {
                ChunkKey key=keys.get(i);
                coords.add(ChunkStore.JSON.toJsonTree(new int[]{key.x,key.z}));
                if(registered!=null) domains.add(new JsonPrimitive(warm?1:registered.contains(key)?3:2));
                if(cache!=null) {
                    ActorPages.Page earlier=registered.contains(key)?cache.pages.get(key):null;
                    submitted.add(earlier); known.add(earlier==null?JsonNull.INSTANCE:earlier.view);
                }
            }
            if(registered!=null) args.add("domains",domains);
            if(cache!=null) { args.add("knownActors",known); args.addProperty("actorDelta",true); }
            args.add("keys",coords);args.addProperty("budget",Math.min(remaining,8*1024*1024));
            JsonObject batch=store.call("getObjectPages",args).getAsJsonObject();
            args.add("expectedHead",batch.get("head"));args.add("expectedEpoch",batch.get("epoch"));
            JsonArray rows=batch.getAsJsonArray("rows"),views=batch.getAsJsonArray("actorViews");
            if(rows.size()!=end-start || views!=null && views.size()!=rows.size()) throw new IOException("Incomplete frozen object page batch");
            for(int i=start;i<end;i++) {
                JsonElement row=rows.get(i-start);
                if(row.isJsonNull()) continue;
                ChunkKey key=keys.get(i);
                JsonArray pair=row.getAsJsonArray();
                JsonElement actor=pair.get(0);
                if(registered!=null && !registered.contains(key)) actor=new JsonPrimitive(false);
                else if(cache!=null && views!=null && !views.get(i-start).isJsonNull()) {
                    JsonElement view=views.get(i-start);
                    ActorPages.Page page;
                    if(actor.isJsonPrimitive()) {
                        page=submitted.get(i-start);
                        if(!"reuse".equals(actor.getAsString()) || page==null || !page.view.equals(view))
                            throw new IOException("Unverified frozen actor page reuse");
                    } else page=cache.keep(key,new ActorPages.Page(view,actor,submitted.get(i-start)));
                    if(!warm) frozenActors.put(key,page.actors);
                    actor=page.actors==null?JsonNull.INSTANCE:new JsonArray();
                }
                if(!warm) {
                    JsonArray admitted=new JsonArray();admitted.add(actor);admitted.add(pair.get(1));
                    frozenPages.put(key,admitted);
                }
            }
            remaining-=batch.get("bytes").getAsInt();
        }
    }
    public synchronized void clearPrefetch(){frozenActors.clear();frozenPages.clear();}
    private static int pageIndex(String kind){return "actors".equals(kind)?0:1;}
    private synchronized JsonElement read(ChunkKey key,String kind) throws IOException {
        JsonObject pendingPage=pending.get(kind+key);
        if (pendingPage!=null) {
            if (pendingPage.has("keepActors")) return pendingActors(key,pendingPage);
            return pendingPage.get("records");
        }
        JsonArray pair=frozenPages.get(key);
        if(pair!=null && !pair.get(pageIndex(kind)).isJsonPrimitive()) return pair.get(pageIndex(kind));
        JsonObject args=store.at(key); args.addProperty("kind",kind);
        return store.call("getPage",args);
    }

    private JsonArray pendingActors(ChunkKey key,JsonObject page) throws IOException {
        JsonArray live=page.getAsJsonArray("records");
        Set<String> keep=new HashSet<>();
        for(JsonElement id:page.getAsJsonArray("keepActors")) keep.add(id.getAsString());
        for(JsonObject queued:pending.values()) {
            if(!"actors".equals(queued.get("kind").getAsString())) continue;
            for(JsonElement actor:queued.getAsJsonArray("records")) keep.remove(actor.getAsJsonObject().get("uuid").getAsString());
        }
        if(keep.isEmpty()) return live;
        JsonObject args=store.at(key); args.addProperty("kind","actors");
        JsonElement current=store.call("getPage",args);
        if(current.isJsonNull()) return live;
        JsonArray combined=new JsonArray(); combined.addAll(live);
        for(JsonElement actor:current.getAsJsonArray()) {
            if(keep.contains(actor.getAsJsonObject().get("uuid").getAsString())) combined.add(actor);
        }
        return combined;
    }
    public Set<ChunkKey> recordedActors(Collection<ChunkKey> selected) throws IOException {
        return recorded("actors",selected);
    }

    /** The service checks actor membership and the canonical cell under one read transaction. */
    public ActorArrowAnchor.Terrain arrowTerrain(ChunkKey key,long revision,ActorArrowAnchor.Terrain nativeTerrain) {
        return (actor,anchor)->{
            if (revision<=0 || !anchor.belongsTo(key)) return null;
            ActorArrowAnchor.Cell cell=nativeTerrain.at(actor,anchor);
            if (cell==null) return null;
            JsonObject args=store.at(key);
            args.addProperty("revision",revision);
            args.addProperty("blockX",anchor.x); args.addProperty("blockY",anchor.y); args.addProperty("blockZ",anchor.z);
            args.add("actor",ChunkStore.JSON.toJsonTree(actor));
            JsonElement canonical=store.call("arrowAnchorState",args);
            return !canonical.isJsonNull() && ActorArrowAnchor.sameState(canonical.getAsString(),cell.canonicalState)
                    ? cell : null;
        };
    }

    /** The current writer and conduit column must still own the deferred selector. */
    public Set<ChunkKey> recordedTicks(Collection<ChunkKey> selected) throws IOException {
        return recorded("ticks",selected);
    }
    private synchronized Set<ChunkKey> recorded(String kind,Collection<ChunkKey> selected) throws IOException {
        JsonObject args=store.at(new ChunkKey(0,0)); args.addProperty("kind",kind);
        JsonArray keys=new JsonArray();
        Set<ChunkKey> found=new LinkedHashSet<>();
        for(ChunkKey key:selected){
            JsonArray pair=frozenPages.get(key);
            if(pair==null || pair.get(pageIndex(kind)).isJsonPrimitive())keys.add(ChunkStore.JSON.toJsonTree(new int[]{key.x,key.z}));
            else if(!pair.get(pageIndex(kind)).isJsonNull())found.add(key);
        }
        if(keys.size()==0)return found;
        args.add("keys",keys);
        for(JsonElement row:store.call("recordedPages",args).getAsJsonArray())
            found.add(new ChunkKey(row.getAsJsonArray().get(0).getAsInt(),row.getAsJsonArray().get(1).getAsInt()));
        return found;
    }
    public synchronized List<Actor> actors(ChunkKey key) throws IOException {
        if(!pending.containsKey("actors"+key) && frozenActors.containsKey(key)) return frozenActors.get(key);
        JsonElement data=read(key,"actors");
        return data.isJsonNull()?null:Arrays.asList(ChunkStore.JSON.fromJson(data,Actor[].class));
    }
    public List<Tick> ticks(ChunkKey key) throws IOException {
        JsonElement data=read(key,"ticks");
        return data.isJsonNull()?null:Arrays.asList(ChunkStore.JSON.fromJson(data,Tick[].class));
    }
    public synchronized void suspendActors(ChunkKey key,List<Actor> records) {
        if(records.isEmpty()) suspended.remove(key);
        else {
            Set<String> ids=new LinkedHashSet<>();
            for(Actor actor:records) ids.add(actor.uuid);
            suspended.put(key,ids);
        }
    }
    public synchronized void suspendActor(ChunkKey key,String uuid) {
        suspended.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(uuid);
    }
    /** Called after a deferred actor has actually registered in the native entity manager. */
    public synchronized void resumeActor(ChunkKey key,String uuid) {
        Set<String> hidden=suspended.get(key);
        if (hidden!=null && hidden.remove(uuid) && hidden.isEmpty()) suspended.remove(key);
    }
    public synchronized void suspendTicks(ChunkKey key,List<Tick> records) { if(records.isEmpty()) suspendedTicks.remove(key); else suspendedTicks.put(key,records); }
    public synchronized void edited(ChunkKey key,int x,int y,int z) {
        List<Tick> records=suspendedTicks.get(key);
        if (records!=null) records.removeIf(t->t.x==x && t.y==y && t.z==z);
    }
    public synchronized void actors(ChunkKey key,List<Actor> live,ChunkStore.Lease lease) throws IOException {
        Set<String> hidden=suspended.get(key);
        if(hidden!=null) {
            for(Actor actor:live) hidden.remove(actor.uuid);
            if(hidden.isEmpty()) suspended.remove(key);
            else {
                // A projection can have read a live capture that hasn't reached SQLite yet.
                // Publish that capture before replacing its page with keep-only intents.
                JsonObject previous=pending.get("actors"+key);
                if(previous!=null) for(JsonElement record:previous.getAsJsonArray("records")) {
                    if(hidden.contains(record.getAsJsonObject().get("uuid").getAsString())) {
                        flush(lease);
                        break;
                    }
                }
            }
        }
        if (live.isEmpty() && (hidden==null || hidden.isEmpty())) activeActors.remove(key); else activeActors.add(key);
        put(key,"actors",ChunkStore.JSON.toJsonTree(new java.util.ArrayList<>(live)),hidden,lease);
    }
    public synchronized void ticks(ChunkKey key,List<Tick> live,ChunkStore.Lease lease) throws IOException {
        List<Tick> hidden=suspendedTicks.get(key); if(hidden!=null) live.addAll(hidden);
        if (live.isEmpty()) activeTicks.remove(key); else activeTicks.add(key);
        put(key,"ticks",ChunkStore.JSON.toJsonTree(new java.util.ArrayList<>(live)),null,lease);
    }
    private void put(ChunkKey key,String kind,JsonElement records,Set<String> keepActors,ChunkStore.Lease lease) throws IOException {
        store.requireStoreLease(lease);
        JsonObject args=store.at(key);args.addProperty("kind",kind);args.add("records",records);
        String location=kind+key;
        long size=records.toString().length()*2L+128;
        if(keepActors!=null && !keepActors.isEmpty()) {
            args.add("keepActors",ChunkStore.JSON.toJsonTree(new java.util.ArrayList<>(keepActors)));
            size+=80L*keepActors.size();
        }
        int limit = store.scoped() ? 1 : 128;
        if (!pending.isEmpty() && (pending.size() >= limit || bytes+size>4L*1024*1024)) flush(lease);
        if (store.scoped()) pendingLease = lease;
        JsonObject old=pending.remove(location);
        if(old!=null) bytes-=old.get("bytes").getAsLong();
        args.addProperty("bytes",size);
        pending.put(location,args);bytes+=size;
    }

    public synchronized void flush(ChunkStore.Lease lease) throws IOException {
        if (pending.isEmpty()) return;
        store.requireStoreLease(lease);
        if (store.scoped() && !lease.sameGrant(pendingLease)) throw new ChunkStore.Conflict("Object pages were captured under a different scope grant");
        JsonObject args = lease.args();
        args.add("pages", ChunkStore.JSON.toJsonTree(new java.util.ArrayList<>(pending.values())));
        boolean keepsDormant = pending.values().stream().anyMatch(page -> page.has("keepActors"));
        store.call(keepsDormant ? "putPagesWithDormantActors" : "putPages", args);
        pending.clear();
        pendingLease = null;
        bytes = 0;
    }

    public synchronized void unload(ChunkKey key) {
        projectedActors.remove(key); actorCoverage.remove(key); tickCoverage.remove(key);
        activeActors.remove(key); activeTicks.remove(key);
        // Vanilla may serialize entities and ticks after the terrain unload event.
        // Keep only dormant records until that native save has merged them or the page reloads.
    }
}
