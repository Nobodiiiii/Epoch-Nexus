package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** Stock egg and chicken persistence beyond their shared throwable and animal fields. */
public final class EggPayload {
    public static final String ID = "minecraft:egg";
    public static final String CHICKEN = "minecraft:chicken";
    public static final String HATCH_ORIGIN = "NexusEggHatchOrigin";
    public static final String HATCH_CHICK = "NexusEggHatchChick";
    private static final String FORCED_AGE = "@chicken_forced_age";
    private static final List<String> FIELDS = Arrays.asList("Age","ForcedAge","IsChickenJockey","EggLayTime");
    private static final List<String> VERSIONS = Arrays.asList("1.7.10","1.12.2","1.16.5","1.18.2","1.20.1");

    private EggPayload() {}

    public static void captureOrigin(WorldObjects.Actor actor) throws IOException {
        if (CHICKEN.equals(WorldObjects.canonicalType(actor.type,actor.version)) && actor.payload.contains(HATCH_ORIGIN))
            actor.eggOrigin=origin(actor.uuid,SnbtFields.parse(actor.payload));
    }

    private static String origin(String uuid,SnbtFields tag) throws IOException {
        SnbtFields forge=tag.compound("ForgeData");
        if (!forge.has(HATCH_ORIGIN) || !uuid.equals(forge.get(HATCH_CHICK))) return null;
        return DragonFireballState.uuidString(forge,HATCH_ORIGIN).toString();
    }

    static boolean reservedChickenField(String key) { return FIELDS.contains(key); }

    static String projectChicken(WorldObjects.Actor actor,String target,SnbtFields tag,SnbtFields carry) throws IOException {
        String source=actor.version;
        if (!VERSIONS.contains(source) || !VERSIONS.contains(target)) throw new IOException("Unknown native chicken version");
        if (actor.eggOrigin!=null && !actor.eggOrigin.equals(origin(actor.uuid,tag)))
            throw new IOException("Chicken hatch provenance belongs to a different native entity");
        boolean fromOld=oldest(source), toOld=oldest(target);
        Integer age=DragonFireballState.integer(tag,"Age");
        if (age==null) tag.number("Age",0);
        Boolean jockey=DragonFireballState.flag(tag,"IsChickenJockey");
        if (jockey==null) tag.raw("IsChickenJockey","0b");
        Integer timer=DragonFireballState.integer(tag,"EggLayTime");
        Integer forced=DragonFireballState.integer(tag,"ForcedAge");
        if (fromOld) {
            if (timer!=null || forced!=null) throw new IOException("Unexpected newer chicken fields in 1.7.10");
            SnbtFields nativeState=actor.chickenState==null ? new SnbtFields() : SnbtFields.parse(actor.chickenState);
            timer=DragonFireballState.integer(nativeState,"EggLayTime");
            forced=DragonFireballState.integer(carry,FORCED_AGE);
        }
        if (!source.equals(target) && timer==null)
            throw new IOException("Historical chicken has no verified egg laying timer");

        if (toOld) {
            tag.remove("EggLayTime");
            tag.remove("ForcedAge");
            if (forced!=null) carry.number(FORCED_AGE,forced);
            else carry.remove(FORCED_AGE);
            if (timer==null) return null;
            SnbtFields nativeState=new SnbtFields();
            nativeState.number("EggLayTime",timer);
            return nativeState.toString();
        }
        if (timer!=null) tag.number("EggLayTime",timer);
        tag.number("ForcedAge",forced==null ? 0 : forced);
        carry.remove(FORCED_AGE);
        return null;
    }

    private static boolean oldest(String version) { return "1.7.10".equals(version); }
}
