package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneUse.Resume;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import com.nobodiiiii.nexus.zone.ZoneDigInput.Result;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

import static java.nio.file.StandardOpenOption.*;

/** Exclusive custody and close receipt for one local cross-zone interaction. */
public final class ZoneInventoryLoan implements AutoCloseable {
    // Ordinals are part of the live action slot format.
    public enum Phase {
        OFFERED, CLAIMED, INVENTORY, RETURNED;

        /** The mount checks admission and identity. This table only describes
         * an existing loan. A null next phase means removal of the record. */
        public static boolean permits(String from, String next, boolean source) {
            if (OFFERED.name().equals(from))
                return RETURNED.name().equals(next) || !source && (CLAIMED.name().equals(next) || INVENTORY.name().equals(next));
            if (CLAIMED.name().equals(from)) return !source && RETURNED.name().equals(next);
            if (INVENTORY.name().equals(from))
                return !source && (INVENTORY.name().equals(next) || RETURNED.name().equals(next));
            return RETURNED.name().equals(from) && source && next == null;
        }
    }

    public record Inventory(String items, int selected, String ender) {
        static final int MAX_CHARS = 1 << 20;
        public Inventory(String items, int selected) { this(items,selected,"[]"); }
        public Inventory {
            if (selected < 0 || selected > 8)
                throw new IllegalArgumentException("Invalid inventory loan");
        }
        public int remainingChars() { return MAX_CHARS - items.length() - ender.length(); }

        void write(JsonObject json) {
            json.addProperty("items",items);
            json.addProperty("selected",selected);
            json.addProperty("ender",ender);
        }
        static Inventory read(JsonObject json) {
            return new Inventory(json.get("items").getAsString(),json.get("selected").getAsInt(),
                json.get("ender").getAsString());
        }
    }

    // The attack clock travels with the exclusive inventory claim. A retry cannot charge or spend it twice.
    public static final int MAX_ATTACK_TICKS = 1_000_000;
    public record Entry(Phase phase, Inventory inventory, boolean acted, int menu, ZonePlayGate.Edge edge, boolean reopenLocal,
                        int attackTicks, boolean attackSpent, Result digResult, Resume continuation) {
        public boolean resumeItem() { return continuation!=null; }
        public Entry(Phase phase, Inventory inventory, boolean acted, int menu, ZonePlayGate.Edge edge, boolean reopenLocal,
                     int attackTicks, boolean attackSpent, Result digResult) {
            this(phase,inventory,acted,menu,edge,reopenLocal,attackTicks,attackSpent,digResult,null);
        }
        public Entry {
            if (continuation!=null && (phase!=Phase.RETURNED || edge==null || acted || menu!=0 || reopenLocal
                    || attackTicks!=-1 || attackSpent || digResult!=Result.END))
                throw new IllegalArgumentException("Invalid item continuation");
            if (digResult == null || digResult != Result.END && (phase != Phase.RETURNED || !acted || menu != 0 || reopenLocal))
                throw new IllegalArgumentException("Invalid mining receipt");
            if (attackTicks < -1 || attackTicks > MAX_ATTACK_TICKS
                || attackSpent && (phase != Phase.RETURNED || !acted || attackTicks < 0))
                throw new IllegalArgumentException("Invalid loan attack clock");
        }
    }

    private final Path file, lock, screenLock;
    private FileChannel screen;
    private ZoneActionSlot action;
    private final LiveMount live;
    private UUID liveAction;
    private boolean liveScreen;
    private final UUID id, player;
    private final long epoch;

    public ZoneInventoryLoan(Path authority, UUID id, UUID player, long epoch) throws IOException {
        if (epoch < 1) throw new IllegalArgumentException("Invalid inventory loan epoch");
        this.id = id;
        this.player = player;
        this.epoch = epoch;
        var root=authority.toRealPath();
        live=LiveMount.forAuthority(root);
        if (live!=null) {
            file=lock=screenLock=null;
            return;
        }
        var directory = root.resolve("inventory-loans");
        Files.createDirectories(directory);
        if (!directory.toRealPath().equals(directory)) throw new IOException("Inventory custody directory redirected");
        file = directory.resolve(id + ".json");
        lock = directory.resolve(id + ".lock");
        screenLock = directory.resolve(id + ".screen");
    }

