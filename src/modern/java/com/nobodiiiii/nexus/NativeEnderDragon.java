package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ActorNbt;
import com.nobodiiiii.nexus.bridge.DragonActorState;
import com.nobodiiiii.nexus.bridge.DragonFightTransfer;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.io.IOException;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.EnderDragonPart;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.end.EndDragonFight;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;

/** Reads the current native dragon without stepping motion, replaying death, or recreating its flame. */
public final class NativeEnderDragon {
    private static final String PHASE=DragonActorState.PHASE, DEATH=DragonActorState.DEATH_TICKS;
    private static final String BOUND=DragonActorState.FIGHT_BOUND;
    private static final int PARTS=8, HISTORY_SIZE=64, MAX_NODES=64;
    private static final Set<String> STATE_KEYS=Set.of(PHASE,DEATH,BOUND,"FightAttached","History","Steering","SittingDamage","Parts","Controller");
    private static final Set<String> STEERING_KEYS=Set.of("YawVelocity","InWall","Flap","PreviousFlap","BodyYaw","PreviousBodyYaw","NearestCrystal");
    private static final Field FIGHT=field(EnderDragon.class,"dragonFight","f_31073_");
    private static final Field SITTING_DAMAGE=field(EnderDragon.class,"sittingDamageReceived","f_31076_");
    private static final Field FLAMES=field(DragonSittingFlamingPhase.class,"flameCount","f_31327_");
    private static final ReferenceQueue<EnderDragon> COLLECTED=new ReferenceQueue<>();
    private static final Map<DragonReference,Integer> VERIFIED_DEATHS=new HashMap<>();

    private NativeEnderDragon() {}

    static void capture(WorldObjects.Actor actor,Entity entity) throws Exception {
        if (DragonActorState.isDragon(actor.type) && entity.getClass()==EnderDragon.class)
            actor.dragonState=capture((EnderDragon)entity).toString();
    }

    private static CompoundTag capture(EnderDragon dragon) throws Exception {
        CompoundTag state=new CompoundTag();
        int phase=dragon.getPhaseManager().getCurrentPhase().getPhase().getId();
        state.putInt(PHASE,phase);
        state.putInt(DEATH,dragon.dragonDeathTime);
        requireCore(state);
        if (dragon.getCommandSenderWorld() instanceof ServerLevel world) {
            EndDragonFight current=NativeDragonFight.owner(world,dragon.getUUID());
            boolean bound = current != null || dragon.getDragonFight() != null && awaitingOwner(world, dragon.getUUID());
            state.putBoolean(BOUND, bound);
            if (!bound && dragon.getDragonFight()!=null) state.putBoolean("FightAttached",true);
        }
        state.put("History",captureHistory(dragon));
        state.put("Steering",captureSteering(dragon));
        state.putFloat("SittingDamage",(float)read(SITTING_DAMAGE,dragon));
        state.put("Parts",captureParts(dragon));
        state.put("Controller",captureController(dragon,phase));
        return state;
    }

    static void verifyInput(ActorNbt view,CompoundTag nativeTag) throws Exception {
        if (view.dragonState==null) return;
        CompoundTag state=TagParser.parseTag(view.dragonState);
        requireCore(state);
        if (state.getInt(DEATH)>0 && (!nativeTag.contains("Health",Tag.TAG_FLOAT) || nativeTag.getFloat("Health")>0))
            throw new IOException("A live dragon cannot have an in-progress death cursor");
        if (bool(state,"FightAttached",false)) throw new IOException("Unowned native fight attachment needs distinct reward evidence");
    }

