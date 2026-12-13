package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.DragonFightState;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.dimension.end.DragonRespawnAnimation;
import net.minecraft.world.level.dimension.end.EndDragonFight;
import net.minecraft.world.level.levelgen.feature.EndPodiumFeature;
import net.minecraft.world.phys.AABB;

/** Transfers the mounted End fight without entering vanilla's legacy scan or respawn initializer. */
public final class NativeDragonFight {
    private static final Field MOUNTED=field(ServerLevel.class,"dragonFight","f_8559_");
    private static final Field LEVEL=field("level","f_64061_");
    private static final Field SCAN=field("needsStateScanning","f_64071_");
    private static final Field KILLED=field("dragonKilled","f_64068_");
    private static final Field PREVIOUS=field("previouslyKilled","f_64069_");
    private static final Field DRAGON=field("dragonUUID","f_64070_");
    private static final Field PORTAL=field("portalLocation","f_64072_");
    private static final Field GATEWAYS=field("gateways","f_64062_");
    private static final Field STAGE=field("respawnStage","f_64073_");
    private static final Field TIME=field("respawnTime","f_64074_");
    private static final Field CRYSTALS=field("respawnCrystals","f_64075_");

    private NativeDragonFight() {}

    static DragonFightState capture(ServerLevel end) throws IOException {
        EndDragonFight fight=mounted(end);
        if (fight==null) return null;
        NativeValues nativeState=read(fight);
        DragonFightState out=new DragonFightState();
        out.needsStateScanning=nativeState.scan();
        out.dragonKilled=nativeState.killed();
        out.previouslyKilled=nativeState.previouslyKilled();
        out.dragonId=nativeState.dragon()==null?null:nativeState.dragon().toString();
        out.exitPortal=coordinates(nativeState.portal());
        out.gateways=nativeState.gateways().stream().mapToInt(Integer::intValue).toArray();
        if (nativeState.stage()!=null) {
            out.respawn=new DragonFightState.Respawn();
            out.respawn.phase=nativeState.stage().name();
            out.respawn.ticks=nativeState.time();
            out.respawn.crystals=captureCrystals(end,nativeState);
        }
        out.validate();
        return out;
    }

    static Prepared prepare(ServerLevel end,DragonFightState state) throws IOException {
        if (state==null) return null;
        state.validate();
        EndDragonFight fight=mounted(end);
        if (fight==null) throw new IOException("The destination has no mounted End dragon fight");
        List<Integer> gateways;
        if (state.gateways==null) gateways=seededGateways(end.getSeed());
        else gateways=Arrays.stream(state.gateways).boxed().toList();
        UUID dragon=state.dragonId==null?null:UUID.fromString(state.dragonId);
        BlockPos portal=position(state.exitPortal);
        DragonRespawnAnimation stage=null;
        int time=0;
        List<CrystalWitness> witnesses=new ArrayList<>();
        if (state.respawn!=null) {
            stage=DragonRespawnAnimation.valueOf(state.respawn.phase);
            time=state.respawn.ticks;
            if (state.respawn.crystals!=null) {
                validateActiveContext(state.dragonKilled,portal);
                if (state.respawn.crystals.size()<4) throw new IOException("End dragon respawn requires its portal crystals");
                Set<UUID> ids=new HashSet<>();
                for (DragonFightState.Crystal crystal:state.respawn.crystals) {
                    UUID id=UUID.fromString(crystal.id);
                    if (!ids.add(id)) throw new IOException("Duplicate End crystal in the respawn witness");
                    witnesses.add(new CrystalWitness(id,position(crystal.position)));
                }
            }
        }
        NativeValues requested=new NativeValues(state.needsStateScanning,state.dragonKilled,state.previouslyKilled,
                dragon,portal,gateways,stage,time,null);
        // Resolve all native access before returning a plan that can be installed later.
        read(fight);
        return new Prepared(end,fight,requested,List.copyOf(witnesses));
    }

