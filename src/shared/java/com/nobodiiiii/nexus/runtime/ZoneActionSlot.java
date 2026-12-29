package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan.Entry;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan.Inventory;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan.Phase;
import com.nobodiiiii.nexus.zone.ZonePlayGate.Edge;
import com.nobodiiiii.nexus.zone.ZoneDigInput.Result;

import java.io.IOException;
import com.nobodiiiii.nexus.zone.ZoneUse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

import static java.nio.file.StandardOpenOption.*;

/**
 * One live inventory per player/session. Both JVMs see the same OS file cache.
 * No per-click journal, rename or forced disk flush. The channel is closed
 * between transitions so Windows can release the world on shutdown.
 *
 * The sending server already holds the native player lease. Only it may
 * offer and retire the slot. The receiving server must claim before use.
 * File locking arbitrates a cancel racing a claim, even if the IPC link
 * disappears. A late notification is never a grant.
 */
final class ZoneActionSlot {
    private static final int MAGIC = 0x4E584105;
    private static final int RESUME = 2 * 8 + 3 * 8 + 2 * 4;
    private static final Result[] DIG = Result.values();
    private static final int HEADER = 4 + 16 + 8 + 8 + 8 + 6 * 4;
    private static final int MAX_BYTES = 4 + 3 * Inventory.MAX_CHARS;
    private final Path file;
    private final UUID id;
    private final long epoch;
    private Entry cached;

    ZoneActionSlot(Path directory, UUID session, UUID player, UUID action, long epoch) {
        this.file = directory.resolve(session + "-" + player + ".live");
        this.id = action;
        this.epoch = epoch;
    }

    private static void transfer(FileChannel channel, ByteBuffer bytes, boolean write) throws IOException {
        while (bytes.hasRemaining()) {
            int count = write ? channel.write(bytes) : channel.read(bytes);
            if (count <= 0) throw new IOException("Incomplete live inventory slot");
        }
    }

    private Entry read(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size == 0) return null;
        if (size < HEADER || size > HEADER + MAX_BYTES + RESUME) throw new IOException("Invalid live inventory size");
        var header = ByteBuffer.allocate(HEADER);
        transfer(channel, header, false);
        header.flip();
        if (header.getInt() != MAGIC) throw new IOException("Invalid live inventory slot");
        if (!id.equals(new UUID(header.getLong(),header.getLong())) || epoch != header.getLong()) return null;
        try {
            var edge = new Edge(header.getLong(), header.getLong());
            int ordinal = header.getInt(), selected = header.getInt(), ticks = header.getInt();
            int flags = header.getInt(), menu = header.getInt(), length = header.getInt();
            if (length < 4 || length > MAX_BYTES || length != size - HEADER - ((flags & 4)!=0 ? RESUME : 0) || menu < 0 || (flags >>> 3) >= DIG.length || ordinal < 0 || ordinal >= Phase.values().length)
                throw new IOException("Invalid live inventory header");
            Phase phase = Phase.values()[ordinal];
            if (phase == Phase.INVENTORY || phase != Phase.RETURNED && (flags != 0 || menu != 0))
                throw new IOException("Invalid live inventory phase");
            if (cached != null && cached.phase() == phase) return cached;
            var bytes = ByteBuffer.allocate(length);
            transfer(channel, bytes, false);
            bytes.flip();
            int main = bytes.getInt();
            if (main < 0 || main > bytes.remaining()) throw new IOException("Invalid main inventory length");
            bytes.limit(4+main);
            String items = StandardCharsets.UTF_8.newDecoder().decode(bytes).toString();
            bytes.limit(length);
            var inventory = new Inventory(items,selected,StandardCharsets.UTF_8.newDecoder().decode(bytes).toString());
            ZoneUse.Resume continuation=null;
            if ((flags & 4)!=0) {
                var data=ByteBuffer.allocate(RESUME);
                transfer(channel,data,false);
                data.flip();
                long cell=data.getLong(), revision=data.getLong();
                var point=new ZoneUse.Point(data.getDouble(),data.getDouble(),data.getDouble());
                int face=data.get() & 255, stage=data.get() & 255;
                if (face>=ZoneUse.Face.values().length || stage>=ZoneUse.Stage.values().length)
                    throw new IOException("Invalid item continuation");
                continuation=new ZoneUse.Resume(ZoneUse.Stage.values()[stage],new ZoneUse.Placement(cell,
                    ZoneUse.Face.values()[face],data.getShort()!=0,point,revision,data.getInt()));
            }
            cached = new Entry(phase,inventory,(flags & 1)!=0,menu,edge,false,ticks,(flags & 2)!=0,DIG[flags >>> 3],continuation);
            return cached;
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid live inventory",invalid); }
    }