    static void install(ActorNbt view,Entity entity) throws Exception {
        if (view.dragonState==null) return;
        if (entity.getClass()!=EnderDragon.class) throw new IOException("Native Ender Dragon could not be restored");
        EnderDragon dragon=(EnderDragon)entity;
        CompoundTag state=TagParser.parseTag(view.dragonState);
        requireCore(state);
        int phase=state.getInt(PHASE), death=state.getInt(DEATH);
        if (dragon.getPhaseManager().getCurrentPhase().getPhase().getId()!=phase || dragon.dragonDeathTime!=death)
            throw new IOException("Native Dragon changed its phase or death cursor on load");
        if (death>0 && !dragon.isDeadOrDying()) throw new IOException("Native Dragon lost its dying health state");
        if (!state.contains("Controller") && death==0 && needsController(phase))
            throw new IOException("Historical active Dragon phase has no verified controller");

        if (state.contains("History")) restoreHistory(dragon,compound(state,"History"));
        UUID crystal=state.contains("Steering")?restoreSteering(dragon,compound(state,"Steering")):null;
        if (state.contains("SittingDamage")) write(SITTING_DAMAGE,dragon,floating(state,"SittingDamage"));
        if (state.contains("Parts")) restoreParts(dragon,requiredList(state,"Parts",Tag.TAG_COMPOUND,PARTS));
        Controller controller=state.contains("Controller")?readController(dragon,phase,compound(state,"Controller")):null;
        restoreBindings(dragon, state, controller, crystal);
        if (dragon.isDeadOrDying()) rememberDeath(dragon, death);
    }

    static boolean verifiedDying(EnderDragon dragon) {
        Integer verified=verifiedDeath(dragon);
        return verified!=null && dragon.isDeadOrDying() && dragon.dragonDeathTime>=verified
                && dragon.dragonDeathTime<DragonActorState.DEATH_END;
    }

    private static void requireCore(CompoundTag state) throws IOException {
        if (!STATE_KEYS.containsAll(state.getAllKeys())) throw new IOException("Unsupported native Dragon runtime field");
        int phase=integer(state,PHASE), death=integer(state,DEATH);
        if (phase<0 || phase>=EnderDragonPhase.getCount() || death<0 || death>=DragonActorState.DEATH_END)
            throw new IOException("Invalid native Dragon phase or death cursor");
        bool(state,BOUND,false);
    }

    private static boolean needsController(int phase) {
        return phase==1 || phase>=5 && phase<=9;
    }

    static boolean sameState(Entity before,Entity after) {
        if (!(before instanceof EnderDragon first) || !(after instanceof EnderDragon second)) return true;
        try { return capture(first).equals(capture(second)); }
        catch (Exception unverified) { return false; }
    }

    private static void restoreBindings(EnderDragon dragon, CompoundTag state, Controller controller, UUID crystalId)
            throws IOException {
        ServerLevel world = dragon.getCommandSenderWorld() instanceof ServerLevel level ? level : null;
        EndDragonFight fight = world == null ? null : NativeDragonFight.owner(world, dragon.getUUID());
        if (state.contains(BOUND)) {
            if (bool(state, BOUND, false)) {
                if (fight == null && world != null && awaitingOwner(world, dragon.getUUID()))
                    fight = NativeDragonFight.mounted(world);
                if (fight == null) throw new IOException("Dragon's mounted fight is unavailable");
            } else if (fight != null) throw new IOException("Independent dragon conflicts with the mounted fight");
        } else if (world != null && Level.END.equals(world.dimension()) && dragon.isDeadOrDying() && fight == null) {
            throw new IOException("Historical dying dragon has no verified fight owner");
        }

        EndCrystal crystal = null;
        if (crystalId != null) {
            Entity actor = world == null ? null : world.getEntity(crystalId);
            if (!(actor instanceof EndCrystal found) || actor.getType() != EntityType.END_CRYSTAL || !matches(world, actor, crystalId))
                throw new IOException("Dragon's healing crystal is unavailable");
            crystal = found;
        }
        LivingEntity attack = null;
        AreaEffectCloud flame = null;
        if (controller != null && controller.attack() != null) {
            Entity actor = world == null ? null : world.getEntity(controller.attack());
            if (!(actor instanceof LivingEntity found) || !matches(world, actor, controller.attack()))
                throw new IOException("Dragon's attack target is unavailable");
            attack = found;
        }
        if (controller != null && controller.flame() != null) {
            Entity actor = world == null ? null : world.getEntity(controller.flame());
            if (!(actor instanceof AreaEffectCloud found) || actor.getType() != EntityType.AREA_EFFECT_CLOUD
                    || !matches(world, actor, controller.flame()) || !dragon.getUUID().equals(cloudOwner(found)))
                throw new IOException("Dragon's flame cloud is unavailable");
            flame = found;
        }
        if (controller != null) controller.install(dragon, attack, flame);
        dragon.nearestCrystal = crystal;
        write(FIGHT, dragon, fight);
    }