    /** Queries only already admitted actors; the caller supplies the authority and lease check. */
    static List<EndCrystal> liveCrystals(Prepared prepared) throws IOException {
        if (prepared==null || !prepared.requiresCrystals()) return List.of();
        if (mounted(prepared.end)!=prepared.fight) throw new IOException("The destination End fight changed while awaiting its crystals");
        if (prepared.witnesses.isEmpty() || !hasPortalAnchor(prepared.end,prepared.requested.portal())) return null;
        List<EndCrystal> result=new ArrayList<>(prepared.witnesses.size());
        for (CrystalWitness witness:prepared.witnesses) {
            if (!(prepared.end.getEntity(witness.id()) instanceof EndCrystal crystal)) return null;
            result.add(crystal);
        }
        try { verifyCrystals(prepared.end,prepared.requested.portal(),result,prepared.witnesses); }
        catch (IOException unverified) { return null; }
        return List.copyOf(result);
    }

    static boolean canRestore(ServerLevel end,DragonFightState state) throws IOException {
        Prepared prepared=prepare(end,state);
        return hasCurrentDragon(prepared) && liveCrystals(prepared)!=null;
    }

    static boolean activate(Prepared prepared) throws IOException {
        if (prepared==null || prepared.installed) return true;
        if (!hasCurrentDragon(prepared)) return false;
        List<EndCrystal> crystals=liveCrystals(prepared);
        if (crystals==null) return false;
        install(prepared,crystals);
        return true;
    }

    static boolean restoreDurable(ServerLevel end, DragonFightState state) throws IOException {
        if (mounted(end) == null) return false;
        install(prepare(end, state), null, false);
        return true;
    }

    static void install(Prepared prepared) throws IOException {
        if (prepared==null || prepared.installed) return;
        if (prepared.requiresCrystals()) throw new IOException("Active End dragon respawn needs verified live crystals before installation");
        install(prepared,null);
    }

    static void install(Prepared prepared,List<EndCrystal> crystals) throws IOException {
        install(prepared, crystals, true);
    }

    private static void install(Prepared prepared,List<EndCrystal> crystals,boolean verifyDragon) throws IOException {
        if (prepared==null || prepared.installed) return;
        EndDragonFight fight=prepared.fight;
        if (mounted(prepared.end)!=fight) throw new IOException("The destination End fight changed after validation");
        if (verifyDragon && !hasCurrentDragon(prepared)) throw new IOException("The current End dragon does not match the incoming fight");
        NativeValues wanted=prepared.requested;
        if (prepared.requiresCrystals()) {
            if (!hasPortalAnchor(prepared.end,wanted.portal())) throw new IOException("End dragon respawn lacks its current exit podium");
            verifyCrystals(prepared.end,wanted.portal(),crystals,prepared.witnesses);
            wanted=wanted.withCrystals(List.copyOf(crystals));
        } else if (crystals!=null && !crystals.isEmpty()) throw new IOException("Inactive End fight has no respawn crystals");

        NativeValues prior=read(fight);
        try {
            apply(fight,wanted);
            if (!wanted.equals(read(fight))) throw new IOException("Native End fight state did not roundtrip");
            prepared.installed=true;
        } catch (IllegalAccessException | RuntimeException | IOException failure) {
            IOException stopped=new IOException("Could not install the verified End fight",failure);
            try { apply(fight,prior); }
            catch (IllegalAccessException | RuntimeException rollback) { stopped.addSuppressed(rollback); }
            throw stopped;
        }
    }

    static final class Prepared {
        private final ServerLevel end;
        private final EndDragonFight fight;
        private final NativeValues requested;
        private final List<CrystalWitness> witnesses;
        private boolean installed;

        private Prepared(ServerLevel end,EndDragonFight fight,NativeValues requested,List<CrystalWitness> witnesses) {
            this.end=end;
            this.fight=fight;
            this.requested=requested;
            this.witnesses=witnesses;
        }

        boolean requiresCrystals() { return requested.stage()!=null; }
        List<UUID> crystalIds() { return witnesses.stream().map(CrystalWitness::id).toList(); }
    }

    private record CrystalWitness(UUID id,BlockPos position) {}

