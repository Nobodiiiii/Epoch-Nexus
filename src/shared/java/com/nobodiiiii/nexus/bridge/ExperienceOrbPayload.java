package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Experience orb persistence, including the native short fields and the newer stack count. */
public final class ExperienceOrbPayload {
    public static final String ID = "minecraft:experience_orb";
    public static final String IMPACT_ORIGIN = "NexusExperienceBottleImpact";
    public static final String IMPACT_ORB = "NexusExperienceBottleOrb";
    private static final List<String> TRACKING = Arrays.asList("Tick","SearchCursor","Target");
    private static final List<String> NATIVE_FIELDS = Arrays.asList("Health","Age","Value","Count");
    private static final List<String> VERSIONS = Arrays.asList("1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1");

    private ExperienceOrbPayload() {}

    static boolean reserved(String key) { return NATIVE_FIELDS.contains(key); }

    public static void captureImpact(WorldObjects.Actor actor) throws IOException {
        if (ID.equals(WorldObjects.canonicalType(actor.type,actor.version)) && actor.payload.contains(IMPACT_ORIGIN))
            actor.experienceImpact=impact(actor.uuid,SnbtFields.parse(actor.payload));
    }

    private static String impact(String uuid,SnbtFields tag) throws IOException {
        SnbtFields forge=tag.compound("ForgeData");
        if (!forge.has(IMPACT_ORIGIN) || !uuid.equals(forge.get(IMPACT_ORB))) return null;
        return DragonFireballState.uuidString(forge,IMPACT_ORIGIN).toString();
    }

    static String project(WorldObjects.Actor actor,String target,SnbtFields tag,SnbtFields carry) throws IOException {
        String source=actor.version;
        if (!VERSIONS.contains(source) || !VERSIONS.contains(target)) throw new IOException("Unknown native experience orb version");
        if (actor.experienceImpact!=null && !actor.experienceImpact.equals(impact(actor.uuid,tag)))
            throw new IOException("Experience orb impact marker belongs to a different native entity");
        SnbtFields observed=actor.experienceState==null ? new SnbtFields() : SnbtFields.parse(actor.experienceState);
        boolean sourceByte="1.7.10".equals(source), targetByte="1.7.10".equals(target);
        int health=observedShort(tag,observed,"Health",sourceByte);
        int age=observedShort(tag,observed,"Age",false);
        int value=observedShort(tag,observed,"Value",false);
        Integer countOnDisk=DragonFireballState.integer(tag,"Count");
        Integer countObserved=DragonFireballState.integer(observed,"Count");
        int count=countOnDisk==null ? 1 : countOnDisk;
        if (count<1 || countOnDisk!=null && !grouped(source) || countObserved!=null && countObserved!=count)
            throw new IOException("Conflicting native experience orb count");
        if (count!=1 && !grouped(target)) throw new IOException("Target native orb has no grouped experience count");
        Integer delay=DragonFireballState.integer(observed,"PickupDelay");
        if (delay!=null && delay<0 || grouped(source) && delay!=null && delay!=0)
            throw new IOException("Invalid native experience orb pickup delay");
        if (grouped(target) && delay!=null && delay>0)
            throw new IOException("Target would make a delayed experience orb collectible early");
        if (!source.equals(target) && !grouped(source) && delay==null)
            throw new IOException("Historical experience orb has no observed pickup delay");

        SnbtFields result=new SnbtFields();
        result.number("Health",health);
        result.number("Age",age);
        result.number("Value",value);
        result.number("Count",count);
        if (!grouped(target) && (delay!=null || grouped(source))) result.number("PickupDelay",delay==null ? 0 : delay);
        preserveTracking(source,target,observed,result,carry);
        tag.raw("Health",Integer.toString(targetByte ? (byte)health : (short)health)+"s");
        tag.raw("Age",Integer.toString((short)age)+"s");
        tag.raw("Value",Integer.toString((short)value)+"s");
        tag.raw("Count",grouped(target) ? Integer.toString(count) : null);
        return result.toString();
    }

    private static int observedShort(SnbtFields tag,SnbtFields observed,String key,boolean byteHealth) throws IOException {
        if (!tag.has(key) || !tag.raw(key).matches("-?(?:0|[1-9][0-9]*)[sS]"))
            throw new IOException("Invalid native experience orb short " + key);
        int onDisk=tag.integer(key,0);
        if (onDisk<Short.MIN_VALUE || onDisk>Short.MAX_VALUE) throw new IOException("Invalid native experience orb width " + key);
        Integer live=DragonFireballState.integer(observed,key);
        if (live==null) return byteHealth ? onDisk & 255 : onDisk;
        int narrowed=byteHealth ? (byte)(int)live : (short)(int)live;
        if (narrowed!=onDisk) throw new IOException("Native experience orb differs from its live " + key);
        return live;
    }

    private static void preserveTracking(String source,String target,SnbtFields observed,SnbtFields result,SnbtFields carry) throws IOException {
        if (source.equals(target)) {
            for (String field : TRACKING) result.raw(field,observed.raw(field));
            return;
        }
        SnbtFields saved=new SnbtFields();
        for (String field : TRACKING) saved.raw(field,observed.raw(field));
        carry.raw("@experience_tracking_" + source,saved.empty() ? null : saved.toString());
        String targetKey="@experience_tracking_" + target;
        SnbtFields previous=carry.compound(targetKey);
        for (String field : TRACKING) result.raw(field,previous.raw(field));
        carry.remove(targetKey);
    }

    private static boolean grouped(String version) { return "1.18.2".equals(version) || "1.20.1".equals(version); }
}
