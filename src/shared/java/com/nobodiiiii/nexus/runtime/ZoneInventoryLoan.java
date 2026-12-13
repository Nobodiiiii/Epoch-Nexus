package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.zone.ZonePlayGate;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

import static java.nio.file.StandardOpenOption.*;

/** Durable custody and close receipt for one local cross-zone interaction. */
public final class ZoneInventoryLoan {
    public enum Phase { OFFERED, CLAIMED, RETURNED }

    public record Inventory(String items, int selected) {
        public Inventory {
            if (items.length() > 512 * 1024 || selected < 0 || selected > 8)
                throw new IllegalArgumentException("Invalid inventory loan");
        }
    }

    public record Entry(Phase phase, Inventory inventory, boolean acted, int menu, ZonePlayGate.Edge edge) {}

    private final Path file, lock;
    private final UUID id, player;
    private final long epoch;

    public ZoneInventoryLoan(Path authority, UUID id, UUID player, long epoch) throws IOException {
        if (epoch < 1) throw new IllegalArgumentException("Invalid inventory loan epoch");
        this.id = id;
        this.player = player;
        this.epoch = epoch;
        var directory = authority.toRealPath().resolve("inventory-loans");
        Files.createDirectories(directory);
        if (!directory.toRealPath().equals(directory)) throw new IOException("Inventory custody directory redirected");
        file = directory.resolve(id + ".json");
        lock = directory.resolve(id + ".lock");
    }

    public Entry read() throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!file.toRealPath().equals(file) || Files.size(file) > 4L * 1024 * 1024)
            throw new IOException("Invalid inventory custody receipt");
        var json = AtomicFiles.readObject(file);
        if (!id.toString().equals(json.get("id").getAsString()) || !player.toString().equals(json.get("player").getAsString())
            || epoch != json.get("epoch").getAsLong()) throw new IOException("Inventory custody identity changed");
        return new Entry(Phase.valueOf(json.get("phase").getAsString()),
            new Inventory(json.get("items").getAsString(), json.get("selected").getAsInt()), json.get("acted").getAsBoolean(),
            json.has("menu") ? json.get("menu").getAsInt() : 0,
            json.has("edge") ? new ZonePlayGate.Edge(json.get("generation").getAsLong(), json.get("edge").getAsLong()) : null);
    }

    public void offer(Inventory inventory) throws IOException {
        offer(inventory, null);
    }

    public void offer(Inventory inventory, ZonePlayGate.Edge edge) throws IOException {
        if (change(null, Phase.OFFERED, inventory, false, 0, edge) == null) throw new IOException("Inventory custody already exists");
    }

    public Entry claim() throws IOException { return claim(null); }
    public Entry claim(ZonePlayGate.Edge edge) throws IOException { return change(Phase.OFFERED, Phase.CLAIMED, null, false, 0, edge); }

    public Entry cancel() throws IOException { return change(Phase.OFFERED, Phase.RETURNED, null, false, 0, null); }

    public void returned(Inventory inventory, boolean acted) throws IOException {
        returned(inventory, acted, 0);
    }

    public void returned(Inventory inventory, boolean acted, int menu) throws IOException {
        if (menu < 0 || change(Phase.CLAIMED, Phase.RETURNED, inventory, acted, menu, null) == null)
            throw new IOException("Inventory custody is no longer held by the target");
    }

    private Entry change(Phase expected, Phase next, Inventory replacement, boolean acted, int menu, ZonePlayGate.Edge offered) throws IOException {
        try (var channel = FileChannel.open(lock, CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
             var ignored = channel.lock()) {
            var before = read();
            if ((before == null ? null : before.phase) != expected) return null;
            if (next == Phase.CLAIMED && !java.util.Objects.equals(offered, before.edge)) return null;
            var items = replacement == null ? before.inventory : replacement;
            var edge = before == null ? offered : before.edge;
            var json = AtomicFiles.objectOf("id", id.toString(), "player", player.toString(), "epoch", epoch,
                "phase", next.name(), "items", items.items, "selected", items.selected, "acted", acted, "menu", menu);
            if (edge != null) {
                json.addProperty("edge", edge.sequence());
                json.addProperty("generation", edge.generation());
            }
            AtomicFiles.atomicJson(file, json);
            return new Entry(next, items, acted, menu, edge);
        }
    }
}
