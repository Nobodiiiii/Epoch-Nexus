package com.nobodiiiii.nexus.terrain;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Public environment and interface discovery. No native object, inventory or machine data. */
public record TerrainCell(State state, List<Box> collision, int flags, int fluid, int light, int ports, long provider) {
    // Fluid depth is measured in sixteenths. A contained fluid keeps its own solid collision.
    public static final int AIR = 1, OPAQUE = 2, LAND = 4, WATER = 8, LAVA = 16, FALLING = 32, HAZARD = 64;
    /** A base page establishes identity and air only. Geometry, ports and light need a detail sample. */
    public static final int BASIC = 128, UNAVAILABLE=256;
    public static final int MAX_BOXES = 16;
    public static final List<Box> EMPTY = List.of();
    public static final List<Box> FULL = List.of(new Box(0,0,0,1,1,1));
    public static final State ANONYMOUS = new State("", Map.of());
    public static final State AIR_STATE = new State("minecraft:air",Map.of());
    public static final TerrainCell BASIC_AIR = new TerrainCell(AIR_STATE,EMPTY,BASIC | AIR,0,0);
    public static final TerrainCell OPEN = new TerrainCell(ANONYMOUS, EMPTY, AIR | LAND, 0, 0);
    public static final TerrainCell SOLID = new TerrainCell(ANONYMOUS, FULL, OPAQUE, 0, 0);
    // No positive or negative assertion about occupancy, opacity, hazard, light or shape.
    public static final TerrainCell UNKNOWN = new TerrainCell(ANONYMOUS, EMPTY, UNAVAILABLE, 0, 0);

    public TerrainCell(State state, List<Box> collision, int flags, int fluid, int light) {
        this(state,collision,flags,fluid,light,0);
    }
    public TerrainCell(State state, List<Box> collision, int flags, int fluid, int light,int ports) {
        this(state,collision,flags,fluid,light,ports,0);
    }

    public TerrainCell {
        Objects.requireNonNull(state);
        collision = List.copyOf(collision);
        if (provider<0 || provider!=0 && ports==0 || collision.size() > MAX_BOXES || (flags & ~511) != 0
            || (flags & UNAVAILABLE)!=0 && (flags!=UNAVAILABLE || !state.equals(ANONYMOUS) || !collision.isEmpty() || ports!=0 || light!=0)
            || (light & ~255) != 0 || (ports >>> 21) != 0
            || (flags & BASIC) != 0 && ((flags & ~(BASIC|AIR)) != 0 || !collision.isEmpty() || ports != 0 || light != 0)
            || (flags & (WATER | LAVA)) == (WATER | LAVA) || fluid < 0 || fluid > 16
            || ((flags & (WATER | LAVA)) == 0) != (fluid == 0)
            || (fluid == 0 && (flags & FALLING) != 0)
            || (flags & AIR) != 0 && (!collision.isEmpty() || fluid != 0 || (flags & OPAQUE) != 0))
            throw new IllegalArgumentException("Invalid terrain sample");
    }

    public int sky() { return light >>> 4; }
    public int block() { return light & 15; }
    public boolean has(int flag) { return (flags & flag) != 0; }
    public boolean detailed() { return !has(BASIC | UNAVAILABLE); }

    static TerrainCell basic(State id) {
        if (id.name().isEmpty()) return UNKNOWN;
        return AIR_STATE.equals(id) ? BASIC_AIR : new TerrainCell(id,EMPTY,BASIC,0,0);
    }

    /** Three bits (items, fluids, energy) for each of unsided, down, up, north, south, west, east. */
    public int capabilities(int face) { return capabilities(ports, face); }
    public static int capabilities(int ports, int face) {
        return face < -1 || face > 5 ? 0 : (ports >>> (3 * (face+1))) & 7;
    }
    public static int mask(int ports) {
        int present = 0;
        for (int bits=ports; bits!=0; bits >>>= 3) present |= bits;
        return present & 7;
    }
    public TerrainCell lit(int sky, int block) {
        if (has(UNAVAILABLE)) return UNKNOWN;
        int sample = ((sky & 15) << 4) | (block & 15);
        return light == sample ? this : new TerrainCell(state, collision, flags, fluid, sample, ports,provider);
    }

    /** Names are observable without instantiating a block. Only lossless vanilla states may resolve. */
    public record State(String name, Map<String,String> properties, boolean exact) {
        private static final Pattern NAME = Pattern.compile("[a-z0-9_.-]{1,64}:[a-z0-9_./-]{1,158}");
        private static final Pattern VALUE = Pattern.compile("[a-z0-9_\\-]{1,48}");
        public State(String name, Map<String,String> properties) {
            this(name,properties,!name.isEmpty());
        }
        public static State reference(String name) {
            return name == null || name.length() > 160 || !NAME.matcher(name).matches()
                ? ANONYMOUS : new State(name,Map.of(),false);
        }
        public State {
            if (exact && !name.startsWith("minecraft:") || !exact && !properties.isEmpty() || properties.size()>16
                || name.length()>160 || !name.isEmpty() && !NAME.matcher(name).matches())
                throw new IllegalArgumentException("Invalid terrain identity");
            for (var pair : properties.entrySet())
                if (!VALUE.matcher(pair.getKey()).matches() || !VALUE.matcher(pair.getValue()).matches())
                    throw new IllegalArgumentException("Invalid terrain property");
            properties = Map.copyOf(properties);
        }
    }

    /** Block-local, including collision that extends into neighbouring cells. */
    public record Box(float x0, float y0, float z0, float x1, float y1, float z1) {
        public Box {
            if (!(x0 >= -4 && y0 >= -4 && z0 >= -4 && x1 <= 5 && y1 <= 5 && z1 <= 5
                && x1 > x0 && y1 > y0 && z1 > z0)) throw new IllegalArgumentException("Invalid collision box");
        }
        public static Box of(double x0, double y0, double z0, double x1, double y1, double z1) {
            return new Box((float)x0, (float)y0, (float)z0, (float)x1, (float)y1, (float)z1);
        }
    }
}