    private static boolean awaitingOwner(ServerLevel world, UUID id) {
        return world.getServer() != null && DragonFightTransfer.awaitingDragon(world.getServer(), id);
    }

    private static boolean matches(ServerLevel world,Entity entity,UUID id) {
        return !entity.isRemoved() && world==entity.getCommandSenderWorld() && id.equals(entity.getUUID());
    }

    private static UUID cloudOwner(AreaEffectCloud cloud) {
        CompoundTag saved=cloud.saveWithoutId(new CompoundTag());
        return saved.hasUUID("Owner")?saved.getUUID("Owner"):null;
    }

    private static final class DragonReference extends WeakReference<EnderDragon> {
        private final int identity;

        DragonReference(EnderDragon dragon,ReferenceQueue<EnderDragon> queue) {
            super(dragon,queue);
            identity=System.identityHashCode(dragon);
        }

        @Override public int hashCode() { return identity; }
        @Override public boolean equals(Object other) {
            EnderDragon dragon=get();
            return this==other || dragon!=null && other instanceof DragonReference reference && dragon==reference.get();
        }
    }

    private static synchronized Integer verifiedDeath(EnderDragon dragon) {
        retireCollected();
        return VERIFIED_DEATHS.get(new DragonReference(dragon, null));
    }

    private static synchronized void rememberDeath(EnderDragon dragon, int cursor) {
        retireCollected();
        VERIFIED_DEATHS.put(new DragonReference(dragon, COLLECTED), cursor);
    }

    private static void retireCollected() {
        for (DragonReference ref; (ref = (DragonReference) COLLECTED.poll()) != null;)
            VERIFIED_DEATHS.remove(ref);
    }

    private static CompoundTag captureHistory(EnderDragon dragon) {
        CompoundTag tag=new CompoundTag();
        tag.putInt("Index",dragon.posPointer);
        ListTag rows=new ListTag();
        for (double[] row:dragon.positions) rows.add(vector(row[0],row[1],row[2]));
        tag.put("Rows",rows);
        return tag;
    }

    private static void restoreHistory(EnderDragon dragon,CompoundTag tag) throws IOException {
        if (!tag.getAllKeys().equals(Set.of("Index","Rows"))) throw new IOException("Invalid native Dragon history shape");
        int index=integer(tag,"Index");
        if (index< -1 || index>=HISTORY_SIZE) throw new IOException("Invalid native Dragon history cursor");
        ListTag rows=requiredList(tag,"Rows",Tag.TAG_LIST,HISTORY_SIZE);
        for (int row=0;row<HISTORY_SIZE;row++) {
            Vec3 value=readVector(rows.get(row));
            dragon.positions[row][0]=value.x; dragon.positions[row][1]=value.y; dragon.positions[row][2]=value.z;
        }
        dragon.posPointer=index;
    }

    private static CompoundTag captureSteering(EnderDragon dragon) {
        CompoundTag tag=new CompoundTag();
        tag.putFloat("YawVelocity",dragon.yRotA);
        tag.putBoolean("InWall",dragon.inWall);
        tag.putFloat("Flap",dragon.flapTime);
        tag.putFloat("PreviousFlap",dragon.oFlapTime);
        tag.putFloat("BodyYaw",dragon.yBodyRot);
        tag.putFloat("PreviousBodyYaw",dragon.yBodyRotO);
        if (dragon.nearestCrystal!=null && !dragon.nearestCrystal.isRemoved())
            tag.putString("NearestCrystal",dragon.nearestCrystal.getUUID().toString());
        return tag;
    }

    private static UUID restoreSteering(EnderDragon dragon,CompoundTag tag) throws IOException {
        if (!STEERING_KEYS.containsAll(tag.getAllKeys())) throw new IOException("Unrecognized native Dragon steering field");
        dragon.yRotA=floating(tag,"YawVelocity");
        if (!tag.contains("InWall")) throw new IOException("Missing native Dragon wall flag");
        dragon.inWall=bool(tag,"InWall",false);
        dragon.flapTime=floating(tag,"Flap");
        dragon.oFlapTime=floating(tag,"PreviousFlap");
        if (tag.contains("BodyYaw")) dragon.yBodyRot=floating(tag,"BodyYaw");
        if (tag.contains("PreviousBodyYaw")) dragon.yBodyRotO=floating(tag,"PreviousBodyYaw");
        return reference(tag,"NearestCrystal");
    }

