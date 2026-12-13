package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.List;

/** Portable evidence for the exact block an old native arrow is embedded in. */
public final class ActorArrowAnchor {
    public static final String MARKER = "NexusArrowAnchorV1";
    private static final String OLDEST = "1.7.10", LEGACY = "1.12.2";
    private static final double COLLISION_PROBE = 0.06;

    private ActorArrowAnchor() {}

    public static final class Anchor {
        public final int x,y,z,metadata,numericBlockId;
        public final String blockName;
        private final String version;

        private Anchor(String version,int x,int y,int z,int metadata,int numericBlockId,String blockName) {
            this.version=version;
            this.x=x; this.y=y; this.z=z; this.metadata=metadata;
            this.numericBlockId=numericBlockId; this.blockName=blockName;
        }

        public boolean belongsTo(ChunkKey key) {
            return (x >> 4) == key.x && (z >> 4) == key.z;
        }
    }

    /** The actual target-native full cube in a column whose canonical terrain was admitted. */
    public static final class Cell {
        public final String canonicalState, registryName;
        public final int numericId,metadata;

        public Cell(String canonicalState,String registryName,int numericId,int metadata) {
            this.canonicalState=canonicalState; this.registryName=registryName;
            this.numericId=numericId; this.metadata=metadata;
        }
    }

    @FunctionalInterface
    public interface Terrain {
        Cell at(WorldObjects.Actor actor,Anchor anchor) throws IOException;
    }

    public static Anchor read(String payload,String version) throws IOException {
        return read(SnbtFields.parse(payload),version);
    }

    private static Anchor read(SnbtFields data,String version) throws IOException {
        boolean oldest=OLDEST.equals(version);
        if ((!oldest && !LEGACY.equals(version)) || !data.has("inGround") || data.integer("inGround",0)==0) return null;
        tagged(data,"inGround","[bB]",1,1);
        String coordinateSuffix=oldest?"[sS]":"";
        int min=oldest?Short.MIN_VALUE:-30000000, max=oldest?Short.MAX_VALUE:29999999;
        int x=tagged(data,"xTile",coordinateSuffix,min,max), y=tagged(data,"yTile",coordinateSuffix,0,255);
        int z=tagged(data,"zTile",coordinateSuffix,min,max);
        int metadata=tagged(data,"inData","[bB]",0,15);
        // A stale arrow at or after expiry behaves differently in the two versions.
        tagged(data,"life","[sS]",0,1199);
        if (!data.has("Pos")) throw new IOException("Missing embedded arrow position");
        List<String> pos=SnbtFields.list(data.raw("Pos"));
        if (pos.size()!=3 || !ChunkKey.at(Double.parseDouble(pos.get(0)),Double.parseDouble(pos.get(2)))
                .equals(new ChunkKey(x >> 4,z >> 4)))
            throw new IOException("Embedded arrow and block are in different columns");
        int numeric=oldest?tagged(data,"inTile","[bB]",Byte.MIN_VALUE,Byte.MAX_VALUE)&255:-1;
        String name=oldest?null:resource(data,"inTile");
        if (numeric==0 || "minecraft:air".equals(name)) throw new IOException("Embedded arrow has no block");
        return new Anchor(version,x,y,z,metadata,numeric,name);
    }

    public static String witness(Anchor anchor,String canonical) throws IOException {
        if (anchor==null) throw new IOException("Missing native embedded arrow fields");
        SnbtFields state=SnbtFields.parse(canonical);
        SnbtFields proof=new SnbtFields();
        proof.put("Version",anchor.version);
        proof.number("X",anchor.x); proof.number("Y",anchor.y); proof.number("Z",anchor.z);
        proof.number("Meta",anchor.metadata);
        if (anchor.numericBlockId>=0) proof.number("Native",anchor.numericBlockId);
        else proof.put("Native",anchor.blockName);
        proof.raw("State",canonicalState(state));
        return proof.toString();
    }

