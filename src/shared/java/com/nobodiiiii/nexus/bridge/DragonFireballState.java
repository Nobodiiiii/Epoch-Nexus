package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Native flight fields and the live ownership evidence absent from legacy saves. */
public final class DragonFireballState {
    public static final String ID = "minecraft:dragon_fireball";
    public static final String CLOUD_ORIGIN = "NexusDragonFireballOrigin";
    public static final String CLOUD_IDENTITY = "NexusDragonFireballCloud";
    private static final String UNOWNED_LEFT = "@fireball_unowned_left";
    private static final List<String> VERSIONS = Arrays.asList("1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1");
    private static final List<String> FLIGHT_FIELDS = Arrays.asList(
            "direction", "life", "power", "Motion", "Owner", "LeftOwner", "HasBeenShot",
            "inGround", "xTile", "yTile", "zTile", "inTile", "Dangerous");

    private DragonFireballState() {}

    static boolean reserved(String key) { return FLIGHT_FIELDS.contains(key); }

    public static void captureCloud(WorldObjects.Actor actor) throws IOException {
        if (!"minecraft:area_effect_cloud".equals(actor.type) || !actor.payload.contains(CLOUD_ORIGIN)) return;
        SnbtFields forge = SnbtFields.parse(actor.payload).compound("ForgeData");
        if (forge.has(CLOUD_ORIGIN) && actor.uuid.equals(forge.get(CLOUD_IDENTITY)))
            actor.fireballOrigin = uuidString(forge, CLOUD_ORIGIN).toString();
    }

    static String project(WorldObjects.Actor actor, String target, SnbtFields tag, SnbtFields carry) throws IOException {
        if (!VERSIONS.contains(actor.version) || !VERSIONS.contains(target))
            throw new IOException("Unknown native fireball version");
        boolean fromOldest = LegacyFireballFlight.oldest(actor.version), toOldest = LegacyFireballFlight.oldest(target);
        if ((fromOldest || toOldest) && ID.equals(WorldObjects.canonicalType(actor.type, actor.version)))
            throw new IOException("No native dragon fireball in 1.7.10");
        boolean fromLegacy = legacy(actor.version), toLegacy = legacy(target);
        SnbtFields state = actor.fireballState == null ? new SnbtFields() : SnbtFields.parse(actor.fireballState);
        if (actor.fireballState != null && !Boolean.TRUE.equals(flag(state, "OwnerKnown")))
            throw new IOException("Dragon fireball owner was not verified");
        if (fromLegacy && actor.fireballState == null)
            throw new IOException("Legacy dragon fireball did not save its shooter");

        SnbtFields powerFields = fromOldest ? state : tag;
        String powerKey = fromOldest ? "Power" : "power";
        vector(powerFields, powerKey);
        String power = powerFields.raw(powerKey);
        double[] motion = vector(tag, "Motion");
        UUID liveOwner = state.has("Owner") ? uuidString(state, "Owner") : null;
        Integer age = integer(state, "TicksInAir");
        Integer life = integer(state, "Life");
        Boolean left = flag(state, "LeftOwner");
        Boolean shot = flag(state, "HasBeenShot");
        if (age != null && age < 0) throw new IOException("Invalid native dragon fireball age");
        if (!fromOldest) LegacyFireballFlight.requireModernTileShape(tag);
        if (fromLegacy) {
            if (!Arrays.equals(motion, vector(tag, "direction")) || age == null
                    || tag.has("Owner") || tag.has("LeftOwner") || tag.has("HasBeenShot"))
                throw new IOException("Unverified legacy dragon fireball flight state");
            if (fromOldest) {
                life = LegacyFireballFlight.read(tag,state,carry,toOldest);
            } else {
                Integer nativeLife = integer(tag, "life");
                if (nativeLife == null || life != null && !life.equals(nativeLife))
                    throw new IOException("Conflicting legacy fireball lifetime");
                life = nativeLife;
            }
            if (!toLegacy && liveOwner != null && age < 25)
                throw new IOException("Legacy dragon fireball shooter collision grace is active");
            if (liveOwner != null) left = age >= 25;
            else if (left == null) {
                Boolean archivedLeft = flag(carry,UNOWNED_LEFT);
                left = archivedLeft == null ? age >= 25 : archivedLeft;
            }
        } else {
            if (tag.has("direction") || tag.has("life")) throw new IOException("Unexpected legacy dragon fireball fields");
            UUID nativeOwner = tag.has("Owner") ? uuidArray(tag.raw("Owner")) : null;
            if (actor.fireballState != null && !Objects.equals(liveOwner, nativeOwner))
                throw new IOException("Conflicting dragon fireball owner");
            liveOwner = nativeOwner;
            boolean nativeLeft = Boolean.TRUE.equals(flag(tag, "LeftOwner"));
            if (left != null && left != nativeLeft) throw new IOException("Conflicting dragon fireball shooter grace");
            left = nativeLeft;
            Boolean nativeShot = flag(tag, "HasBeenShot");
            if (shotField(actor.version) ? nativeShot == null || shot != null && !shot.equals(nativeShot) : nativeShot != null)
                throw new IOException("Conflicting dragon fireball shot state");
            if (nativeShot != null) shot = nativeShot;
            if (toLegacy && liveOwner != null && !left)
                throw new IOException("Fireball has not left its owner's vehicle");
        }
        if (Boolean.FALSE.equals(shot) && !shotField(target))
            throw new IOException("Target version cannot preserve an unlaunched dragon fireball");

        state.raw("OwnerKnown", "1b");
        if (liveOwner == null) state.remove("Owner");
        else state.put("Owner", liveOwner.toString());
        if (life != null) state.number("Life", life);
        state.raw("LeftOwner", left ? "1b" : "0b");
        state.raw("HasBeenShot", Boolean.FALSE.equals(shot) ? "0b" : "1b");
        carry.raw(UNOWNED_LEFT,toLegacy && liveOwner == null ? state.raw("LeftOwner") : null);
        if (toLegacy) {
            if (age == null || liveOwner != null && age < 25 && !fromLegacy) age = left ? 25 : 0;
            state.number("TicksInAir", age);
            tag.raw("direction", tag.raw("Motion"));
            tag.remove("Owner");
            tag.remove("LeftOwner");
            if (toOldest) {
                LegacyFireballFlight.write(tag,state,carry,fromOldest,power,life);
            } else {
                state.number("Life", life == null ? 0 : life);
                tag.number("life", life == null ? 0 : life);
            }
        } else {
            tag.remove("direction");
            tag.remove("life");
            tag.raw("Owner", liveOwner == null ? null : uuidArray(liveOwner));
            tag.raw("LeftOwner", left ? "1b" : null);
        }
        if (!toOldest) tag.raw("power",power);
        tag.raw("HasBeenShot", shotField(target) ? state.raw("HasBeenShot") : null);
        return state.toString();
    }

