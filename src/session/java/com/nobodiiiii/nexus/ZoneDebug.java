package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

import static com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.*;

/** Session-scoped, sampled on the client tick. Never treat a native false, PASS or zero as a refusal. */
final class ZoneDebug {
    // Only these events are eligible for chat. Admission contention, missing
    // providers, stale targets, preview timeouts and other probes stay in status.
    // In particular BLOCK_NO_REPLY includes pre-admission refusals. The loss
    // of a dispatched call has its own counter.
    private static final EnumMap<Count,NexusLog> LEVELS = new EnumMap<>(Count.class);
    static {
        register(NexusLog.ERROR, BLOCK_REPLY_LOST, BLOCK_NEIGHBOR_FAILED, BLOCK_INPUT_ERROR,
            BLOCK_PICK_ITEM_ERROR, PORT_ERROR, SPACE_MOTION_FAILED, SPACE_OUTLINE_FAILED);
        register(NexusLog.WARNING, BLOCK_MENU_TIMEOUT, BLOCK_LOAN_TIMEOUT, BLOCK_USE_EXPIRED,
            BLOCK_ITEM_REJECTED, WORLD_PLACEMENT_REJECTED, WORLD_EXCHANGE_DENIED,
            PORT_UNREPRESENTABLE, PORT_STACK_LIMIT, SPACE_MOVE_REFUSED, SPACE_QUERY_QUEUE_FULL,
            SPACE_REQUEST_DROPPED, SPACE_REPLY_DROPPED);
        register(NexusLog.INFO, BLOCK_MENU_REJECTED, BLOCK_LOAN_EXPIRED, BLOCK_USE_DENIED,
            ACTOR_INTERACTION_DENIED, WORLD_NOT_AUTHORIZED, WORLD_STRUCTURE_DENIED);
        register(NexusLog.DEBUG, BLOCK_OWNER_DENIED, BLOCK_PICK_REJECTED, WORLD_NOT_ELIGIBLE,
            WORLD_UNAVAILABLE, WORLD_OCCUPIED);
    }

    private static void register(NexusLog level,Count... reasons) {
        for (var reason:reasons) LEVELS.put(reason,level);
    }

    record Notice(Count reason, long count, String example) {}
    private record Source(boolean guest,Count reason) {}
    private record Row(Source source,Notice notice) {
        NexusLog level() { return LEVELS.get(source.reason); }
        String text(SessionPlatform client,boolean example) {
            String side=client.translate(source.guest ? "epoch_nexus.debug.guest" : "epoch_nexus.debug.host");
            String text=client.translate("epoch_nexus.debug."+source.reason.name().toLowerCase(Locale.ROOT));
            return level().tag+" "+side+" · "+text+(!example || notice.example.isEmpty() ? "" : "  "+notice.example)
                +(notice.count>1 ? "  ×"+notice.count : "");
        }
    }
    record Summary(List<Row> rows) {
        void show(SessionPlatform client) {
            var lines=new ArrayList<String>(rows.size());
            for (var row:rows) lines.add(row.text(client,true));
            String details=String.join("\n",lines);
            var bridge=client.bridge();
            if (bridge!=null) bridge.diagnostics.put("zoneDebugLast",details);
            if (lines.size()==1) client.debugMessage("[Nexus] "+details);
            else client.debugSummary("[Nexus] "+rows.get(0).text(client,false)+"  +"+(lines.size()-1)
                +"  "+client.translate("epoch_nexus.debug.details"),details);
        }
    }

    final long generation;
    private final Count[] reasons;
    private final long[] reported, next;
    private int cursor;
    private long pollAt, sequence;
    private JsonObject outgoing;
    private final LinkedHashMap<Source,Notice> pending=new LinkedHashMap<>();
    private static final long REPEAT_NS=15_000_000_000L;
    private final HashMap<Source,Long> lastSeen=new HashMap<>();
    private long nextLine, nextRepeat;
    private Source fresh;

    ZoneDebug(long generation,NexusLog minimum) {
        this.generation = generation;
        reasons=LEVELS.keySet().stream().filter(reason -> minimum.includes(LEVELS.get(reason)))
            .sorted(Comparator.comparing(LEVELS::get)).toArray(Count[]::new);
        reported=new long[reasons.length];
        next=new long[reasons.length];
        reset();
        nextLine=nextRepeat=pollAt;
        java.util.Arrays.fill(next,pollAt);
    }

    // Round robin so frequent background reads cannot starve a single click. Keep the
    // previous total during cooldown so a short burst still produces its final count.
    Notice poll(long now) {
        if (now - pollAt < 0 || outgoing != null) return null;
        pollAt = now + 100_000_000L;
        for (int n = 0; n < reasons.length; n++) {
            int i = cursor;
            cursor = (cursor + 1) % reasons.length;
            Count reason = reasons[i];
            long total = reason.total(), delta = total - reported[i];
            if (delta <= 0 || now - next[i] < 0) continue;
            reported[i] = total;
            next[i] = now + 4_000_000_000L;
            pollAt = now + 400_000_000L;
            return new Notice(reason, delta, reason.example());
        }
        return null;
    }

    // FrameControl suppresses identical snapshots. Give each burst its own sequence.
    void forward(Notice notice, long epoch) {
        outgoing = AtomicFiles.objectOf("generation", generation, "epoch", epoch, "sequence", ++sequence,
            "reason", notice.reason.name(), "count", notice.count, "example", notice.example);
    }

    void append(JsonObject data) {
        if (outgoing != null) data.add("refusal", outgoing);
        outgoing = null;
    }

    void receive(JsonObject data, long epoch,boolean guest) {
        if (data.get("generation").getAsLong() != generation || data.get("epoch").getAsLong() != epoch) return;
        String name = data.get("reason").getAsString(), example = data.get("example").getAsString();
        long count = data.get("count").getAsLong();
        if (count <= 0 || example.length() > 80 || !example.matches("[A-Za-z_0-9(), -]*")) return;
        for (Count reason : reasons) if (reason.name().equals(name)) {
            add(new Notice(reason,count,example),guest,System.nanoTime());
            return;
        }
    }

    private void add(Notice notice,boolean guest,long now) {
        var key=new Source(guest,notice.reason);
        var previous=lastSeen.put(key,now);
        if (fresh==null && (previous==null || now-previous>=REPEAT_NS)) fresh=key;
        var old=pending.get(key);
        pending.put(key,old==null ? notice : new Notice(notice.reason,old.count+notice.count,notice.example));
    }

    // Share one display budget. Lead with the highest severity and prefer
    // a fresh reason among entries of the same severity.
    Summary take(long now,boolean guest) {
        var local=poll(now);
        if (local!=null) add(local,guest,now);
        if (pending.isEmpty() || now-nextLine<0 || fresh==null && now-nextRepeat<0) return null;
        var rows=new ArrayList<Row>(pending.size());
        if (fresh!=null) rows.add(new Row(fresh,pending.get(fresh)));
        pending.forEach((key,value) -> {
            if (!key.equals(fresh)) rows.add(new Row(key,value));
        });
        rows.sort(Comparator.comparing(Row::level));
        pending.clear();
        fresh=null;
        nextLine=now+2_000_000_000L;
        nextRepeat=now+REPEAT_NS;
        return new Summary(rows);
    }

    // Epoch changes invalidate samples, not the session's cooldowns.
    void reset() {
        pending.clear();
        fresh=null;
        outgoing = null;
        pollAt = System.nanoTime();
        for (int i = 0; i < reasons.length; i++) {
            reported[i] = reasons[i].total();
        }
    }
}
