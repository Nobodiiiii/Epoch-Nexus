package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.terrain.TerrainCell.State;
import com.nobodiiiii.nexus.terrain.TerrainWire;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

/** Ordered native callbacks on one mount. A projection delta may collapse multiple
 * edits of a cell, whereas each of these calls is independently observable. */
public final class NeighborUpdates {
    public enum Kind { CHANGE, SHAPE, OBSERVED, OUTPUT }

    public record Update(Kind kind, long target, long origin, State source,
                         int direction, int flags, int depth, UUID space) {
        public Update {
            ZoneCells.pack(ZoneCells.x(target),ZoneCells.y(target),ZoneCells.z(target));
            ZoneCells.pack(ZoneCells.x(origin),ZoneCells.y(origin),ZoneCells.z(origin));
            if (kind==null || source==null || direction < -1 || direction > 5
                    || kind==Kind.SHAPE && direction<0)
                throw new IllegalArgumentException("Invalid neighbour update");
        }
    }

    // A maximal terrain identity is under 2 KiB. Keep a whole batch in one box packet.
    private static final int BATCH=128;
    record Packet(long sequence, long through, List<Update> calls) implements BoxWire.Message {
        Packet {
            if (through<0 || sequence<0 || (sequence==0)!=calls.isEmpty() || calls.size()>BATCH)
                throw new IllegalArgumentException("Invalid neighbour batch");
            calls=List.copyOf(calls);
        }
        void write(DataOutputStream out) throws IOException {
            out.writeLong(sequence);
            out.writeLong(through);
            out.writeByte(calls.size());
            for (var call:calls) {
                out.writeByte(call.kind.ordinal());
                out.writeLong(call.target);
                out.writeLong(call.origin);
                TerrainWire.state(out,call.source);
                out.writeByte(call.direction);
                out.writeInt(call.flags);
                out.writeInt(call.depth);
                out.writeBoolean(call.space!=null);
                if (call.space!=null) BoxWire.uuid(out,call.space);
            }
        }
        static Packet read(DataInputStream in) throws IOException {
            long sequence=in.readLong(), through=in.readLong();
            int size=in.readUnsignedByte();
            if (size>BATCH) throw new IOException("Oversized neighbour batch");
            var calls=new ArrayList<Update>(size);
            for (int i=0;i<size;i++) {
                int kind=in.readUnsignedByte();
                if (kind>=Kind.values().length) throw new IOException("Invalid neighbour method");
                calls.add(new Update(Kind.values()[kind],in.readLong(),in.readLong(),TerrainWire.state(in),
                    in.readByte(),in.readInt(),in.readInt(),in.readBoolean() ? BoxWire.uuid(in) : null));
            }
            return new Packet(sequence,through,calls);
        }
    }

    private final ArrayDeque<Update> outgoing=new ArrayDeque<>();
    private final ArrayDeque<Packet> unconfirmed=new ArrayDeque<>();
    private final ArrayDeque<Packet> incoming=new ArrayDeque<>();
    private long sent, received, applied, acknowledged, transmitted;
    private boolean dispatching;
    private String failure;

    public void enqueue(Update call) {
        outgoing.addLast(call);
        Count.BLOCK_NEIGHBOR_QUEUED.hit();
    }

    boolean idle() {
        return outgoing.isEmpty() && unconfirmed.isEmpty() && incoming.isEmpty() && applied==acknowledged;
    }

    String failure() { return failure; }

    String issue() {
        if (failure!=null) return failure;
        return "待发送 "+outgoing.size()+" 条，待执行 "+incoming.size()+" 批，待回执 "+unconfirmed.size()+" 批";
    }

    void newGeometry() {
        // A regional edit has its own wire generation. Never relabel old calls
        // with the new mask. Ordinary single-cell edits retain the sequence.
        if (!idle()) throw new IllegalStateException("改区前邻居更新尚未结清 "+issue());
        sent=received=applied=acknowledged=transmitted=0;
    }

    // A link may be rebound on the same live mount. Repeat only the unacknowledged
    // prefix. The receiver keeps its high-water mark across a projection reset.
    void disconnected() {
        transmitted=0;
    }

    void receive(Packet packet) {
        if (packet.through>sent) throw new IllegalArgumentException("Unknown neighbour acknowledgement");
        while (!unconfirmed.isEmpty() && unconfirmed.getFirst().sequence<=packet.through) unconfirmed.removeFirst();
        if (packet.sequence==0) return;
        if (packet.sequence<=received) {
            acknowledged=0;
            return;
        }
        if (packet.sequence!=received+1) throw new IllegalArgumentException("Missing neighbour batch");
        incoming.addLast(packet);
        received=packet.sequence;
    }

    /** Only at the outer server boundary, after the native layout is installed.
     * No direction window is held here, so a callback can query its source. */
    void tick(Predicate<BoxWire.Message> send, Predicate<List<Update>> dispatch) {
        if (dispatching || failure!=null) return;
        while (!incoming.isEmpty()) {
            var packet=incoming.getFirst();
            dispatching=true;
            try {
                if (!dispatch.test(packet.calls)) break;
            } catch (RuntimeException | Error failed) {
                // A native exception may follow a partial write. Replaying or
                // acknowledging this batch would both be incorrect.
                failure="邻居更新批次 "+packet.sequence+" 执行失败 "+failed;
                Count.BLOCK_NEIGHBOR_FAILED.hit();
                throw failed;
            } finally { dispatching=false; }
            incoming.removeFirst();
            applied=packet.sequence;
        }
        if (transmitted<sent) for (var packet:unconfirmed) {
            if (packet.sequence<=transmitted) continue;
            if (!send.test(packet)) return;
            transmitted=packet.sequence;
        }
        while (!outgoing.isEmpty() && unconfirmed.size()<4) {
            var batch=new ArrayList<Update>(Math.min(BATCH,outgoing.size()));
            for (var call:outgoing) {
                batch.add(call);
                if (batch.size()==BATCH) break;
            }
            var packet=new Packet(sent+1,applied,batch);
            if (!send.test(packet)) return;
            for (int i=0;i<batch.size();i++) outgoing.removeFirst();
            unconfirmed.addLast(packet);
            transmitted=++sent;
            acknowledged=applied;
        }
        acknowledge(send);
    }

    /** Only acknowledge callbacks that already returned on the owning thread. */
    void acknowledge(Predicate<BoxWire.Message> send) {
        if (acknowledged!=applied && send.test(new Packet(0,applied,List.of()))) acknowledged=applied;
    }
}
