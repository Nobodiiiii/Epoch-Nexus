package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Shared native flight and render fields of stock thrown projectiles. */
public final class SnowballPayload {
    public static final String ID = "minecraft:snowball";
    public static final String EXPERIENCE_BOTTLE = "minecraft:experience_bottle";
    private static final String DISPLAY = "@snowball_display";
    private static final String LEGACY_OWNER_NAME = "@snowball_owner_name";
    private static final String UNOWNED_LEFT = "@snowball_unowned_left";
    private static final List<String> VERSIONS = Arrays.asList("1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1");
    private static final List<String> TILES = Arrays.asList("xTile", "yTile", "zTile", "inTile", "inGround");
    private static final List<String> LEGACY_FIELDS = Arrays.asList("xTile", "yTile", "zTile", "inTile", "inGround", "shake", "ownerName");

    private SnowballPayload() {}

    static boolean supported(String type) {
        return ID.equals(type) || EXPERIENCE_BOTTLE.equals(type) || EggPayload.ID.equals(type) || EnderPearlPayload.ID.equals(type);
    }

    static String project(WorldObjects.Actor actor, String target, SnbtFields tag, SnbtFields carry) throws IOException {
        String source = actor.version;
        if (!VERSIONS.contains(source) || !VERSIONS.contains(target)) throw new IOException("Unknown native snowball version");
        boolean fromOld = legacy(source), toOld = legacy(target), same = source.equals(target);
        SnbtFields observed = actor.throwableState == null ? new SnbtFields() : SnbtFields.parse(actor.throwableState);
        if ((actor.throwableState != null || fromOld) && !Boolean.TRUE.equals(flag(observed,"OwnerKnown")))
            throw new IOException("Historical snowball has no verified shooter state");
        DragonFireballState.vector(tag,"Motion");
        UUID owner = observed.has("Owner") ? DragonFireballState.uuidString(observed,"Owner") : null;
        boolean left;
        boolean shot = true;
        if (fromOld) {
            if (tag.has("Owner") || tag.has("LeftOwner") || tag.has("HasBeenShot"))
                throw new IOException("Unexpected modern native snowball flags in legacy data");
            verifyLegacy(source,tag,observed);
            String name = string(tag,"ownerName");
            if (owner == null && !name.isEmpty()) throw new IOException("Snowball name has no observed shooter UUID");
            boolean grounded = Boolean.TRUE.equals(flag(tag,"inGround"));
            boolean settled = !observed.has("Ignored") && (owner == null
                    || oldest(source) && integer(observed,"TicksInAir") >= 5
                    || !oldest(source) && integer(observed,"TicksExisted") >= 2);
            if (!same && (grounded || !settled || !toOld && tag.integer("shake",0) != 0))
                throw new IOException("Snowball's active legacy collision or embedded state requires its source version");
            Boolean archivedLeft = owner == null ? flag(carry,UNOWNED_LEFT) : null;
            left = archivedLeft == null ? settled : archivedLeft;
            if (!same) {
                rememberLegacy(source,tag,observed,carry);
                if (owner != null && !name.isEmpty()) {
                    SnbtFields savedName = new SnbtFields();
                    savedName.put("Owner",owner.toString());
                    savedName.put("Name",name);
                    carry.raw(LEGACY_OWNER_NAME,savedName.toString());
                } else carry.remove(LEGACY_OWNER_NAME);
            }
        } else {
            for (String field : LEGACY_FIELDS) if (tag.has(field)) throw new IOException("Unexpected legacy snowball field " + field);
            UUID nativeOwner = tag.has("Owner") ? DragonFireballState.uuidArray(tag.raw("Owner")) : null;
            left = Boolean.TRUE.equals(flag(tag,"LeftOwner"));
            Boolean actualShot = flag(tag,"HasBeenShot");
            if (shotField(source) != (actualShot != null)) throw new IOException("Missing or unexpected native snowball launch flag");
            if (actualShot != null) shot = actualShot;
            if (actor.throwableState != null && (!Objects.equals(nativeOwner,owner)
                    || differs(observed,"LeftOwner",left) || actualShot != null && differs(observed,"HasBeenShot",shot)))
                throw new IOException("Conflicting live and native snowball state");
            owner = nativeOwner;
            if (toOld && owner != null && !left) throw new IOException("Snowball has not cleared its owner's vehicle");
            if (!shot && !shotField(target)) throw new IOException("Target cannot retain an unlaunched snowball");
        }

        SnbtFields result = new SnbtFields();
        result.raw("OwnerKnown","1b");
        if (owner != null) result.put("Owner",owner.toString());
        if (toOld) {
            if (oldest(target) && Boolean.TRUE.equals(flag(tag,"NoGravity")))
                throw new IOException("Snowball without gravity requires a newer native version");
            boolean pearl=EnderPearlPayload.ID.equals(WorldObjects.canonicalType(actor.type,source));
            restoreLegacy(target,tag,carry,result,observed,owner,fromOld,same,pearl);
            for (String field : Arrays.asList("Owner","LeftOwner","HasBeenShot")) tag.remove(field);
            carry.raw(UNOWNED_LEFT,owner == null ? left ? "1b" : "0b" : null);
        } else {
            for (String field : LEGACY_FIELDS) tag.remove(field);
            tag.raw("Owner",owner == null ? null : DragonFireballState.uuidArray(owner));
            tag.raw("LeftOwner",left ? "1b" : null);
            result.raw("LeftOwner",left ? "1b" : "0b");
            tag.raw("HasBeenShot",shotField(target) ? shot ? "1b" : "0b" : null);
            if (shotField(target)) result.raw("HasBeenShot",tag.raw("HasBeenShot"));
            carry.remove(UNOWNED_LEFT);
        }
        return result.toString();
    }