    private static ListTag captureParts(EnderDragon dragon) throws IOException {
        ListTag parts=new ListTag();
        for (EnderDragonPart part:parts(dragon)) {
            CompoundTag tag=new CompoundTag();
            tag.put("Pos",vector(part.getX(),part.getY(),part.getZ()));
            tag.put("Previous",vector(part.xo,part.yo,part.zo));
            tag.put("LastTick",vector(part.xOld,part.yOld,part.zOld));
            parts.add(tag);
        }
        return parts;
    }

    private static void restoreParts(EnderDragon dragon,ListTag data) throws IOException {
        EnderDragonPart[] parts=parts(dragon);
        for (int index=0;index<PARTS;index++) {
            EnderDragonPart part=parts[index];
            CompoundTag tag=data.getCompound(index);
            if (!tag.getAllKeys().equals(Set.of("Pos","Previous","LastTick"))) throw new IOException("Invalid native Dragon part pose");
            Vec3 pos=readVector(tag.get("Pos")), prev=readVector(tag.get("Previous")), last=readVector(tag.get("LastTick"));
            part.setPos(pos.x,pos.y,pos.z);
            part.xo=prev.x; part.yo=prev.y; part.zo=prev.z;
            part.xOld=last.x; part.yOld=last.y; part.zOld=last.z;
        }
    }

    private static EnderDragonPart[] parts(EnderDragon dragon) throws IOException {
        EnderDragonPart[] parts=dragon.getSubEntities();
        if (parts.length!=PARTS) throw new IOException("Invalid native Dragon part count");
        for (EnderDragonPart part:parts) if (part==null || part.parentMob!=dragon)
            throw new IOException("Native Dragon contains a foreign part");
        return parts;
    }

    private static CompoundTag captureController(EnderDragon dragon,int id) throws Exception {
        DragonPhaseInstance nativePhase=dragon.getPhaseManager().getCurrentPhase();
        Layout layout=layout(id,nativePhase.getClass());
        CompoundTag tag=new CompoundTag();
        if (layout.time()!=null) tag.putInt("Time",(int)read(layout.time(),nativePhase));
        if (layout.target()!=null && read(layout.target(),nativePhase) instanceof Vec3 target)
            tag.put("Target",vector(target.x,target.y,target.z));
        if (layout.path()!=null && read(layout.path(),nativePhase) instanceof Path path) tag.put("Path",encodePath(path));
        if (layout.flag()!=null) tag.putBoolean(layout.flagKey(),(boolean)read(layout.flag(),nativePhase));
        if (layout.reference()!=null && read(layout.reference(),nativePhase) instanceof Entity actor && !actor.isRemoved())
            tag.putString(layout.referenceKey(),actor.getUUID().toString());
        tag.putInt("FlameCount",(int)read(FLAMES,dragon.getPhaseManager().getPhase(EnderDragonPhase.SITTING_FLAMING)));
        return tag;
    }

    private static Controller readController(EnderDragon dragon,int id,CompoundTag tag) throws Exception {
        DragonPhaseInstance nativePhase=dragon.getPhaseManager().getCurrentPhase();
        Layout layout=layout(id,nativePhase.getClass());
        for (String key:tag.getAllKeys()) if (!layout.accepts(key)) throw new IOException("Unexpected native Dragon controller field " + key);
        int time=layout.time()==null?0:integer(tag,"Time");
        if (time<0 || id==5 && time>=200) throw new IOException("Invalid native Dragon controller cursor");
        Integer flames=tag.contains("FlameCount")?integer(tag,"FlameCount"):null;
        if (id==5 && flames==null || flames!=null && flames<0) throw new IOException("Missing native Dragon flame counter");
        UUID attack=reference(tag,"AttackTarget"), flame=reference(tag,"Flame");
        if (flame!=null && time<10) throw new IOException("Native Dragon flame predates its spawn tick");
        if (layout.flag()!=null && !tag.contains(layout.flagKey())) throw new IOException("Missing native Dragon controller flag");
        boolean flag=layout.flag()!=null && bool(tag,layout.flagKey(),false);
        Vec3 target=tag.contains("Target")?readVector(tag.get("Target")):null;
        Path path=tag.contains("Path")?decodePath(compound(tag,"Path")):null;
        return new Controller(layout,time,flames,target,path,flag,attack,flame);
    }