    private record NativeValues(boolean scan,boolean killed,boolean previouslyKilled,UUID dragon,BlockPos portal,
                                List<Integer> gateways,DragonRespawnAnimation stage,int time,List<EndCrystal> crystals) {
        NativeValues withCrystals(List<EndCrystal> values) {
            return new NativeValues(scan,killed,previouslyKilled,dragon,portal,gateways,stage,time,values);
        }
    }

    static EndDragonFight mounted(ServerLevel end) throws IOException {
        if (end==null || !Level.END.equals(end.dimension())) return null;
        if (MOUNTED==null) throw new IOException("The native End fight field is unavailable");
        try {
            Object value=MOUNTED.get(end);
            if (value==null) return null;
            if (value.getClass()!=EndDragonFight.class || LEVEL==null || LEVEL.get(value)!=end)
                throw new IOException("The destination does not have the expected native End fight");
            return (EndDragonFight)value;
        } catch (IllegalAccessException inaccessible) {
            throw new IOException("Cannot inspect the mounted End fight",inaccessible);
        }
    }

    static EndDragonFight owner(ServerLevel end,UUID dragon) throws IOException {
        EndDragonFight fight=mounted(end);
        if (fight==null) return null;
        if (DRAGON==null || KILLED==null) throw new IOException("Native End fight ownership fields are unavailable");
        try { return dragon.equals(DRAGON.get(fight)) && !KILLED.getBoolean(fight)?fight:null; }
        catch (IllegalAccessException inaccessible) { throw new IOException("Cannot verify native End fight ownership",inaccessible); }
    }

    private static NativeValues read(EndDragonFight fight) throws IOException {
        Field[] mapped={SCAN,KILLED,PREVIOUS,DRAGON,PORTAL,GATEWAYS,STAGE,TIME,CRYSTALS};
        for (Field value:mapped) if (value==null) throw new IOException("A native End fight field is unavailable");
        try {
            List<EndCrystal> crystals=crystals(fight);
            return new NativeValues(SCAN.getBoolean(fight),KILLED.getBoolean(fight),PREVIOUS.getBoolean(fight),
                    (UUID)DRAGON.get(fight),(BlockPos)PORTAL.get(fight),List.copyOf(gateways(fight)),
                    (DragonRespawnAnimation)STAGE.get(fight),TIME.getInt(fight),crystals==null?null:new ArrayList<>(crystals));
        } catch (IllegalAccessException | RuntimeException inaccessible) {
            throw new IOException("Cannot read the mounted End fight",inaccessible);
        }
    }

    private static void apply(EndDragonFight fight,NativeValues values) throws IllegalAccessException {
        SCAN.setBoolean(fight,values.scan());
        KILLED.setBoolean(fight,values.killed());
        PREVIOUS.setBoolean(fight,values.previouslyKilled());
        DRAGON.set(fight,values.dragon());
        PORTAL.set(fight,values.portal());
        List<Integer> current=gateways(fight);
        current.clear();
        current.addAll(values.gateways());
        CRYSTALS.set(fight,values.crystals()==null?null:new ArrayList<>(values.crystals()));
        TIME.setInt(fight,values.time());
        STAGE.set(fight,values.stage());
    }

    private static void verifyCrystals(ServerLevel end,BlockPos portal,List<EndCrystal> crystals,List<CrystalWitness> expected)
            throws IOException {
        if (crystals==null || crystals.size()<4 || crystals.size()>DragonFightState.MAX_CRYSTALS
                || expected!=null && crystals.size()!=expected.size())
            throw new IOException("End dragon respawn is missing its verified crystals");
        Set<UUID> ids=new HashSet<>();
        Set<Direction> occupied=new HashSet<>();
        BlockPos ring=portal.above();
        for (int index=0;index<crystals.size();index++) {
            EndCrystal entity=crystals.get(index);
            if (entity==null || entity.getType()!=EntityType.END_CRYSTAL || entity.isRemoved() || entity.getCommandSenderWorld()!=end
                    || end.getEntity(entity.getUUID())!=entity || !ids.add(entity.getUUID()))
                throw new IOException("End dragon respawn references a missing, foreign or duplicate crystal");
            if (expected!=null && (!entity.getUUID().equals(expected.get(index).id())
                    || !entity.blockPosition().equals(expected.get(index).position())))
                throw new IOException("End crystal identity, position or order differs from the source");
            boolean onRing=false;
            for (Direction side:Direction.Plane.HORIZONTAL) {
                if (entity.getBoundingBox().intersects(new AABB(ring.relative(side,2)))) {
                    occupied.add(side);
                    onRing=true;
                }
            }
            if (!onRing) throw new IOException("End respawn crystal no longer intersects its portal ring");
        }
        if (occupied.size()!=4) throw new IOException("End respawn crystals no longer cover all portal sides");
    }