    /** Ordinary world actions only. Menus requested directly and drop pickups
     * keep their independent, durable recovery protocols. */
    public void useActionSlot(UUID session) {
        if (liveAction() || screen != null || liveScreen) throw new IllegalStateException("Loan already initialized");
        if (live!=null) { liveAction=java.util.Objects.requireNonNull(session); return; }
        action = new ZoneActionSlot(file.getParent(),java.util.Objects.requireNonNull(session),player,id,epoch);
    }

    public boolean liveAction() { return action != null || liveAction!=null; }
    public UUID id() { return id; }

    /** Keep the mounted position when a native dimension change precedes settlement.
     * Recovery can grant a new player epoch while retaining the original loan. */
    public boolean returnTo(JsonObject state, UUID owner, Inventory inventory) throws IOException {
        if (!player.equals(owner)) throw new IOException("归还的背包与原生玩家不符");
        if (!state.has("inventoryLoan")) return false;
        if (!id.toString().equals(state.get("inventoryLoan").getAsString())
                || state.has("inventoryLoanEpoch") && epoch != state.get("inventoryLoanEpoch").getAsLong())
            throw new IOException("归还的背包与原生检查点不符");
        var tag = com.nobodiiiii.nexus.bridge.SnbtFields.parse(state.get("player").getAsString());
        tag.raw("EnderItems", inventory.ender());
        state.addProperty("player", tag.toString());
        state.addProperty("inventory", inventory.items());
        state.addProperty("selected", inventory.selected());
        state.remove("inventoryLoan");
        state.remove("inventoryLoanEpoch");
        return true;
    }

    boolean mounted() { return live != null; }

    public void settled() throws IOException {
        if (live!=null) {
            var before=live.loan();
            if (before.state()==null) return;
            var entry=decode(before.state());
            if (entry==null || entry.phase()!=Phase.RETURNED) throw new IOException("背包尚未确认归还");
            live.loan(before,null);
            return;
        }
        if (action != null && action.change(Phase.RETURNED,null,null,false,0,null,-1,false,Result.END,null)==null)
            throw new IOException("Live action did not return its inventory");
    }

    com.google.gson.JsonObject custody() {
        return AtomicFiles.objectOf("id", id.toString(), "player", player.toString(), "epoch", epoch);
    }