    /** Only an actual native display stack can replace a previously carried cosmetic value. */
    static String displayItem(WorldObjects.Actor actor, String target, SnbtFields tag, SnbtFields carry) throws IOException {
        String raw = tag.raw("Item");
        if (legacy(actor.version) && raw != null) throw new IOException("Unexpected display stack on an old snowball");
        String display = legacy(actor.version) ? carry.raw(DISPLAY) : raw;
        if (display != null) {
            SnbtFields stack = SnbtFields.parse(display);
            if (string(stack,"id").isEmpty() || !stack.has("Count") || !stack.raw("Count").matches("1[bB]"))
                throw new IOException("Invalid native snowball display stack");
        }
        if (legacy(target)) {
            tag.remove("Item");
            carry.raw(DISPLAY,display);
            return null;
        }
        if (raw == null && display != null) tag.raw("Item",display);
        carry.remove(DISPLAY);
        return display;
    }

    private static void rememberLegacy(String source, SnbtFields tag, SnbtFields observed, SnbtFields carry) {
        SnbtFields saved = new SnbtFields();
        for (String key : TILES) saved.raw(key,tag.raw(key));
        for (String key : Arrays.asList("TicksInAir","TicksInGround","TicksExisted","IgnoreTime","Tile"))
            saved.raw(key,observed.raw(key));
        carry.raw(archive(source),saved.toString());
    }

    private static void restoreLegacy(String target, SnbtFields tag, SnbtFields carry, SnbtFields result,
                                      SnbtFields observed, UUID owner, boolean fromOld, boolean same, boolean pearl) throws IOException {
        String savedKey = archive(target);
        SnbtFields saved = carry.compound(savedKey);
        if (!same) {
            if (saved.empty()) {
                for (String key : Arrays.asList("xTile","yTile","zTile")) tag.raw(key,oldest(target) ? "-1s" : "-1");
                tag.raw("inGround","0b");
                tag.raw("inTile",oldest(target) ? "0b" : SnbtFields.quote("minecraft:air"));
            } else {
                if (!Boolean.FALSE.equals(flag(saved,"inGround"))) throw new IOException("Archived embedded snowball cannot be activated");
                for (String key : TILES) tag.raw(key,saved.raw(key));
            }
            tag.raw("shake",fromOld ? tag.raw("shake") : "0b");
            SnbtFields storedName = carry.compound(LEGACY_OWNER_NAME);
            String name = owner != null && storedName.has("Name") && owner.toString().equals(storedName.get("Owner"))
                    ? string(storedName,"Name") : "";
            tag.put("ownerName",name);
        }
        SnbtFields legacyState = same ? observed : saved;
        int air = fromOld ? integer(observed,"TicksInAir") : legacyState.integer("TicksInAir",0);
        result.number("TicksInAir",!same && oldest(target) && owner != null ? Math.max(5,air) : air);
        result.number("TicksInGround",legacyState.integer("TicksInGround",0));
        result.raw("Tile",legacyState.raw("Tile"));
        if (!oldest(target)) {
            int age = legacyState.integer("TicksExisted",0);
            boolean clearInitialIgnore=!same && (owner!=null || pearl && saved.empty());
            result.number("TicksExisted",clearInitialIgnore ? Math.max(2,age) : age);
            result.number("IgnoreTime",legacyState.integer("IgnoreTime",0));
            result.raw("Ignored",legacyState.raw("Ignored"));
        }
        verifyLegacy(target,tag,result);
        carry.remove(savedKey);
        carry.remove(LEGACY_OWNER_NAME);
    }

