package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * One region on an ordered connection. Only a cold connection needs a complete digest exchange.
 * Sparse ownership edits use ordered markers in both directions before the next Delta.
 */
public final class BoxExchange {
    private static final long HEARTBEAT = TimeUnit.MILLISECONDS.toNanos(400);
    private static final long OFFLINE = TimeUnit.SECONDS.toNanos(5);
    private static final int WINDOW = 3;
    private final ProxySections pages;
    private final ProxySections.Access access;
    private final Predicate<BoxWire.Message> send;
    private final ArrayDeque<BoxWire.Delta> inbound = new ArrayDeque<>();
    private final ArrayDeque<BoxWire.Delta> unconfirmed = new ArrayDeque<>(WINDOW);
    private final long regional;
    private long revision, advertised, remote;
    private ZoneCells cells, advertisedCells, remoteCells;
    private long sent, through, received, lastHello, lastStatus, lastReceipt;
    private boolean announced, projected, peerReady, peerActive, acknowledged;
    private BoxWire.State last;
    private ZoneCells peerRetained = ZoneCells.EMPTY;
    private boolean receiptKnown;
    private BoxWire.Delta pending;

    public BoxExchange(ProxySections pages, ProxySections.Access access, Predicate<BoxWire.Message> send) {
        this(pages, access, send, null);
    }

    public BoxExchange(ProxySections pages, ProxySections.Access access, Predicate<BoxWire.Message> send,
                       BlockBoxManifest initial) {
        regional = initial == null ? -1 : initial.geometryRevision();
        if (initial != null) {
            revision = advertised = remote = initial.layoutRevision();
            cells = advertisedCells = remoteCells = initial.bounds().cells();
        }
        this.pages = pages;
        this.access = access;
        this.send = send;
        pages.reset();
    }

    private boolean activeBaseline() { return cells != null && projected && peerReady && acknowledged && peerActive; }

    public boolean canRelayout(BlockBoxManifest next) {
        return activeBaseline() && next.geometryRevision() == regional && next.layoutRevision() > revision
            && !advertisedCells.exceedsChanges(next.bounds().cells(), BoxWire.MAX_CELL_CHANGES)
            && !cells.exceedsChanges(next.bounds().cells(), BoxWire.MAX_CELL_CHANGES)
            && (next.layoutRevision() != remote || remoteCells.equals(next.bounds().cells()));
    }
    public boolean peerAhead() { return remote > revision; }
    public boolean layoutCurrent() { return revision == advertised && revision == remote; }
    boolean canEditCell() { return activeBaseline() && layoutCurrent(); }

    /** The durable local manifest is the only authority. Peers publish the same committed edit independently. */
    public void relayout(BlockBoxManifest next, ZoneSpatialIndex index) {
        if (!canRelayout(next)) throw new IllegalStateException("Missing or inconsistent box edit baseline");
        var after = next.bounds().cells();
        pages.relayout(index, cells.changesTo(after));
        // Old packets beyond the cut cannot be installed. Resample their current values on the new mask.
        for (var delta : unconfirmed) pages.retry(delta);
        if (pending != null) pages.retry(pending);
        unconfirmed.clear();
        pending = null;
        inbound.clear();
        through = sent;
        last = null;
        receiptKnown = false;
        revision = next.layoutRevision();
        cells = after;
    }

    private void acceptEdit(BoxWire.CellDelta edit) throws IOException {
        if (!activeBaseline()) throw new IOException("Cell edit before the projection baseline");
        if (edit.revision() <= remote) return;
        if (edit.baseRevision() != remote || edit.sentThrough() < received || edit.sentThrough() - received > WINDOW)
            throw new IOException("Missing projection edit or invalid sequence");
        ZoneCells next;
        try { next = remoteCells.apply(edit.changes()); }
        catch (IllegalArgumentException failed) { throw new IOException("Invalid projection edit", failed); }
        if (edit.revision() == revision && !next.equals(cells)) throw new IOException("Peer cell mask differs from the save");
        remoteCells = next;
        remote = edit.revision();
        receiptKnown = false;
        // TCP orders the marker after every old packet. The sender retained and requeued unacknowledged cells.
        inbound.clear();
        received = edit.sentThrough();
        last = null;
    }

