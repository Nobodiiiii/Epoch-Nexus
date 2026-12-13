package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** Fields of 1.7.10's embedded fireball implementation, unavailable to later simulators. */
final class LegacyFireballFlight {
    private static final String OLDEST = "1.7.10";
    private static final String ARCHIVE = "@fireball_1710";
    private static final String LIFE = "@fireball_112_life";
    private static final List<String> ROOT_FIELDS = Arrays.asList("inGround", "xTile", "yTile", "zTile", "inTile");

    private LegacyFireballFlight() {}

    static boolean oldest(String version) { return OLDEST.equals(version); }

    static Integer read(SnbtFields tag, SnbtFields live, SnbtFields carry, boolean sameVersion) throws IOException {
        if (tag.has("life") || tag.has("power")) throw new IOException("Unexpected newer fireball fields in 1.7.10");
        boolean grounded = verify(tag,live);
        Integer life = DragonFireballState.integer(carry,LIFE);
        if (!sameVersion) {
            if (grounded) throw new IOException("Embedded 1.7.10 fireball needs its native block contact");
            SnbtFields archived = new SnbtFields();
            for (String field : ROOT_FIELDS) {
                archived.raw(field,tag.raw(field));
                tag.remove(field);
            }
            archived.raw("TicksAlive",live.raw("TicksAlive"));
            archived.raw("Tile",live.raw("Tile"));
            carry.raw(ARCHIVE,archived.toString());
            carry.remove(LIFE);
            live.remove("TicksAlive");
            live.remove("Tile");
        } else carry.remove(ARCHIVE);
        live.remove("Power");
        return life;
    }

    static void write(SnbtFields tag, SnbtFields live, SnbtFields carry, boolean sameVersion, String power,
                      Integer life) throws IOException {
        if (!sameVersion) {
            if (carry.has(ARCHIVE)) {
                SnbtFields archived = carry.compound(ARCHIVE);
                if (verify(archived,archived)) throw new IOException("Cannot activate archived embedded fireball");
                for (String field : ROOT_FIELDS) tag.raw(field,archived.raw(field));
                live.raw("TicksAlive",archived.raw("TicksAlive"));
                live.raw("Tile",archived.raw("Tile"));
            } else {
                tag.raw("inGround","0b");
                tag.raw("inTile","0b");
                for (String axis : Arrays.asList("xTile", "yTile", "zTile")) tag.raw(axis,"-1s");
                live.number("TicksAlive",0);
                live.remove("Tile");
            }
            carry.remove(ARCHIVE);
        }
        if (life != null) carry.number(LIFE,life);
        else carry.remove(LIFE);
        tag.remove("life");
        tag.remove("power");
        live.raw("Power",power);
        live.remove("Life");
    }

    static void requireModernTileShape(SnbtFields tag) throws IOException {
        for (String field : ROOT_FIELDS) {
            if (tag.has(field)) throw new IOException("Unexpected embedded tile field on a newer fireball");
        }
    }

    private static boolean verify(SnbtFields tag, SnbtFields live) throws IOException {
        Boolean grounded = DragonFireballState.flag(tag,"inGround");
        Integer alive = DragonFireballState.integer(live,"TicksAlive");
        if (grounded == null || alive == null || alive < 0 || grounded && alive >= 600)
            throw new IOException("Unverified 1.7.10 fireball embedded lifetime");
        int x = narrow(tag,"xTile","[sS]",Short.MIN_VALUE,Short.MAX_VALUE);
        int y = narrow(tag,"yTile","[sS]",Short.MIN_VALUE,Short.MAX_VALUE);
        int z = narrow(tag,"zTile","[sS]",Short.MIN_VALUE,Short.MAX_VALUE);
        int block = narrow(tag,"inTile","[bB]",Byte.MIN_VALUE,Byte.MAX_VALUE);
        if (live.has("Tile")) {
            SnbtFields tile = live.compound("Tile");
            int fullX = tileCoordinate(tile,"X"), fullY = tileCoordinate(tile,"Y"), fullZ = tileCoordinate(tile,"Z");
            int fullBlock = tileCoordinate(tile,"Block");
            if ((short)fullX != x || (short)fullY != y || (short)fullZ != z || (byte)fullBlock != block
                    || fullBlock < 0 || fullBlock > 4095 || grounded && (fullY < 0 || fullY >= 256))
                throw new IOException("Embedded fireball tile disagrees with its live witness");
        } else if (grounded) throw new IOException("Missing original embedded fireball tile witness");
        return grounded;
    }

    private static int tileCoordinate(SnbtFields tile, String field) throws IOException {
        Integer value = DragonFireballState.integer(tile,field);
        if (value == null) throw new IOException("Incomplete embedded fireball tile witness");
        return value;
    }

    private static int narrow(SnbtFields tag, String field, String suffix, int min, int max) throws IOException {
        if (!tag.has(field) || !tag.raw(field).matches("-?(?:0|[1-9][0-9]*)" + suffix))
            throw new IOException("Invalid native embedded fireball field " + field);
        int value = tag.integer(field,0);
        if (value < min || value > max) throw new IOException("Invalid native embedded fireball value " + field);
        return value;
    }
}
