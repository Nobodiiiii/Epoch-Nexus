package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.UUID;

/** The handoff ticket contains only the identity of an immutable world checkpoint. */
public final class StreamCheckpoint {
    public String worldId, sourceInstance, terrainRoot;
    public long sourceEpoch;

    static JsonObject key(String id) throws IOException {
        try { if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException(); }
        catch (RuntimeException bad) { throw new IOException("Invalid checkpoint identity",bad); }
        JsonObject args=new JsonObject(); args.addProperty("id",id); return args;
    }
    static String id(Path ticket, ChunkStore store) throws IOException {
        if (store.root.resolve("checkpoints").equals(ticket.toAbsolutePath().normalize().getParent()))
            return key(ticket.getFileName().toString()).get("id").getAsString();
        if (Files.size(ticket)!=36) throw new IOException("Invalid handoff ticket");
        return key(new String(Files.readAllBytes(ticket),StandardCharsets.US_ASCII)).get("id").getAsString();
    }
    static void ticket(Path path,String id) throws IOException {
        Path file=path.toAbsolutePath();
        Files.createDirectories(file.getParent());
        Path temp=Files.createTempFile(file.getParent(),"handoff-",".tmp");
        try { Files.write(temp,id.getBytes(StandardCharsets.US_ASCII)); SaveFiles.replace(temp,file); }
        finally { Files.deleteIfExists(temp); }
    }
    static StreamCheckpoint verify(Path file, WorldBinding binding, ChunkStore store, boolean restart) throws IOException {
        JsonObject args=key(id(file,store));
        StreamCheckpoint result=ChunkStore.JSON.fromJson(store.service.call("inspect",args),StreamCheckpoint.class);
        if (!binding.worldId.equals(result.worldId)) throw new IOException("Mismatched checkpoint world");
        ChunkStore.Lease owner=store.lease();
        if (restart) { result.sourceEpoch=owner.epoch; result.sourceInstance=owner.owner; }
        else if (result.sourceEpoch!=owner.epoch || !owner.owner.equals(result.sourceInstance))
            throw new IOException("Handoff checkpoint belongs to a previous writer");
        return result;
    }
}
