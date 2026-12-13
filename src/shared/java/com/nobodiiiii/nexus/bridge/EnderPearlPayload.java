package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/** Pearl flight and the native provenance of a transferred projectile or its relocated actor. */
public final class EnderPearlPayload {
    public static final String ID="minecraft:ender_pearl";
    public static final String TRANSFER="NexusPearlTransfer";
    public static final String HELD="Held";
    public static final String ARRIVAL="NexusPearlArrival";
    public static final String MITE="NexusPearlMite";
    public static final String DEATH_DROP="NexusPearlDeathDrop";
    public static final String OWNER_KIND="OwnerKind";
    public static final String PLAYER="Player";
    public static final String THROWER_KNOWN="PearlThrowerKnown";
    public static final String THROWER="PearlThrower";
    private static final String V112="1.12.2";
    private static final String V1710="1.7.10";
    private static final String V112_THROWER="@pearl_112_thrower";
    private static final List<String> VERSIONS=Arrays.asList("1.7.10",V112,"1.16.5","1.18.2","1.20.1");
    private static final List<String> PORTAL_STATE=Arrays.asList("PearlPortal","PearlPortalCounter","PearlPortalDirection",
            "PearlPortalLatched","PearlPortalEntrance");

    private EnderPearlPayload() {}

    public static void captureArrival(WorldObjects.Actor actor) throws IOException {
        boolean arrival=actor.payload.contains(ARRIVAL);
        boolean mite=actor.payload.contains(MITE) && EndermitePayload.ID.equals(WorldObjects.canonicalType(actor.type,actor.version));
        boolean drop=actor.payload.contains(DEATH_DROP) && deathDropType(actor);
        actor.pearlArrival=null;
        actor.pearlMiteOrigin=null;
        actor.pearlDeathOrigin=null;
        if (!arrival && !mite && !drop) return;
        SnbtFields tag=SnbtFields.parse(actor.payload);
        if (arrival) actor.pearlArrival=boundOrigin(tag,actor.uuid,ARRIVAL);
        if (mite) actor.pearlMiteOrigin=boundOrigin(tag,actor.uuid,MITE);
        if (drop) actor.pearlDeathOrigin=boundOrigin(tag,actor.uuid,DEATH_DROP);
    }

    public static void captureOwner(WorldObjects.Actor actor) throws IOException {
        actor.pearlOwner=null;
        if (!ID.equals(WorldObjects.canonicalType(actor.type,actor.version)) || actor.throwableState==null) return;
        SnbtFields state=SnbtFields.parse(actor.throwableState);
        if (Boolean.TRUE.equals(DragonFireballState.flag(state,"OwnerKnown")) && state.has("Owner"))
            actor.pearlOwner=DragonFireballState.uuidString(state,"Owner").toString();
    }

    static void verifyArrival(SnbtFields tag,WorldObjects.Actor actor) throws IOException {
        if (actor.pearlArrival!=null && !actor.pearlArrival.equals(boundOrigin(tag,actor.uuid,ARRIVAL)))
            throw new IOException("Relocated actor lost its native pearl arrival identity");
        if (actor.pearlMiteOrigin!=null && (!EndermitePayload.ID.equals(WorldObjects.canonicalType(actor.type,actor.version))
                || !actor.pearlMiteOrigin.equals(boundOrigin(tag,actor.uuid,MITE))))
            throw new IOException("Endermite lost its native player pearl origin");
        if (actor.pearlDeathOrigin!=null && (!deathDropType(actor)
                || !actor.pearlDeathOrigin.equals(boundOrigin(tag,actor.uuid,DEATH_DROP))))
            throw new IOException("Death drop lost its native player pearl origin");
    }

    private static boolean deathDropType(WorldObjects.Actor actor) {
        String type=WorldObjects.canonicalType(actor.type,actor.version);
        return "minecraft:item".equals(type) || ExperienceOrbPayload.ID.equals(type);
    }

    private static String boundOrigin(SnbtFields tag,String uuid,String key) throws IOException {
        SnbtFields marker=tag.compound("ForgeData").compound(key);
        return uuid!=null && uuid.equals(marker.get("UUID")) ? DragonFireballState.uuidString(marker,"Pearl").toString() : null;
    }

    static void verifyNestedTransfer(SnbtFields root,String source) throws IOException {
        Deque<SnbtFields> pending=new ArrayDeque<>();
        addAttachments(root,pending);
        while (!pending.isEmpty()) {
            SnbtFields member=pending.removeLast();
            if (ID.equals(WorldObjects.canonicalType(member.get("id"),source)))
                throw new IOException("Attached ender pearl needs its own flight witness before cross-version restoration");
            addAttachments(member,pending);
        }
    }

    private static void addAttachments(SnbtFields entity,Deque<SnbtFields> pending) throws IOException {
        if (entity.has("Riding")) pending.add(entity.compound("Riding"));
        if (entity.has("Passengers"))
            for (String passenger:SnbtFields.list(entity.raw("Passengers"))) pending.add(SnbtFields.parse(passenger));
    }