    private static boolean legacy(String version) { return "1.12.2".equals(version) || LegacyFireballFlight.oldest(version); }

    private static boolean shotField(String version) { return "1.18.2".equals(version) || "1.20.1".equals(version); }

    static Boolean flag(SnbtFields tag, String key) throws IOException {
        if (!tag.has(key)) return null;
        String raw = tag.raw(key);
        if (!raw.matches("[01][bB]")) throw new IOException("Invalid native dragon fireball flag " + key);
        return raw.charAt(0) == '1';
    }

    static Integer integer(SnbtFields tag, String key) throws IOException {
        if (!tag.has(key)) return null;
        if (!tag.raw(key).matches("[-+]?(?:0|[1-9][0-9]*)")) throw new IOException("Invalid dragon fireball int " + key);
        return tag.integer(key, 0);
    }

    static double[] vector(SnbtFields tag, String key) throws IOException {
        List<String> raw = SnbtFields.list(tag.raw(key));
        if (raw.size() != 3) throw new IOException("Invalid dragon fireball vector " + key);
        double[] values = new double[3];
        for (int i = 0; i < 3; i++) {
            String axis = raw.get(i);
            if (!axis.matches("[-+]?(?:(?:[0-9]+(?:\\.[0-9]*)?)|(?:\\.[0-9]+))(?:[eE][-+]?[0-9]+)?[dD]"))
                throw new IOException("Invalid dragon fireball double " + key);
            values[i] = Double.parseDouble(axis.substring(0, axis.length() - 1));
            if (!Double.isFinite(values[i])) throw new IOException("Non-finite dragon fireball vector " + key);
        }
        return values;
    }

    static UUID uuidString(SnbtFields tag, String key) throws IOException {
        try {
            String value = tag.get(key);
            UUID id = UUID.fromString(value);
            if (!value.equals(id.toString())) throw new IllegalArgumentException();
            return id;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid dragon fireball UUID " + key, invalid);
        }
    }

    static UUID uuidArray(String raw) throws IOException {
        try { return ActorTreeIdentity.uuidArray(raw); }
        catch (IOException invalid) { throw new IOException("Invalid native dragon fireball owner UUID", invalid); }
    }

    static String uuidArray(UUID id) {
        long high = id.getMostSignificantBits(), low = id.getLeastSignificantBits();
        return "[I;" + (int) (high >> 32) + "," + (int) high + "," + (int) (low >> 32) + "," + (int) low + "]";
    }
}