    private static List<DragonFightState.Crystal> captureCrystals(ServerLevel end,NativeValues nativeState) {
        if (!nativeState.killed() || !hasPortalAnchor(end,nativeState.portal())) return null;
        try { verifyCrystals(end,nativeState.portal(),nativeState.crystals(),null); }
        catch (IOException unverified) { return null; }
        List<DragonFightState.Crystal> captured=new ArrayList<>(nativeState.crystals().size());
        for (EndCrystal entity:nativeState.crystals()) {
            DragonFightState.Crystal crystal=new DragonFightState.Crystal();
            crystal.id=entity.getUUID().toString();
            crystal.position=coordinates(entity.blockPosition());
            captured.add(crystal);
        }
        return captured;
    }

    private static boolean hasCurrentDragon(Prepared prepared) {
        if (prepared==null || prepared.requested.dragon()==null) return true;
        UUID id=prepared.requested.dragon();
        Entity actor=prepared.end.getEntity(id);
        boolean current=actor instanceof EnderDragon && actor.getType()==EntityType.ENDER_DRAGON && !actor.isRemoved()
                && actor.getCommandSenderWorld()==prepared.end && id.equals(actor.getUUID());
        if (prepared.requiresCrystals()) return !current;
        if (current && actor instanceof EnderDragon dragon && dragon.isDeadOrDying()) current=NativeEnderDragon.verifiedDying(dragon);
        return prepared.requested.killed() || current;
    }

    private static boolean hasPortalAnchor(ServerLevel end,BlockPos portal) {
        if (portal==null || !end.hasChunkAt(portal)) return false;
        for (int y=0;y<EndPodiumFeature.PODIUM_PILLAR_HEIGHT;y++)
            if (!end.getBlockState(portal.above(y)).is(Blocks.BEDROCK)) return false;
        return true;
    }

    private static void validateActiveContext(boolean killed,BlockPos portal) throws IOException {
        if (!killed || portal==null) throw new IOException("Active End dragon respawn lacks a defeated dragon or its exit portal");
    }

    private static List<Integer> seededGateways(long seed) {
        // The 1.18 Random and 1.20 LegacyRandomSource use the same LCG and reverse Fisher–Yates shuffle.
        List<Integer> order=new ArrayList<>(20);
        for (int index=0;index<20;index++) order.add(index);
        Collections.shuffle(order,new Random(seed));
        return order;
    }

    private static int[] coordinates(BlockPos pos) {
        return pos==null?null:new int[]{pos.getX(),pos.getY(),pos.getZ()};
    }

    private static BlockPos position(int[] value) throws IOException {
        if (value==null) return null;
        if (value.length!=3) throw new IOException("Invalid native End fight position");
        return new BlockPos(value[0],value[1],value[2]);
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> gateways(EndDragonFight fight) throws IllegalAccessException { return (List<Integer>)GATEWAYS.get(fight); }

    @SuppressWarnings("unchecked")
    private static List<EndCrystal> crystals(EndDragonFight fight) throws IllegalAccessException { return (List<EndCrystal>)CRYSTALS.get(fight); }

    private static Field field(String name,String srg) { return field(EndDragonFight.class,name,srg); }

    private static Field field(Class<?> owner,String name,String srg) {
        for (String candidate:new String[]{name,srg}) try {
            Field field=owner.getDeclaredField(candidate);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException unavailable) { }
        return null;
    }
}