    private record Controller(Layout layout,int time,Integer flames,Vec3 target,Path path,
                              boolean flag,UUID attack,UUID flame) {
        void install(EnderDragon dragon,LivingEntity living,AreaEffectCloud cloud) throws IOException {
            DragonPhaseInstance phase=dragon.getPhaseManager().getCurrentPhase();
            if (layout.time()!=null) write(layout.time(),phase,time);
            if (layout.target()!=null) write(layout.target(),phase,target);
            if (layout.path()!=null) write(layout.path(),phase,path);
            if (layout.flag()!=null) write(layout.flag(),phase,flag);
            if (layout.reference()!=null) write(layout.reference(),phase,attack!=null?living:cloud);
            if (flames!=null) write(FLAMES,dragon.getPhaseManager().getPhase(EnderDragonPhase.SITTING_FLAMING),flames);
        }
    }

    private record Layout(Field time,Field target,Field path,Field flag,String flagKey,Field reference,String referenceKey) {
        boolean accepts(String key) {
            return "FlameCount".equals(key) || "Time".equals(key) && time!=null || "Target".equals(key) && target!=null
                    || "Path".equals(key) && path!=null || key.equals(flagKey) || key.equals(referenceKey);
        }
    }

    private static Layout layout(int phase,Class<?> type) throws IOException {
        return switch (phase) {
            case 0 -> new Layout(null,requiredField(type,"targetLocation","f_31226_"),requiredField(type,"currentPath","f_31225_"),
                    requiredField(type,"clockwise","f_31227_"),"Clockwise",null,null);
            case 1 -> new Layout(requiredField(type,"fireballCharge","f_31350_"),requiredField(type,"targetLocation","f_31352_"),
                    requiredField(type,"currentPath","f_31351_"),requiredField(type,"holdingPatternClockwise","f_31354_"),"Clockwise",
                    requiredField(type,"attackTarget","f_31353_"),"AttackTarget");
            case 2 -> new Layout(null,requiredField(type,"targetLocation","f_31255_"),requiredField(type,"currentPath","f_31254_"),null,null,null,null);
            case 3 -> new Layout(null,requiredField(type,"targetLocation","f_31303_"),null,null,null,null,null);
            case 4 -> new Layout(null,requiredField(type,"targetLocation","f_31368_"),requiredField(type,"currentPath","f_31367_"),
                    requiredField(type,"firstTick","f_31366_"),"FirstTick",null,null);
            case 5 -> new Layout(requiredField(type,"flameTicks","f_31326_"),null,null,null,null,requiredField(type,"flame","f_31328_"),"Flame");
            case 6 -> new Layout(requiredField(type,"scanningTime","f_31339_"),null,null,null,null,null,null);
            case 7 -> new Layout(requiredField(type,"attackingTicks","f_31319_"),null,null,null,null,null,null);
            case 8 -> new Layout(requiredField(type,"timeSinceCharge","f_31203_"),requiredField(type,"targetLocation","f_31202_"),null,null,null,null,null);
            case 9 -> new Layout(requiredField(type,"time","f_31215_"),requiredField(type,"targetLocation","f_31214_"),null,null,null,null,null);
            case 10 -> new Layout(null,requiredField(type,"targetLocation","f_31244_"),null,null,null,null,null);
            default -> throw new IOException("Unknown native Dragon controller");
        };
    }

    private static CompoundTag encodePath(Path path) {
        int[] nodes=new int[3*path.getNodeCount()];
        for (int index=0;index<path.getNodeCount();index++) {
            Node node=path.getNode(index);
            nodes[3*index]=node.x; nodes[3*index+1]=node.y; nodes[3*index+2]=node.z;
        }
        BlockPos target=path.getTarget();
        CompoundTag tag=new CompoundTag();
        tag.putIntArray("Nodes",nodes);
        tag.putIntArray("Target",new int[]{target.getX(),target.getY(),target.getZ()});
        tag.putInt("Next",path.getNextNodeIndex());
        tag.putBoolean("CanReach",path.canReach());
        return tag;
    }

