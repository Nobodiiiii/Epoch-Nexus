package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Consumer;

import static com.nobodiiiii.nexus.bridge.ActorTreeIdentity.*;

/** Holds native riding relationships apart from per-node projection until the whole tree is verified. */
public final class ActorRidingTrees {
    @FunctionalInterface
    public interface Projector<E> { E load(WorldObjects.Actor actor) throws Exception; }

    @FunctionalInterface
    public interface Mount<E> { boolean attach(E rider,E mount); }

    @FunctionalInterface
    public interface Save<E> { String tag(E entity) throws Exception; }

    private ActorRidingTrees() {}

    /** Witness legacy item stacks and display blocks while their source registry is available. */
    public static void capture(WorldObjects.Actor root,Consumer<WorldObjects.Actor> nativeCapture) {
        root.ridingNodes=null;
        if (!attached(root.payload)) return;
        try {
            Map<UUID,Node> members=new LinkedHashMap<>();
            read(SnbtFields.parse(root.payload),legacy(root.version),members);
            JsonObject encoded=new JsonObject();
            for (Node member:members.values()) {
                if (member.uuid.toString().equals(root.uuid)) continue;
                WorldObjects.Actor actor=detached(root,member);
                nativeCapture.accept(actor);
                if (actor.portableItems==null && actor.portableVehicleDisplay==null) continue;
                JsonObject entry=new JsonObject();
                entry.addProperty("witness",witness(actor.payload));
                if (actor.portableItems!=null) entry.addProperty("items",actor.portableItems);
                if (actor.portableVehicleDisplay!=null) entry.addProperty("display",actor.portableVehicleDisplay);
                encoded.add(actor.uuid,entry);
            }
            if (!encoded.entrySet().isEmpty()) root.ridingNodes=encoded.toString();
        } catch (IOException invalid) {
            // The complete native source payload remains authoritative.
        }
    }

    public static <E> E project(WorldObjects.Actor root,String target,Projector<E> nativeProject,
            Mount<E> nativeMount,Save<E> nativeSave) throws Exception {
        return project(root,target,nativeProject,nativeMount,nativeSave,false);
    }

    public static <E> E project(WorldObjects.Actor root,String target,Projector<E> nativeProject,
            Mount<E> nativeMount,Save<E> nativeSave,boolean reassembleSameVersion) throws Exception {
        if (!attached(root.payload)) return nativeProject.load(root);
        SnbtFields original=SnbtFields.parse(root.payload);
        if (!original.has(RIDING) && !original.has(PASSENGERS)) return nativeProject.load(root);

        Map<UUID,Node> members=new LinkedHashMap<>();
        Node bottom=read(original,legacy(root.version),members);
        Node sourceRoot=legacy(root.version)?top(bottom):bottom;
        if (!sourceRoot.uuid.toString().equals(root.uuid)) throw new IOException("Riding tree source root UUID differs from record");
        if (target.equals(root.version)) {
            E nativeTree = nativeProject.load(root);
            if (nativeTree != null || !reassembleSameVersion) return nativeTree;
            // A reload can synthesize defaults in a passenger. Keep per-node data and topology checks on the retry.
        }
        EnderPearlPayload.verifyNestedTransfer(original,root.version);
        EndermitePayload.verifyNestedTransfer(original,root.version,target);
        Node targetRoot=legacy(target)?top(bottom):bottom;
        // A root swap in a different column would leave separate live and dormant page authorities.
        if (sourceRoot!=targetRoot && !column(sourceRoot).equals(column(targetRoot))) return null;
        JsonObject witnesses=root.ridingNodes==null?new JsonObject():new JsonParser().parse(root.ridingNodes).getAsJsonObject();

        Map<UUID,E> projected=new HashMap<>();
        for (Node member:members.values()) {
            WorldObjects.Actor actor=detached(root,member);
            if (members.size()>1 && "minecraft:arrow".equals(actor.type) && member.tag.integer("inGround",0)!=0)
                return null;
            JsonElement evidence=witnesses.get(actor.uuid);
            if (evidence!=null) {
                JsonObject record=evidence.getAsJsonObject();
                if (!record.get("witness").getAsString().equals(witness(actor.payload)))
                    throw new IOException("Riding member changed since native item capture");
                if (record.has("items")) actor.portableItems=record.get("items").getAsString();
                if (record.has("display")) actor.portableVehicleDisplay=record.get("display").getAsString();
            }
            E fresh=nativeProject.load(actor);
            if (fresh==null) return null;
            projected.put(member.uuid,fresh);
        }
        if (!mount(bottom,projected,nativeMount)) return null;
        E result=projected.get(targetRoot.uuid);
        String saved=nativeSave.tag(result);
        if (saved==null) return null;
        Node observed=read(SnbtFields.parse(saved),legacy(target),new HashMap<>());
        return sameTopology(bottom,observed)?result:null;
    }

    private static boolean attached(String payload) {
        return payload!=null && (payload.contains(RIDING) || payload.contains(PASSENGERS));
    }

    private static WorldObjects.Actor detached(WorldObjects.Actor root,Node node) throws IOException {
        WorldObjects.Actor actor;
        String uuid=node.uuid.toString();
        if (uuid.equals(root.uuid)) actor=ChunkStore.JSON.fromJson(ChunkStore.JSON.toJsonTree(root),WorldObjects.Actor.class);
        else {
            actor=new WorldObjects.Actor();
            actor.uuid=uuid;
            actor.version=root.version;
            actor.source=root.source;
            actor.type=WorldObjects.canonicalType(node.tag.get("id"),root.version);
        }
        actor.payload=node.tag.toString();
        actor.ridingNodes=null;
        return actor;
    }

    private static <E> boolean mount(Node mount,Map<UUID,E> natives,Mount<E> attach) {
        for (Node rider:mount.passengers)
            if (!attach.attach(natives.get(rider.uuid),natives.get(mount.uuid)) || !mount(rider,natives,attach)) return false;
        return true;
    }

    private static String witness(String payload) {
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