    public static Anchor fromWitness(String evidence) throws IOException {
        SnbtFields proof=legacyProof(evidence);
        String version=proof.get("Version");
        if (!older(version)) throw new IOException("Unknown embedded anchor source version");
        boolean oldest=OLDEST.equals(version);
        int min=oldest?Short.MIN_VALUE:-30000000, max=oldest?Short.MAX_VALUE:29999999;
        int x=tagged(proof,"X","",min,max), y=tagged(proof,"Y","",0,255), z=tagged(proof,"Z","",min,max);
        int metadata=tagged(proof,"Meta","",0,15);
        int numeric=oldest?tagged(proof,"Native","",1,255):-1;
        String name=oldest?null:resource(proof,"Native");
        Anchor anchor=new Anchor(version,x,y,z,metadata,numeric,name);
        if ("minecraft:air".equals(name) || !proof.has("State") || !witness(anchor,proof.raw("State")).equals(proof.toString()))
            throw new IOException("Invalid portable embedded anchor");
        return anchor;
    }

    public static boolean needsTerrain(WorldObjects.Actor actor,String target) {
        return modern(target) && older(actor.version) && "minecraft:arrow".equals(actor.type) && actor.arrowAnchor!=null;
    }

    /** Return only a still-active modern attachment to the recorded exact position and old block. */
    public static String retainModern(WorldObjects.Actor actor,String marker) {
        if (marker==null || !modern(actor.version) || !"minecraft:arrow".equals(actor.type)) return null;
        try {
            SnbtFields proof=SnbtFields.parse(marker), data=SnbtFields.parse(actor.payload);
            if (!proof.has("Legacy") || !proof.has("Pos") || actor.uuid==null || !actor.uuid.equals(proof.get("UUID"))
                    || proof.keys().size()!=3 || hasOwner(data)
                    || data.integer("inGround",0)!=1 || data.integer("NoPhysics",0)!=0 || attached(data)) return null;
            tagged(data,"life","[sS]",0,1199);
            double[] live=position(data), saved=position(proof);
            for (int axis=0;axis<3;axis++) if (live[axis]!=saved[axis]) return null;
            Anchor anchor=fromWitness(marker);
            return fitsModern(anchor,live) && sameState(proof.compound("Legacy").raw("State"),data.raw("inBlockState"))
                    ? marker : null;
        } catch (IOException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static SnbtFields legacyProof(String evidence) throws IOException {
        SnbtFields proof=SnbtFields.parse(evidence);
        return proof.has("Legacy")?proof.compound("Legacy"):proof;
    }

    static String project(WorldObjects.Actor actor,String target,SnbtFields data,Terrain terrain) throws IOException {
        boolean oldest=OLDEST.equals(target);
        boolean sourceModern=modern(actor.version), targetModern=modern(target);
        boolean supported=(older(actor.version) && (older(target)||targetModern)) || (sourceModern && older(target));
        if (!supported || !"minecraft:arrow".equals(actor.type) || data.integer("inGround",0)==0) return null;
        if (terrain==null || actor.arrowAnchor==null || hasOwner(data) || attached(data)
                || (!sourceModern && data.has("LeftOwner")) || (oldest && data.integer("NoGravity",0)!=0))
            throw new IOException("No verified ownerless embedded arrow anchor");
        SnbtFields proof=legacyProof(actor.arrowAnchor);
        Anchor nativeAnchor;
        if (sourceModern) {
            if (retainModern(actor,actor.arrowAnchor)==null) throw new IOException("Modern arrow lost its earlier verified attachment");
            nativeAnchor=fromWitness(actor.arrowAnchor);
        } else {
            nativeAnchor=read(data,actor.version);
        }
        if (!proof.has("State") || !witness(nativeAnchor,proof.raw("State")).equals(proof.toString()))
            throw new IOException("Embedded arrow witness does not match its native record");
        if (oldest && (nativeAnchor.x<Short.MIN_VALUE || nativeAnchor.x>Short.MAX_VALUE
                || nativeAnchor.z<Short.MIN_VALUE || nativeAnchor.z>Short.MAX_VALUE))
            throw new IOException("Embedded arrow coordinates exceed the native 1.7 range");
        if (targetModern && !fitsModern(nativeAnchor,position(data)))
            throw new IOException("Legacy arrow attachment misses the modern collision probe");
        Cell targetBlock=terrain.at(actor,nativeAnchor);
        if (targetBlock==null || !sameState(proof.raw("State"),targetBlock.canonicalState)
                || (!targetModern && (targetBlock.metadata<0 || targetBlock.metadata>15)) || !vanilla(targetBlock.registryName)
                || "minecraft:air".equals(targetBlock.registryName))
            throw new IOException("Current native terrain does not match the embedded arrow witness");
        data.remove("ownerName");
        if (targetModern) {
            if (actor.uuid==null || actor.uuid.isEmpty()) throw new IOException("No entity UUID for the modern attachment");
            for (String field:new String[]{"xTile","yTile","zTile","inTile","inData"}) data.remove(field);
            data.raw("inBlockState",targetBlock.canonicalState);
            SnbtFields marker=new SnbtFields();
            marker.raw("Legacy",proof.toString());
            marker.raw("Pos",data.raw("Pos"));
            marker.put("UUID",actor.uuid);
            return marker.toString();
        }
        data.remove("LeftOwner");
        data.remove("inBlockState");
        if (oldest) {
            if (targetBlock.numericId<1 || targetBlock.numericId>255) throw new IOException("Embedded block ID cannot fit in 1.7");
            data.raw("inTile",(byte)targetBlock.numericId+"b");
        } else data.put("inTile",targetBlock.registryName);
        String suffix=oldest?"s":"";
        data.raw("xTile",nativeAnchor.x+suffix);
        data.raw("yTile",nativeAnchor.y+suffix);
        data.raw("zTile",nativeAnchor.z+suffix);
        data.raw("inData",targetBlock.metadata+"b");
        return proof.toString();
    }

    private static boolean hasOwner(SnbtFields data) throws IOException {
        return data.has("Owner") || data.has("OwnerUUID") || data.has("OwnerUUIDMost") || data.has("OwnerUUIDLeast")
                || !data.get("ownerName").isEmpty();
    }

    private static boolean attached(SnbtFields data) throws IOException {
        return data.has("Riding") || data.has("Passengers") && !SnbtFields.list(data.raw("Passengers")).isEmpty();
    }

    private static boolean fitsModern(Anchor anchor,double[] pos) {
        return anchor.belongsTo(ChunkKey.at(pos[0],pos[2])) && intersects(pos[0],anchor.x)
                && intersects(pos[1],anchor.y) && intersects(pos[2],anchor.z);
    }

    private static boolean intersects(double pos,int block) {
        return pos + COLLISION_PROBE > block && pos - COLLISION_PROBE < block + 1;
    }

    private static double[] position(SnbtFields data) throws IOException {
        List<String> raw=SnbtFields.list(data.raw("Pos"));
        if (raw.size()!=3) throw new IOException("Invalid embedded arrow position");
        double[] pos=new double[3];
        for (int axis=0;axis<3;axis++) {
            pos[axis]=Double.parseDouble(raw.get(axis));
            if (!Double.isFinite(pos[axis])) throw new IOException("Invalid embedded arrow position");
        }
        return pos;
    }

    private static boolean older(String version) {
        return OLDEST.equals(version) || LEGACY.equals(version);
    }

    static boolean modern(String version) {
        return "1.16.5".equals(version) || "1.18.2".equals(version) || "1.20.1".equals(version);
    }

    static boolean sameState(String first,String second) throws IOException {
        return first!=null && second!=null && canonicalState(SnbtFields.parse(first)).equals(canonicalState(SnbtFields.parse(second)));
    }

    private static String canonicalState(SnbtFields state) throws IOException {
        String name=resource(state,"Name");
        if ("minecraft:air".equals(name) || state.keys().stream().anyMatch(key->!key.equals("Name")&&!key.equals("Properties")))
            throw new IOException("Embedded arrow block state has no exact portable identity");
        return BlockSemantics.state(BlockSemantics.alias(name),BlockSemantics.properties(state));
    }

    private static String resource(SnbtFields data,String key) throws IOException {
        String raw=data.raw(key), name=data.get(key);
        if (raw==null || !(raw.startsWith("\"") || raw.startsWith("'")) || !vanilla(name))
            throw new IOException("Invalid embedded arrow block identifier");
        return name;
    }

    private static boolean vanilla(String name) {
        return name!=null && name.matches("minecraft:[a-z0-9_./-]+");
    }

    private static int tagged(SnbtFields data,String key,String suffix,int min,int max) throws IOException {
        String raw=data.raw(key);
        if (raw==null || !raw.matches("[-+]?[0-9]+"+suffix)) throw new IOException("Invalid embedded arrow " + key);
        int n=data.integer(key,0);
        if (n<min || n>max) throw new IOException("Embedded arrow " + key + " exceeds native bounds");
        return n;
    }
}