    private static Path decodePath(CompoundTag tag) throws IOException {
        if (!tag.getAllKeys().equals(Set.of("Nodes","Target","Next","CanReach"))
                || !tag.contains("Nodes",Tag.TAG_INT_ARRAY) || !tag.contains("Target",Tag.TAG_INT_ARRAY))
            throw new IOException("Invalid native Dragon path payload");
        int[] nodes=tag.getIntArray("Nodes"), target=tag.getIntArray("Target");
        int next=integer(tag,"Next");
        if (target.length!=3 || nodes.length%3!=0 || nodes.length/3>MAX_NODES || next<0 || next>nodes.length/3)
            throw new IOException("Invalid native Dragon path cursor");
        List<Node> points=new ArrayList<>();
        for (int i=0;i<nodes.length;i+=3) points.add(new Node(nodes[i],nodes[i+1],nodes[i+2]));
        Path path=new Path(points,new BlockPos(target[0],target[1],target[2]),bool(tag,"CanReach",false));
        path.setNextNodeIndex(next);
        return path;
    }

    private static ListTag vector(double x,double y,double z) {
        ListTag tag=new ListTag();
        tag.add(DoubleTag.valueOf(x)); tag.add(DoubleTag.valueOf(y)); tag.add(DoubleTag.valueOf(z));
        return tag;
    }

    private static Vec3 readVector(Tag tag) throws IOException {
        if (!(tag instanceof ListTag values) || values.size()!=3 || values.getElementType()!=Tag.TAG_DOUBLE)
            throw new IOException("Invalid native Dragon vector shape");
        double x=values.getDouble(0), y=values.getDouble(1), z=values.getDouble(2);
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) throw new IOException("Nonfinite native Dragon value");
        return new Vec3(x,y,z);
    }

    private static ListTag requiredList(CompoundTag tag,String key,int type,int length) throws IOException {
        if (!tag.contains(key,Tag.TAG_LIST) || tag.getList(key,type).size()!=length) throw new IOException("Invalid native Dragon " + key);
        return tag.getList(key,type);
    }

    private static CompoundTag compound(CompoundTag tag,String key) throws IOException {
        if (!tag.contains(key,Tag.TAG_COMPOUND)) throw new IOException("Invalid native Dragon " + key);
        return tag.getCompound(key);
    }

    private static int integer(CompoundTag tag,String key) throws IOException {
        if (!tag.contains(key,Tag.TAG_INT)) throw new IOException("Invalid native Dragon " + key);
        return tag.getInt(key);
    }

    private static float floating(CompoundTag tag,String key) throws IOException {
        float value=tag.getFloat(key);
        if (!tag.contains(key,Tag.TAG_FLOAT) || !Float.isFinite(value)) throw new IOException("Invalid native Dragon " + key);
        return value;
    }

    private static boolean bool(CompoundTag tag,String key,boolean fallback) throws IOException {
        if (!tag.contains(key)) return fallback;
        if (!tag.contains(key,Tag.TAG_BYTE) || tag.getByte(key)<0 || tag.getByte(key)>1) throw new IOException("Invalid native Dragon " + key);
        return tag.getBoolean(key);
    }

    private static UUID reference(CompoundTag tag,String key) throws IOException {
        if (!tag.contains(key)) return null;
        try {
            UUID id=UUID.fromString(tag.getString(key));
            if (id.toString().equals(tag.getString(key))) return id;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid native Dragon " + key,invalid);
        }
        throw new IOException("Invalid native Dragon " + key);
    }

    private static Object read(Field field,Object owner) throws IOException {
        if (field==null) throw new IOException("Native Dragon field is unavailable");
        try { return field.get(owner); }
        catch (IllegalAccessException inaccessible) { throw new IOException("Cannot read native Dragon field",inaccessible); }
    }

    private static void write(Field field,Object owner,Object value) throws IOException {
        if (field==null) throw new IOException("Native Dragon field is unavailable");
        try { field.set(owner,value); }
        catch (IllegalAccessException inaccessible) { throw new IOException("Cannot restore native Dragon field",inaccessible); }
    }

    private static Field requiredField(Class<?> type,String mapped,String srg) throws IOException {
        Field field=field(type,mapped,srg);
        if (field==null) throw new IOException("Native Dragon controller field unavailable: " + mapped);
        return field;
    }

    private static Field field(Class<?> type,String mapped,String srg) {
        for (String name:new String[]{mapped,srg}) try {
            Field field=type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException unavailable) { }
        return null;
    }
}