    private void write(FileChannel channel, Entry value, boolean changed) throws IOException {
        var item = value.inventory();
        var edge = value.edge();
        var bytes = changed ? item.items().getBytes(StandardCharsets.UTF_8) : null;
        var ender = changed ? item.ender().getBytes(StandardCharsets.UTF_8) : null;
        if (changed && bytes.length > MAX_BYTES - 4 - ender.length) throw new IOException("Live inventory too large");
        int length = changed ? 4 + bytes.length + ender.length : (int)channel.size() - HEADER;
        if (changed) {
            channel.position(HEADER);
            var split = ByteBuffer.allocate(4);
            split.putInt(bytes.length).flip();
            transfer(channel,split,true);
            transfer(channel,ByteBuffer.wrap(bytes),true);
            transfer(channel,ByteBuffer.wrap(ender),true);
            channel.truncate(HEADER + length);
        }
        if (value.resumeItem()) {
            var resume=value.continuation();
            var p=resume.hit();
            var data=ByteBuffer.allocate(RESUME);
            data.putLong(p.support()).putLong(p.revision()).putDouble(p.hit().x()).putDouble(p.hit().y()).putDouble(p.hit().z())
                .put((byte)p.face().ordinal()).put((byte)resume.stage().ordinal()).putShort((short)(p.offhand()?1:0))
                .putInt(p.supportFlags()).flip();
            channel.position(HEADER+length);
            transfer(channel,data,true);
        }
        var header = ByteBuffer.allocate(HEADER);
        header.putInt(MAGIC).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits())
            .putLong(epoch).putLong(edge.generation()).putLong(edge.sequence()).putInt(value.phase().ordinal())
            .putInt(item.selected()).putInt(value.attackTicks()).putInt((value.acted()?1:0) | (value.attackSpent()?2:0)
                | (value.resumeItem()?4:0) | (value.digResult().ordinal()<<3))
            .putInt(value.menu()).putInt(length);
        header.flip();
        channel.position(0);
        transfer(channel,header,true);
        cached = value;
    }

    // JVM file locks overlap instead of queuing. Serialize local access too.
    private static final Object LOCAL = new Object();

    Entry read() throws IOException {
        synchronized (LOCAL) {
            try (var ch = FileChannel.open(file,CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS); var lock = ch.lock()) {
                return read(ch);
            }
        }
    }

    Entry change(Phase expected, Phase next, Inventory replacement, boolean acted, int menu,
                 Edge offered, int ticks, boolean spent, Result digResult, ZoneUse.Resume continuation) throws IOException {
        synchronized (LOCAL) {
            try (var ch = FileChannel.open(file,CREATE,READ,WRITE,LinkOption.NOFOLLOW_LINKS); var lock = ch.lock()) {
                if (expected == null) {
                    if (ch.size()!=0 || offered == null || next != Phase.OFFERED) return null;
                    var first = new Entry(next,replacement,false,0,offered,false,ticks,false,Result.END);
                    write(ch,first,true);
                    return first;
                }
                var before = read(ch);
                if (before == null || before.phase()!=expected || expected == Phase.OFFERED
                        && next == Phase.CLAIMED && !before.edge().equals(offered)) return null;
                if (next == null && expected == Phase.RETURNED) {
                    ch.truncate(0);
                    cached = null;
                    return before;
                }
                if (next != Phase.CLAIMED && next != Phase.RETURNED) throw new IOException("Not an action");
                var item = replacement == null ? before.inventory() : replacement;
                var result = new Entry(next,item,acted,menu,before.edge(),false,before.attackTicks(),spent,digResult,continuation);
                write(ch,result,!item.items().equals(before.inventory().items()) || !item.ender().equals(before.inventory().ender()));
                return result;
            }
        }
    }
}
