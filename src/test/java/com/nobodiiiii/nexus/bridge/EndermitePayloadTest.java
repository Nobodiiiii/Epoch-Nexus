package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

public final class EndermitePayloadTest {
    private static final List<String> LEGACY=Arrays.asList("1.12.2","1.16.5");
    private static final List<String> MODERN=Arrays.asList("1.18.2","1.20.1");
    private static final List<String> VERSIONS=Arrays.asList("1.12.2","1.16.5","1.18.2","1.20.1");

    public static void main(String[] args) throws Exception {
        equivalentNativeTargeting();
        validatesNativeWidthsAndReservedFields();
        attachedEndermitesStayTogether();
        bindsNativePearlOriginToItsExactEndermite();
        System.out.println("Endermite persistence passed for supported semantics, typed fields, and retained native targets");
    }

    private static void equivalentNativeTargeting() throws Exception {
        for (String source:VERSIONS) for (String target:VERSIONS) {
            String fields="Lifetime:2399,PersistenceRequired:1b"+(LEGACY.contains(source) ? ",PlayerSpawned:1b" : "");
            WorldObjects.Actor actor=actor(source,fields);
            SnbtFields projected=project(actor,target);
            check("2399".equals(projected.raw("Lifetime")) && "1b".equals(projected.raw("PersistenceRequired")),
                    "Lifetime or persistence changed from "+source+" to "+target);
            check(LEGACY.contains(target) ? "1b".equals(projected.raw("PlayerSpawned")) : !projected.has("PlayerSpawned"),
                    "Target does not implement the equivalent Enderman predicate from "+source+" to "+target);
            rejects(actor,"1.7.10");
        }
        for (String source:LEGACY) {
            WorldObjects.Actor excluded=actor(source,"Lifetime:17,PersistenceRequired:0b,PlayerSpawned:0b");
            for (String target:LEGACY) check("0b".equals(project(excluded,target).raw("PlayerSpawned")),"Known old exclusion was lost");
            for (String target:MODERN) rejects(excluded,target);
        }
        WorldObjects.Actor unsupported=actor("1.7.10","Lifetime:0");
        rejects(unsupported,"1.7.10");
        rejects(unsupported,"1.20.1");
    }

    private static void validatesNativeWidthsAndReservedFields() throws Exception {
        for (String wrong:Arrays.asList("Lifetime:27b","Lifetime:27s","Lifetime:27L","Lifetime:27.0d","Lifetime:2147483648",
                "Lifetime:-2147483649","PersistenceRequired:1s","PersistenceRequired:2b","PlayerSpawned:1b"))
            rejects(actor("1.20.1",wrong),"1.20.1");
        rejects(actor("1.12.2","Lifetime:0,PlayerSpawned:1"),"1.16.5");
        check("-2147483648".equals(project(actor("1.20.1","Lifetime:-2147483648"),"1.16.5").raw("Lifetime")),
                "A valid signed native lifetime was narrowed");
        SnbtFields missing=project(actor("1.12.2",null),"1.16.5");
        check("0".equals(missing.raw("Lifetime")) && "0b".equals(missing.raw("PersistenceRequired"))
                && "0b".equals(missing.raw("PlayerSpawned")),"Historical omissions did not match native reader defaults");
        ActorNbt projection=new ActorNbt(actor("1.20.1","Lifetime:23,PersistenceRequired:1b"),"1.12.2");
        SnbtFields required=SnbtFields.parse(projection.expected(projection.input(),"{Health:8.0f}"));
        check(required.has("Lifetime") && required.has("PersistenceRequired") && required.has("PlayerSpawned"),
                "Missing simulator fields could be archived as generic optional metadata");
    }

    private static void attachedEndermitesStayTogether() throws Exception {
        WorldObjects.Actor nested=actor("1.20.1","Passengers:[{id:'minecraft:pig',Passengers:[{id:'minecraft:endermite',Lifetime:4}]}]");
        nested.type="minecraft:boat";
        rejects(nested,"1.16.5");
        rejects(nested,"1.7.10");
        new ActorNbt(nested,"1.18.2");
        WorldObjects.Actor unrelated=actor("1.20.1","Passengers:[{id:'minecraft:pig',Health:6.0f}]");
        unrelated.type="minecraft:boat";
        new ActorNbt(unrelated,"1.16.5");
        WorldObjects.Actor mount=actor("1.12.2","Riding:{id:'minecraft:endermite',Lifetime:4,PlayerSpawned:1b}");
        mount.type="minecraft:pig";
        rejects(mount,"1.20.1");
        new ActorNbt(mount,"1.16.5");
    }

    private static void bindsNativePearlOriginToItsExactEndermite() throws Exception {
        String pearl="82dfbf08-7ecf-44a2-9bc2-44e5aff69591";
        WorldObjects.Actor mite=actor("1.20.1","Lifetime:0,ForgeData:{"+EnderPearlPayload.MITE
                +":{UUID:'b2378b39-ba2b-45f4-917e-6a5115d4ee5a',Pearl:'"+pearl+"'}}");
        EnderPearlPayload.captureArrival(mite);
        check(pearl.equals(mite.pearlMiteOrigin) && mite.pearlArrival==null,"Player pearl Endermite was treated as an NPC relocation");
        check(project(mite,"1.18.2").compound("ForgeData").has(EnderPearlPayload.MITE),"Projection dropped the actual Endermite proof");
        mite.uuid="e1be7052-251c-4abf-a992-0b4563462d50";
        rejects(mite,"1.18.2");
        EnderPearlPayload.captureArrival(mite);
        check(mite.pearlMiteOrigin==null,"Copied native Endermite provenance authenticated another UUID");
    }

    private static SnbtFields project(WorldObjects.Actor actor,String target) throws IOException {
        return SnbtFields.parse(new ActorNbt(actor,target).input());
    }

    private static WorldObjects.Actor actor(String version,String fields) {
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.type=EndermitePayload.ID;
        actor.version=version;
        actor.uuid="b2378b39-ba2b-45f4-917e-6a5115d4ee5a";
        actor.payload="{Health:8.0f"+(fields==null ? "" : ","+fields)+"}";
        return actor;
    }

    private static void rejects(WorldObjects.Actor actor,String target) throws IOException {
        String original=actor.payload;
        try {
            new ActorNbt(actor,target);
            throw new AssertionError("Activated unverified Endermite payload in "+target);
        } catch (IOException unavailable) {
            check(original.equals(actor.payload),"Rejection mutated the authoritative payload");
        }
    }

    private static void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
    }
}