    public void receive(BoxWire.Message message, long now, Consumer<BoxWire.Message> auxiliary) throws IOException {
        if (message instanceof BoxWire.CellDelta edit) {
            acceptEdit(edit);
        } else if (!layoutCurrent() && (message instanceof BoxWire.Hello || message instanceof BoxWire.Delta
            || message instanceof BoxWire.State)) {
            // The codec already discarded packets from other layouts. These would skip a marker.
            throw new IOException("Missing projection cell marker");
        } else if (message instanceof BoxWire.Hello hello) {
            pages.accept(hello);
            last = null;
        } else if (message instanceof BoxWire.Delta delta) {
            if (!announced || inbound.size() >= WINDOW || delta.sequence() != received + inbound.size() + 1)
                throw new IOException("Out-of-order box projection");
            inbound.addLast(delta);
        } else if (message instanceof BoxWire.State state) {
            if (!announced || state.through() < through || state.through() > sent)
                throw new IOException("Invalid projection acknowledgement");
            acknowledged = true;
            through = state.through();
            while (!unconfirmed.isEmpty() && unconfirmed.peekFirst().sequence() <= through) unconfirmed.removeFirst();
            if (state.repeat() && !receiptKnown) throw new IOException("Missing retained-cell baseline");
            if (!state.repeat()) {
                peerRetained = state.retained();
                receiptKnown = true;
            }
            peerReady = state.ready();
            peerActive = state.active();
        } else auxiliary.accept(message);
        lastReceipt = now;
    }

    public void tick(boolean active, long now) { tick(active, now, true); }

    boolean advertiseLayout() {
        if (advertised != revision) {
            var edit = new BoxWire.CellDelta(advertised, revision, sent, advertisedCells.changesTo(cells));
            if (!send.test(edit)) return false;
            advertised = revision;
            advertisedCells = cells;
        }
        return true;
    }

    void tick(boolean active, long now, boolean biomesReady) {
        if (!advertiseLayout()) return;
        // The previous projection stays visible while the other side adopts the persisted mask.
        if (remote != revision) return;
        // Sampling and native installation each have their own bounded slice of a tick.
        pages.sample(access, WINDOW * BoxWire.MAX_CELLS, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4));
        if (!acknowledged && (!announced || now - lastHello >= HEARTBEAT) && pages.readyToAnnounce()) {
            if (send.test(pages.hello())) {
                announced = true;
                lastHello = now;
            }
        }
        pages.retryRetained(access, System.nanoTime() + TimeUnit.MICROSECONDS.toNanos(500));
        long receiveUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4);
        while (!inbound.isEmpty() && System.nanoTime() < receiveUntil) {
            if (!pages.apply(access,inbound.peekFirst(),receiveUntil)) break;
            received = inbound.removeFirst().sequence();
        }
        if (!pages.hasPeer()) return;
        long sendUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1);
        while (sent - through < WINDOW) {
            if (pending == null) pending = pages.collect(sent+1,BoxWire.MAX_CELLS);
            if (pending == null || !send.test(pending)) break;
            sent = pending.sequence();
            unconfirmed.addLast(pending);
            pending = null;
            if (System.nanoTime() >= sendUntil) break;
        }
        // Once the baseline is confirmed, a live change does not put the entire zone back to sleep.
        if (!projected && biomesReady && shapesConfirmed()) projected = true;
        var status = new BoxWire.State(received, projected, active, pages.retainedSingles(cells));
        if (!status.equals(last) || now - lastStatus >= HEARTBEAT) {
            var update = last != null && last.retained().equals(status.retained()) ? status.withoutMask() : status;
            if (send.test(update)) {
                lastStatus = now;
                last = status;
            }
        }
    }

    /** A receipt for the shape can leave the old buffer at that coordinate until it is empty. */
    public boolean shapesConfirmed() { return layoutCurrent() && pages.complete() && pending == null && sent == through; }
    public boolean peerRetains(long position) { return peerRetained.contains(position); }
    public boolean drained() { return shapesConfirmed() && peerRetained.isEmpty(); }

    /** Existing transfers can settle before a resource-bearing proxy can be replaced. */
    public boolean negotiated(long now) {
        return announced && acknowledged && pages.hasPeer() && !stale(now);
    }

    public boolean ready(long now) {
        return projected && peerReady && negotiated(now);
    }

    public boolean stale(long now) { return acknowledged && now - lastReceipt > OFFLINE; }
    public boolean peerActive() { return peerActive; }
    public long sent() { return sent; }
    public long received() { return received; }
}