    private static void verifyLegacy(String version, SnbtFields tag, SnbtFields state) throws IOException {
        boolean oldest = oldest(version);
        Boolean grounded = flag(tag,"inGround");
        int groundTicks = integer(state,"TicksInGround");
        if (grounded == null || integer(state,"TicksInAir") < 0 || groundTicks < 0 || grounded && groundTicks >= 1200)
            throw new IOException("Invalid native snowball embedded lifetime");
        if (!oldest) {
            if (integer(state,"TicksExisted") < 0) throw new IOException("Invalid native snowball age");
            integer(state,"IgnoreTime");
            if (state.has("Ignored")) DragonFireballState.uuidString(state,"Ignored");
        }
        int x = tileCoordinate(tag,"xTile",oldest), y = tileCoordinate(tag,"yTile",oldest), z = tileCoordinate(tag,"zTile",oldest);
        int block = oldest ? narrow(tag,"inTile","[bB]",Byte.MIN_VALUE,Byte.MAX_VALUE) : 0;
        String name = oldest ? "" : string(tag,"inTile");
        narrow(tag,"shake","[bB]",Byte.MIN_VALUE,Byte.MAX_VALUE);
        if (!state.has("Tile")) {
            if (grounded) throw new IOException("Missing original snowball tile witness");
            return;
        }
        SnbtFields tile = state.compound("Tile");
        int fullX = integer(tile,"X"), fullY = integer(tile,"Y"), fullZ = integer(tile,"Z");
        boolean matches;
        if (oldest) {
            int fullBlock = integer(tile,"Block");
            matches = fullBlock >= 0 && fullBlock <= 4095 && (byte)fullBlock == block
                    && (short)fullX == x && (short)fullY == y && (short)fullZ == z;
        } else matches = fullX == x && fullY == y && fullZ == z && string(tile,"Block").equals(name);
        if (!matches || grounded && (fullY < 0 || fullY >= 256)) throw new IOException("Snowball tile disagrees with its live witness");
    }

    private static int tileCoordinate(SnbtFields tag, String key, boolean oldest) throws IOException {
        return oldest ? narrow(tag,key,"[sS]",Short.MIN_VALUE,Short.MAX_VALUE) : integer(tag,key);
    }

    private static int narrow(SnbtFields tag, String key, String width, int min, int max) throws IOException {
        if (!tag.has(key) || !tag.raw(key).matches("-?(?:0|[1-9][0-9]*)" + width))
            throw new IOException("Invalid native snowball field " + key);
        int number = tag.integer(key,0);
        if (number < min || number > max) throw new IOException("Invalid native snowball width " + key);
        return number;
    }

    private static int integer(SnbtFields tag, String key) throws IOException {
        Integer number = DragonFireballState.integer(tag,key);
        if (number == null) throw new IOException("Missing native snowball cursor " + key);
        return number;
    }

    private static String string(SnbtFields tag, String key) throws IOException {
        String raw = tag.raw(key);
        if (raw == null || !(raw.startsWith("\"") || raw.startsWith("'")))
            throw new IOException("Invalid native snowball string " + key);
        return tag.get(key);
    }

    private static Boolean flag(SnbtFields tag, String key) throws IOException { return DragonFireballState.flag(tag,key); }

    private static boolean differs(SnbtFields tag, String key, boolean value) throws IOException {
        Boolean observed = flag(tag,key);
        return observed != null && observed != value;
    }

    private static boolean legacy(String version) { return oldest(version) || "1.12.2".equals(version); }
    private static boolean oldest(String version) { return "1.7.10".equals(version); }
    private static boolean shotField(String version) { return "1.18.2".equals(version) || "1.20.1".equals(version); }
    private static String archive(String version) { return "@snowball_" + version; }
}