    public Entry read() throws IOException {
        if (action != null) return action.read();
        if (live!=null) return decode(live.loan().state());
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!file.toRealPath().equals(file) || Files.size(file) > 8L * 1024 * 1024)
            throw new IOException("Invalid inventory custody receipt");
        return decode(AtomicFiles.readObject(file));
    }

    /** For an already claimed target. The source can reuse a mounted slot only
     * after consuming this target's return, even if its reply never arrived. */
    public Entry pendingReturn() throws IOException {
        var entry=read();
        if (entry!=null && (entry.phase()==Phase.CLAIMED || entry.phase()==Phase.INVENTORY)) return entry;
        if (entry==null ? live==null : entry.phase()!=Phase.RETURNED)
            throw new IOException("找不到已领取的背包回执");
        close();
        return null;
    }

    private Entry decode(JsonObject json) throws IOException {
        if (json==null || live!=null && !id.toString().equals(json.get("id").getAsString())) return null;
        if (live!=null && (liveAction==null ? json.has("session")
            : !liveAction.toString().equals(AtomicFiles.string(json,"session")))) throw new IOException("背包交接会话已变化");
        if (!id.toString().equals(json.get("id").getAsString()) || !player.toString().equals(json.get("player").getAsString())
            || epoch != json.get("epoch").getAsLong()) throw new IOException("Inventory custody identity changed");
        return new Entry(Phase.valueOf(json.get("phase").getAsString()),
            Inventory.read(json), json.get("acted").getAsBoolean(),
            json.has("menu") ? json.get("menu").getAsInt() : 0,
            json.has("edge") ? new ZonePlayGate.Edge(json.get("generation").getAsLong(), json.get("edge").getAsLong()) : null,
            json.has("reopenLocal") && json.get("reopenLocal").getAsBoolean(),
            json.has("attackTicks") ? json.get("attackTicks").getAsInt() : -1,
            json.has("attackSpent") && json.get("attackSpent").getAsBoolean(),
            json.has("dig") ? Result.valueOf(json.get("dig").getAsString()) : Result.END,
            json.has("continuation") ? Resume.read(json.getAsJsonObject("continuation")) : null);
    }

    public void offer(Inventory inventory) throws IOException {
        offer(inventory, null);
    }

    public void offer(Inventory inventory, ZonePlayGate.Edge edge) throws IOException {
        offer(inventory,edge,-1);
    }

    public void offer(Inventory inventory, ZonePlayGate.Edge edge, int attackTicks) throws IOException {
        // Validate before lending. Native callbacks can increase the payload.
        // Capture their complete result before applying the transport byte limit.
        if (inventory.remainingChars() < 0) throw new IOException("玩家库存超出借用容量");
        if (change(null, Phase.OFFERED, inventory, false, 0, edge, false, attackTicks, false, Result.END,null) == null)
            throw new IOException("Inventory custody already exists");
    }

    public Entry claim() throws IOException { return claim(null); }
    public Entry claim(ZonePlayGate.Edge edge) throws IOException { return change(Phase.OFFERED, Phase.CLAIMED, null, false, 0, edge); }

    // An inventory screen has no persistent world-side owner. Its last complete player inventory
    // can be reclaimed after a process exit. Never infer that a native block transaction was undone.
    public synchronized Entry claimInventory(ZonePlayGate.Edge edge) throws IOException {
        if (liveAction() || screen != null || liveScreen) return null;
        if (live!=null) {
            var entry=change(Phase.OFFERED,Phase.INVENTORY,null,false,0,edge);
            liveScreen=entry!=null;
            return entry;
        }
        screen = tryScreen();
        if (screen == null) return null;
        boolean accepted = false;
        try {
            var entry = change(Phase.OFFERED, Phase.INVENTORY, null, false, 0, edge);
            accepted = entry != null;
            return entry;
        } finally { if (!accepted) close(); }
    }

    public synchronized void checkpointInventory(Inventory inventory) throws IOException {
        if (screen == null && !liveScreen || change(Phase.INVENTORY, Phase.INVENTORY, inventory, false, 0, null) == null)
            throw new IOException("No live inventory screen");
    }

    public Entry recoverInventory() throws IOException {
        if (action != null || live!=null) return null;
        try (var guard = tryScreen()) {
            return guard == null ? null : change(Phase.INVENTORY, Phase.RETURNED, null, false, 0, null);
        }
    }

    private FileChannel tryScreen() throws IOException {
        var channel = FileChannel.open(screenLock, CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
        boolean locked = false;
        try {
            locked = channel.tryLock() != null;
            return locked ? channel : null;
        } catch (java.nio.channels.OverlappingFileLockException held) {
            return null;
        } finally { if (!locked) channel.close(); }
    }

    @Override public synchronized void close() throws IOException {
        liveScreen=false;
        if (screen == null) return;
        screen.close();
        screen = null;
    }

    public Entry cancel() throws IOException { return change(Phase.OFFERED, Phase.RETURNED, null, false, 0, null); }

    public void returned(Inventory inventory, boolean acted) throws IOException {
        returned(inventory, acted, 0);
    }

    public void returned(Inventory inventory, boolean acted, int menu) throws IOException {
        returned(inventory, acted, menu, false);
    }

    public void returned(Inventory inventory, boolean acted, int menu, boolean reopenLocal) throws IOException {
        returned(inventory,acted,menu,reopenLocal,false);
    }

    public void returned(Inventory inventory, boolean acted, int menu, boolean reopenLocal, boolean attackSpent) throws IOException {
        returned(inventory,acted,menu,reopenLocal,attackSpent,Result.END);
    }

    public synchronized void returned(Inventory inventory, boolean acted, int menu, boolean reopenLocal,
                                      boolean attackSpent, Result digResult) throws IOException {
        returned(inventory,acted,menu,reopenLocal,attackSpent,digResult,null);
    }

    public synchronized void returned(Inventory inventory, boolean acted, int menu, boolean reopenLocal,
                                      boolean attackSpent, Result digResult, Resume continuation) throws IOException {
        boolean inventoryScreen = screen != null || liveScreen;
        var expected = inventoryScreen ? Phase.INVENTORY : Phase.CLAIMED;

        // A native submenu can replace menu zero during the same inventory loan.
        if (menu < 0
            || (reopenLocal && !inventoryScreen)
            || (inventoryScreen && (attackSpent || (menu != 0 && !acted)))
            || (digResult != Result.END && (inventoryScreen || menu != 0 || !acted || reopenLocal))
            || (continuation != null && inventoryScreen)) {
            throw new IOException("Inventory custody is no longer held by the target");
        }

        // The source can poll before the wake-up message arrives. Publish the
        // inventory and the native interaction outcome in the same receipt.
        var receipt = change(expected, Phase.RETURNED, inventory, acted, menu, null,
            reopenLocal, -1, attackSpent, digResult, continuation);
        if (receipt == null) throw new IOException("Inventory custody is no longer held by the target");
        close();
    }

    private Entry change(Phase expected, Phase next, Inventory replacement, boolean acted, int menu, ZonePlayGate.Edge offered) throws IOException {
        return change(expected, next, replacement, acted, menu, offered, false, -1, false, Result.END,null);
    }

    private Entry change(Phase expected, Phase next, Inventory replacement, boolean acted, int menu,
                         ZonePlayGate.Edge offered, boolean reopenLocal, int offeredTicks, boolean attackSpent, Result digResult,
                         Resume continuation) throws IOException {
        if (action != null) {
            if (reopenLocal || next == Phase.INVENTORY) throw new IOException("Wrong inventory transaction kind");
            return action.change(expected,next,replacement,acted,menu,offered,offeredTicks,attackSpent,digResult,continuation);
        }
        try (var channel = live==null ? FileChannel.open(lock, CREATE, WRITE, LinkOption.NOFOLLOW_LINKS) : null;
             var ignored = channel==null ? null : channel.lock()) {
            var snapshot=live==null ? null : live.loan();
            var before = snapshot==null ? read() : decode(snapshot.state());
            if (snapshot!=null && snapshot.state()!=null && before==null) return null;
            if ((before == null ? null : before.phase) != expected) return null;
            if (expected == Phase.OFFERED && next != Phase.RETURNED && !java.util.Objects.equals(offered, before.edge)) return null;
            var items = replacement == null ? before.inventory : replacement;
            var edge = before == null ? offered : before.edge;
            int ticks = before == null ? offeredTicks : before.attackTicks;
            var entry = new Entry(next, items, acted, menu, edge, reopenLocal, ticks, attackSpent, digResult,continuation);
            var json = AtomicFiles.objectOf("id", id.toString(), "player", player.toString(), "epoch", epoch,
                "phase", next.name(), "acted", acted, "menu", menu);
            items.write(json);
            if (edge != null) {
                json.addProperty("edge", edge.sequence());
                json.addProperty("generation", edge.generation());
            }
            if (reopenLocal) json.addProperty("reopenLocal", true);
            if (ticks >= 0) json.addProperty("attackTicks", ticks);
            if (attackSpent) json.addProperty("attackSpent", true);
            if (continuation!=null) {
                json.addProperty("resumeItem",true);
                json.add("continuation",continuation.json());
            }
            if (digResult != Result.END) json.addProperty("dig",digResult.name());
            if (liveAction!=null) json.addProperty("session",liveAction.toString());
            if (live==null) {
                byte[] encoded = json.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (encoded.length > (8 << 20)) throw new IOException("背包回执超出传输容量");
                AtomicFiles.atomicBytes(file,encoded);
            } else live.loan(snapshot,json);
            return entry;
        }
    }
}