    static String project(WorldObjects.Actor actor,String target,SnbtFields tag,SnbtFields carry) throws IOException {
        SnbtFields observed=actor.throwableState==null ? new SnbtFields() : SnbtFields.parse(actor.throwableState);
        UUID collisionOwner=collisionOwner(actor.version,observed);
        boolean crossing=!target.equals(actor.version);
        UUID owner=null;
        if (observed.has("Owner")) owner=DragonFireballState.uuidString(observed,"Owner");
        if (tag.has("Owner")) owner=DragonFireballState.uuidArray(tag.raw("Owner"));
        if (actor.pearlOwner!=null && (owner==null || !actor.pearlOwner.equals(owner.toString())))
            throw new IOException("Ender pearl owner differs from its saved native identity");
        SnbtFields forge=tag.compound("ForgeData");
        String original=transferSource(tag,actor.uuid);
        SnbtFields prior=forge.compound(TRANSFER);
        boolean stagedOwner=original!=null && prior.has("Owner");
        if (stagedOwner && !DragonFireballState.uuidString(prior,"Owner").equals(owner))
            throw new IOException("The current native owner no longer matches the staged pearl");
        String kind=observed.get(OWNER_KIND);
        if (observed.has(OWNER_KIND) && (owner==null || !"player".equals(kind) && !"actor".equals(kind)))
            throw new IOException("Unverified ender pearl owner kind");
        if (stagedOwner) {
            String stagedKind=Boolean.TRUE.equals(DragonFireballState.flag(prior,PLAYER)) ? "player" : "actor";
            if (!kind.isEmpty() && !stagedKind.equals(kind)) throw new IOException("Staged ender pearl changed owner kind");
            kind=stagedKind;
        }
        if (crossing && (owner!=null && (kind.isEmpty() || "actor".equals(kind) && (V1710.equals(target) || V1710.equals(actor.version)))
                || collisionOwner!=null && !collisionOwner.equals(owner)))
            throw new IOException("This owned ender pearl needs its native effect path");
        if (crossing && Boolean.FALSE.equals(DragonFireballState.flag(tag,"HasBeenShot")))
            throw new IOException("Unlaunched ender pearl requires its original native launch event");
        Boolean portal=DragonFireballState.flag(observed,"PearlPortal");
        if (crossing && Boolean.TRUE.equals(portal))
            throw new IOException("Ender pearl has an active native portal transition");

        boolean held=original!=null && Boolean.TRUE.equals(DragonFireballState.flag(prior,HELD));
        if (crossing && original==null) original=actor.version;
        if (original==null || target.equals(original)) forge.remove(TRANSFER);
        else {
            SnbtFields provenance=new SnbtFields();
            provenance.put("UUID",actor.uuid);
            provenance.put("Source",original);
            if (owner!=null && !kind.isEmpty()) provenance.put("Owner",owner.toString());
            if ("player".equals(kind)) provenance.raw(PLAYER,"1b");
            if (held) provenance.raw(HELD,"1b");
            forge.raw(TRANSFER,provenance.toString());
        }
        tag.raw("ForgeData",forge.empty() ? null : forge.toString());

        SnbtFields projected=SnbtFields.parse(SnowballPayload.project(actor,target,tag,carry));
        if (!kind.isEmpty()) projected.put(OWNER_KIND,kind);
        if (crossing && V112.equals(actor.version)) {
            if (collisionOwner==null) carry.remove(V112_THROWER);
            else carry.put(V112_THROWER,collisionOwner.toString());
        }
        if (V112.equals(target)) {
            if (crossing && carry.has(V112_THROWER)) {
                UUID archived=DragonFireballState.uuidString(carry,V112_THROWER);
                if (archived.equals(owner)) collisionOwner=archived;
            }
            projected.raw(THROWER_KNOWN,"1b");
            if (collisionOwner!=null) projected.put(THROWER,collisionOwner.toString());
            carry.remove(V112_THROWER);
        }
        if (!crossing && Boolean.TRUE.equals(portal))
            for (String key:PORTAL_STATE) projected.raw(key,observed.raw(key));
        return projected.toString();
    }

    private static UUID collisionOwner(String source,SnbtFields state) throws IOException {
        if (V112.equals(source)) {
            if (!Boolean.TRUE.equals(DragonFireballState.flag(state,THROWER_KNOWN)))
                throw new IOException("Historical ender pearl has no verified original thrower state");
            return state.has(THROWER) ? DragonFireballState.uuidString(state,THROWER) : null;
        }
        if (state.has(THROWER_KNOWN) || state.has(THROWER))
            throw new IOException("Unexpected legacy ender pearl collision witness");
        return null;
    }

    public static String transferSource(String nativePayload,String uuid) throws IOException {
        return transferSource(SnbtFields.parse(nativePayload),uuid);
    }

    private static String transferSource(SnbtFields tag,String uuid) throws IOException {
        SnbtFields evidence=tag.compound("ForgeData").compound(TRANSFER);
        if (uuid==null || !uuid.equals(evidence.get("UUID"))) return null;
        String source=evidence.get("Source");
        if (!VERSIONS.contains(source))
            throw new IOException("Unknown source of a staged native ender pearl");
        DragonFireballState.flag(evidence,HELD);
        if (Boolean.TRUE.equals(DragonFireballState.flag(evidence,PLAYER)) && !evidence.has("Owner"))
            throw new IOException("Staged player pearl has no native owner UUID");
        return source;
    }
}
