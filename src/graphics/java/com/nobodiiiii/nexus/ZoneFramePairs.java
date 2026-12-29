package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;

/**
 * Foreground render thread only. Capture N while the other renderer is working.
 * Strict presentation advances with matched views. Smooth presentation advances
 * with the native camera, using only the peer's original, completed planes.
 */
final class ZoneFramePairs implements AutoCloseable {
    private static final int MAX_SLOTS = 6;
    private static final long BUDGET = 384L << 20;
    private static final long IDLE_RELEASE = 2_000_000_000L;
    static final long MAX_AGE = 250_000_000L;
    private static final long WAIT_NOTICE = 1_000_000_000L;

    /** Local vanilla pick, never serialized. It may veto a cross-world use, never select its target. */
    record Pick(int type, long id, int face) {
        static final Pick MISS = new Pick(0, 0, 0);
        static Pick block(long pos, int face) { return new Pick(1, pos, face); }
        static Pick entity(int id) { return new Pick(2, id, 0); }
        static Pick actor(int id) { return new Pick(3, id, 0); }
        static Pick projection(long pos,int face) { return new Pick(4,pos,face); }
    }

    private static final class Slot implements AutoCloseable {
        final ZoneOpaquePass opaque;
        ZoneNativeTarget world = new ZoneNativeTarget();
        ZoneFrameSync.Sample sample;
        long revision;
        Pick pick;
        Area output, crop;
        ZoneMainComposite.Local local;
        boolean complete;

        Slot(ZoneOpaquePass first) {
            opaque = first == null ? new ZoneOpaquePass() : new ZoneOpaquePass(first);
        }

        void capture(int sheets, boolean owned, int fragments) {
            var layers = opaque.layers;
            if (sheets > 0 && (layers.framebuffers[0] == 0 || fragments != 0 && fragments != layers.atlasFbo))
                throw new IllegalStateException("Missing transparent attachments for the captured view");
            local = sheets > 0 ? new ZoneMainComposite.Local(opaque.colorTexture(), opaque.depthTexture(),
                layers.colors[0], layers.depths[0], sheets > 1 ? layers.colors[1] : 0, sheets > 1 ? layers.depths[1] : 0,
                false, owned, 0, fragments == 0 ? 0 : layers.atlas)
                : new ZoneMainComposite.Local(opaque.colorTexture(), opaque.depthTexture());
        }

        void snapshot(int target) {
            var view = sample.frame();
            world.snapshot(target, view.width, view.height, new Area(0, 0, view.width, view.height), true);
        }

        @Override public void close() {
            world.close();
            opaque.close();
        }
    }

    private final Slot[] slots = new Slot[MAX_SLOTS];
    private ZoneNativeTarget completed = new ZoneNativeTarget();
    // A delayed hit resolves straight to the foreground. Keep its immutable
    // inputs until superseded, or materialize the repeat image once on demand.
    private record Replay(Slot slot, ZoneGpuFrames.Image image, ZoneMainComposite compositor, boolean peerSpecial) {}
    private Replay replay;
    private final ZoneBackground waiting = new ZoneBackground();
    private ZoneFrameSync.Sample displayed;
    private ZoneFrameSync.Sample warpSource;
    // GPU slots are recycled much sooner than published cameras. Keep the
    // native hit for exactly the sample it came from, never the slot index.
    private record Aim(long sample, Pick pick) {}
    private final Aim[] aims = new Aim[ZoneFrameSync.HISTORY];
    private Pick sourcePick;
    private ZoneFrameSync.Sample visibleSource;
    private long warped, swappedWarped, sameView, peerFormatChanges;
    private Pick currentPick, composedPick, visiblePick;
    private long visibleAt, visibleSample = -1, swappedNew, swappedRepeated;
    private int fragmentSources;
    private boolean trackingPick;
    private Slot writing;
    private Stamp generation;
    private ZoneFrameSync.Sample transition;
    private ZoneFrameSync.Config visibleConfig;
    private ZoneFrameSync visibleSync;
    private long visiblePeer;
    private boolean covering;
    private long revision = -1, floor, pinned, previousPin, pinChanged;
    private int limit, cursor;
    private long missed, skipped, repeated, accepted, immediate, waitingSince, idleSince;
    private boolean fresh;
    private final java.util.function.LongSupplier clock;

    ZoneFramePairs() { this(System::nanoTime); }
    ZoneFramePairs(java.util.function.LongSupplier clock) { this.clock = clock; }

    static int capacity(int width, int height) {
        // Native color/depth, pre-transparency color/depth, sheets and fragment atlas.
        return Math.min(MAX_SLOTS, Math.max(4, (int) (BUDGET / (24L * width * height))));
    }

    ZoneOpaquePass begin(ZoneFrameSync.Sample sample, long layoutRevision, Area output, Area crop, long inFlight) {
        idleSince = 0;
        var view = sample.frame();
        var stamp = new Stamp(view);
        if (!stamp.viewport().covers(crop) || !crop.covers(output))
            throw new IllegalArgumentException("Invalid paired camera or crop");
        if (generation == null || !generation.sameGeneration(stamp)) {
            if (generation != null && (generation.width() != view.width || generation.height() != view.height)) close();
            invalidate();
            generation = stamp;
            revision = layoutRevision;
            limit = capacity(view.width, view.height);
        } else if (revision != layoutRevision) changeLayout(layoutRevision);
        long now = clock.getAsLong();
        if (inFlight > pinned && inFlight <= view.cameraSampleId) {
            previousPin = pinned;
            pinned = inFlight;
            pinChanged = now;
        }
        cursor = writableSlot(now);
        if (slots[cursor] == null) slots[cursor] = new Slot(cursor == 0 ? null : slots[0].opaque);
        writing = slots[cursor];
        cursor = (cursor + 1) % limit;
        writing.complete = false;
        writing.local = null;
        writing.sample = sample;
        writing.revision = revision;
        writing.pick = null;
        writing.output = output;
        writing.crop = crop;
        return writing.opaque;
    }

    private void changeLayout(long next) {
        // Retire candidates by revision, even if the next edit restores the
        // previous mask. A cover never renews its sampling time or its pick.
        if (displayed != null && !warped()) transition = displayed;
        displayed = warpSource = visibleSource = null;
        currentPick = composedPick = visiblePick = sourcePick = null;
        trackingPick = true;
        fresh = false;
        writing = null;
        pinned = previousPin = 0;
        revision = next;
    }

    // Pins move independently of the write cursor. After a skip, the first
    // unpinned slot can be newer than one already consumed further around the ring.
    private int writableSlot(long now) {
        int oldest = -1;
        long oldestId = Long.MAX_VALUE;
        for (int n = 0; n < limit; n++) {
            int index = (cursor + n) % limit;
            Slot slot = slots[index];
            if (replay != null && slot == replay.slot) continue;
            if (slot == null || !slot.complete || slot.revision != revision) return index;
            long id = slot.sample.frame().cameraSampleId;
            if (id <= floor || now - slot.sample.receivedAt() > MAX_AGE) return index;
            // Cover the gap between the next START and the previous READY.
            if (id == pinned || id == previousPin && now - pinChanged <= MAX_AGE / 2) continue;
            if (id < oldestId) {
                oldest = index;
                oldestId = id;
            }
        }
        // Grow only under actual pressure. Even at 4K allow two unpinned
        // candidates in addition to both START pins and the deferred repeat.
        if (limit < MAX_SLOTS && limit < (replay == null ? 5 : 6)) return limit++;
        return oldest;
    }

    void pick(Pick current) {
        if (writing == null) return;
        trackingPick = true;
        writing.pick = currentPick = current;
        long id = writing.sample.frame().cameraSampleId;
        aims[(int)(id % aims.length)] = new Aim(id, current);
    }

    boolean outlineMatches() {
        return !trackingPick || displayed != null && composedPick != null && composedPick.equals(currentPick)
            && (!warped() || clock.getAsLong() - warpSource.receivedAt() <= MAX_AGE);
    }

    // The swap can be skipped after composition (handoff, cell edit, menu).
    // Only a visible swap should change the click guard.
    long swapped(CameraFramePacket view) {
        if (displayed == null || view != displayed.frame()) return -1;
        var sync = ZoneRenderSession.frames();
        visibleSync = sync;
        visiblePeer = sync == null ? 0 : sync.peerRevision();
        visibleConfig = sync == null ? null : sync.config();
        if (sync != null && (!sync.ownsAuthority(visibleConfig) || visibleConfig.layoutRevision() != revision
                || !visibleConfig.matches(view))) {
            visiblePick = null;
            return -1;
        }
        visiblePick = composedPick;
        visibleSource = warpSource;
        visibleAt = warped() ? warpSource.receivedAt() : displayed.receivedAt();
        if (!Features.DETAILS) return clock.getAsLong() - displayed.receivedAt();
        // A newly composed pair can miss its first swap. Count it when its
        // sample actually reaches the foreground, even if that draw was a repeat.
        if (visibleSample == view.cameraSampleId) {
            ZoneRenderSession.diagnostic("zonePairSwapRepeated", ++swappedRepeated);
        } else if (warped()) {
            ZoneRenderSession.diagnostic("zonePairSwapWarped", ++swappedWarped);
        } else ZoneRenderSession.diagnostic("zonePairSwapNew", ++swappedNew);
        visibleSample = view.cameraSampleId;
        return clock.getAsLong() - displayed.receivedAt();
    }

    private static boolean reject(Count reason) {
        reason.hit();
        return false;
    }

    boolean permits(Pick current) {
        if (!trackingPick) return visibleSource == null || reject(Count.BLOCK_FRAME_STALE);
        if (visibleConfig != null) {
            var sync = ZoneRenderSession.frames();
            var currentConfig = sync == null ? null : sync.config();
            if (sync == null || sync != visibleSync || sync.peerRevision() != visiblePeer
                    || !sync.peerConnected() || !sync.ownsAuthority(currentConfig)
                    || !visibleConfig.sameTransport(currentConfig) || currentConfig.epoch() != visibleConfig.epoch()
                    || currentConfig.layoutRevision() != visibleConfig.layoutRevision()) return reject(Count.BLOCK_FRAME_CHANGED);
        }
        if (visibleSource != null) {
            var sync = ZoneRenderSession.frames();
            long id = visibleSource.frame().cameraSampleId;
            if (sync == null || !sync.canWarp(sync.config(), id) || sync.sample(id) != visibleSource)
                return reject(Count.BLOCK_FRAME_STALE);
        }
        if (visiblePick == null) return reject(Count.BLOCK_FRAME_STALE);
        if (!visiblePick.equals(current)) return reject(Count.BLOCK_FRAME_TARGET);
        return clock.getAsLong() - visibleAt <= MAX_AGE || reject(Count.BLOCK_FRAME_STALE);
    }

    void capture(int target) {
        if (writing == null) throw new IllegalStateException("No current world capture");
        writing.capture(0, false, 0);
        saveWorld(target);
    }

    void capture(int target, boolean owned, int fragments) {
        capture(owned, fragments);
        saveWorld(target);
    }

    // Only the contiguous finishFrame -> present path keeps the native
    // framebuffer live. Standalone captures must survive immediate reuse.
    void capture(boolean owned, int fragments) {
        capture(owned, fragments, 2);
    }

    void capture(boolean owned, int fragments, int sheets) {
        if (writing == null) throw new IllegalStateException("No current world capture");
        writing.capture(sheets, owned, fragments);
    }

    private void saveWorld(int target) {
        writing.snapshot(target);
        writing.complete = true;
        writing = null;
    }

    private Slot match(CameraFramePacket live, long id, long now) {
        if (id <= floor || id > live.cameraSampleId) return null;
        for (Slot slot : slots) {
            if (slot != null && slot.complete && slot.revision == revision && slot.sample.frame().cameraSampleId == id
                    && valid(live, slot.sample, now)) return slot;
        }
        return null;
    }

    private static boolean valid(CameraFramePacket live, ZoneFrameSync.Sample sample, long now) {
        var view = sample.frame();
        return now - sample.receivedAt() <= MAX_AGE && view.activeOwnerEpoch == live.activeOwnerEpoch
            && view.resourceEpoch == live.resourceEpoch && view.borderRev == live.borderRev
            && view.width == live.width && view.height == live.height
            && view.zoneBounds.cells().equals(live.zoneBounds.cells()) && view.liveBounds.cells().equals(live.liveBounds.cells());
    }

    /** Never wait on a peer fence, including on the first visible or handoff frame. */
    CameraFramePacket present(ZoneMainComposite compositor, ZoneGpuFrames gpu, ZoneFrameSync sync,
                              ZoneFrameSync.Config config, CameraFramePacket live, int target, boolean peerSpecial) {
        // Standalone captures already own a snapshot. Their completion
        // fence must not include the incoming worker's texture wait.
        if (gpu != null && writing == null) gpu.markSceneCaptured();
        try {
            return select(compositor, gpu, sync, config, live, target, peerSpecial);
        } finally {
            writing = null;
            if (gpu != null) gpu.finishScene();
        }
    }

    private CameraFramePacket select(ZoneMainComposite compositor, ZoneGpuFrames gpu, ZoneFrameSync sync,
                                     ZoneFrameSync.Config config, CameraFramePacket live, int target, boolean peerSpecial) {
        long now = clock.getAsLong();
        var current = sync == null ? null : sync.config();
        covering = false;
        if (gpu != null && current != null && sync.peerConnected() && config.sameTransport(current) && sync.ownsAuthority(current)
                && current.epoch() == live.activeOwnerEpoch && generation != null
                && generation.sameGeneration(new Stamp(live)) && current.layoutRevision() != revision) {
            // Includes a deferred capture and a commit that raced the world draw.
            changeLayout(current.layoutRevision());
            repeat(live, target, now);
            return null;
        }
        // A window landing must first swap an exact pair of the new generation.
        var window = sync == null ? null : sync.localWindow();
        boolean smooth = current != null && sync.smooth() && (window == null
            || window.front() && window.frontEpoch() == current.epoch() && window.ready(current));
        if (warped() && (!smooth || !sync.canWarp(current, warpSource.frame().cameraSampleId)
                || !sameBounds(warpSource.frame(), live) || now - warpSource.receivedAt() > ZonePeerWarp.MAX_AGE)) {
            displayed = warpSource = null;
        }
        if (gpu == null || current == null || !sync.peerConnected() || !config.sameTransport(current) || !current.matches(live)
                || current.layoutRevision() != revision || !sync.ownsAuthority(current)) {
            missing(now);
            if (!Features.DETAILS) return null;
            ZoneRenderSession.diagnostic("zonePairReason", gpu == null ? "gpu_unavailable" : current == null
                ? "no_configuration" : !sync.peerConnected() ? "disconnected" : !config.sameTransport(current) ? "transport_changed"
                : current.layoutRevision() != revision ? "layout_changed"
                : !current.matches(live) ? "view_changed" : "authority_changed");
            ZoneRenderSession.diagnostic("zonePairMode", "waiting");
            ZoneRenderSession.diagnostic("zonePairMisses", missed);
            ZoneRenderSession.diagnostic("zonePairAgeMs", -1.0);
            return null;
        }
        var stamp = new Stamp(live);
        if (writing != null && (writing.sample.frame() != live || writing.local == null)) writing = null;
        boolean liveWorld = writing != null
            && live.cameraSampleId > floor && valid(live, writing.sample, now);
        boolean drawn = smooth
            ? smooth(compositor, gpu, sync, current, stamp, live, target, peerSpecial, liveWorld, now)
            : strict(compositor, gpu, stamp, live, target, peerSpecial, liveWorld, now);
        if (!drawn) repeat(live, target, now);
        boolean projected = drawn && warped();
        var shown = displayed;
        if (shown != null) sync.composed(live, warped() ? warpSource : shown);
        if (!Features.DETAILS) return shown == null ? null : shown.frame();
        ZoneRenderSession.diagnostic("zoneFastSync", sync.cameraTransport());
        if (drawn) {
            ZoneRenderSession.diagnostic("zoneFragmentLocal", (fragmentSources & 1) != 0 ? "list" : "sheets");
            ZoneRenderSession.diagnostic("zoneFragmentPeer", (fragmentSources & 2) != 0 ? "list" : "sheets");
            ZoneRenderSession.diagnostic("zoneFragmentSamples", compositor.fragmentSamples());
            ZoneRenderSession.diagnostic("zoneFragmentFallbackSamples", compositor.fallbackSamples());
        }
        ZoneRenderSession.diagnostic("zonePairReason", projected ? "peer_warp" : fresh ? (fragmentSources == 3 ? "none" : "sheet_path")
            : shown == null ? "no_valid_pair" : "no_new_pair");
        ZoneRenderSession.diagnostic("zonePairMode", covering ? "layout_cover" : shown == null ? "waiting" : projected ? "warped" : fresh ? "paired" : "held");
        ZoneRenderSession.diagnostic("zonePairAccepted", accepted);
        ZoneRenderSession.diagnostic("zonePairImmediate", immediate);
        ZoneRenderSession.diagnostic("zonePairRepeated", repeated);
        ZoneRenderSession.diagnostic("zonePairSkipped", skipped);
        ZoneRenderSession.diagnostic("zonePairMisses", missed);
        ZoneRenderSession.diagnostic("zonePairRequested", live.cameraSampleId);
        ZoneRenderSession.diagnostic("zonePairAgeMs", shown == null ? -1.0 : (now - shown.receivedAt()) / 1e6);
        return shown == null ? null : shown.frame();
    }

    boolean compose(ZoneMainComposite compositor, CameraFramePacket live, Stamp stamp, Area area,
                    ZoneMainComposite.Peer peer, int target, boolean peerSpecial, long now) {
        if (tryPair(compositor, live, stamp, area, peer, target, peerSpecial, now)) return true;
        repeat(live, target, now);
        return false;
    }

    private static ZoneMainComposite.Peer peer(ZoneGpuFrames.Image image) {
        var color = image.colorSpace();
        return new ZoneMainComposite.Peer(image.texture(0), image.texture(1), image.texture(2),
            color == ColorSpace.LINEAR_OWNED_DEPTH || color == ColorSpace.LINEAR_FRAGMENTS,
            color == ColorSpace.LINEAR_FRAGMENTS ? image.texture(3) : 0);
    }

    private boolean tryPair(ZoneMainComposite compositor, CameraFramePacket live, Stamp stamp, Area area,
                            ZoneMainComposite.Peer peer, int target, boolean peerSpecial, long now) {
        Slot selected = match(live, stamp.cameraSampleId(), now);
        if (selected == null || !area.equals(selected.crop) || !stamp.equals(new Stamp(selected.sample.frame()))) return false;
        resolve(compositor, live, selected, peer, target, peerSpecial, false);
        return true;
    }

    // Published cameras share the immutable layout and held-cell snapshot until either changes.
    private static boolean sameBounds(CameraFramePacket a, CameraFramePacket b) {
        return a.zoneBounds == b.zoneBounds && a.liveBounds == b.liveBounds;
    }

    private boolean strict(ZoneMainComposite compositor, ZoneGpuFrames gpu, Stamp stamp, CameraFramePacket live,
                           int target, boolean peerSpecial, boolean liveWorld, long now) {
        var image = gpu.acquireReadyScene(stamp, null,
            id -> liveWorld && id == live.cameraSampleId || match(live, id, now) != null);
        try {
            // Preserve N before an older pair or a repeat overwrites the native
            // target. An exact hit can instead save the final image directly.
            boolean direct = liveWorld && image != null && stamp.equals(image.stamp()) && writing.crop.equals(image.area());
            if (writing != null) {
                if (liveWorld && !direct) saveWorld(target);
                gpu.markSceneCaptured();
            }
            if (image == null) return false;
            if (direct) {
                resolve(compositor, live, writing, peer(image), target, peerSpecial, true);
                return true;
            }
            var selected = match(live, image.stamp().cameraSampleId(), now);
            if (selected == null || !image.area().equals(selected.crop)
                    || !image.stamp().equals(new Stamp(selected.sample.frame()))) return false;
            selected.complete = false;
            var donor = peer(image);
            compositor.presentPair(selected.sample.frame(), selected.output, selected.local, donor, target,
                selected.crop, peerSpecial, selected.world);
            commit(selected, donor);
            replay = new Replay(selected, image, compositor, peerSpecial);
            exact(live, selected);
            return true;
        } finally {
            if (image != null && (replay == null || replay.image != image)) image.close();
        }
    }

    private boolean smooth(ZoneMainComposite compositor, ZoneGpuFrames gpu, ZoneFrameSync sync, ZoneFrameSync.Config config,
                           Stamp stamp, CameraFramePacket live, int target, boolean peerSpecial, boolean liveWorld, long now) {
        // Never substitute an older A, even when its exact B has just arrived.
        Slot selected = liveWorld ? writing : match(live, live.cameraSampleId, now);
        gpu.markSceneCaptured();
        if (selected == null || selected.sample.frame() != live) return false;
        long minimum = warped() ? warpSource.frame().cameraSampleId : floor;
        try (var image = gpu.acquireReadyScene(stamp, selected.crop, id -> {
            if (id < minimum || id > live.cameraSampleId || !sync.canWarp(config, id)) return false;
            var sample = sync.sample(id);
            return sample != null && sameBounds(sample.frame(), live) && now - sample.receivedAt() <= ZonePeerWarp.MAX_AGE
                && (sample == selected.sample || ZonePeerWarp.withinMotion(sample.frame(), live));
        })) {
            if (image == null) return false;
            long id = image.stamp().cameraSampleId();
            var source = sync.sample(id);
            if (source == null || !image.stamp().equals(new Stamp(source.frame())) || !sync.pinSource(config, source))
                return false;
            var peer = peer(image);
            if (source == selected.sample) {
                resolve(compositor, live, selected, peer, target, peerSpecial, liveWorld);
                return true;
            }
            selected.complete = false;
            boolean aligned = ZonePeerWarp.sameView(source.frame(),live);
            try {
                compositor.project(live, selected.output, selected.local, peer, liveWorld ? target : selected.world.framebuffer(),
                    selected.crop, peerSpecial, aligned ? null : source.frame());
            } catch (RuntimeException | LinkageError failure) {
                ZoneRenderSession.diagnostic("zonePairWarpError", failure.toString());
                throw failure;
            }
            long age = clock.getAsLong() - source.receivedAt();
            if (age > ZonePeerWarp.MAX_AGE || !sync.canWarp(config, id)) return false;
            if (source != warpSource) {
                Aim aim = aims[(int)(id % aims.length)];
                sourcePick = aim != null && aim.sample == id ? aim.pick : null;
            }
            complete(selected, peer, target, liveWorld);
            warpSource = source;
            // A projected image cannot supply an aim. Require agreement between
            // both actual native picks and check again against the visible swap.
            composedPick = sourcePick != null && sourcePick.equals(selected.pick) ? selected.pick : null;
            fresh = false;
            if (!Features.DETAILS) return true;
            ZoneRenderSession.diagnostic("zonePairWarped", ++warped);
            if (aligned) ZoneRenderSession.diagnostic("zonePairWarpSameView", ++sameView);
            ZoneRenderSession.diagnostic("zonePairWarpSource", id);
            ZoneRenderSession.diagnostic("zonePairWarpAgeMs", age / 1e6);
            return true;
        }
    }

    private void resolve(ZoneMainComposite compositor, CameraFramePacket live, Slot selected, ZoneMainComposite.Peer peer,
                         int target, boolean peerSpecial, boolean direct) {
        var view = selected.sample.frame();
        // Do not let a partially drawn frame be consumed again after an exception.
        selected.complete = false;
        compositor.compose(view, selected.output, selected.local, peer, direct ? target : selected.world.framebuffer(),
            selected.crop, peerSpecial);
        complete(selected, peer, target, direct);
        exact(live, selected);
    }

    private void exact(CameraFramePacket live, Slot selected) {
        warpSource = null;
        composedPick = selected.pick;
        fresh = true;
        if (!Features.DETAILS) return;
        accepted++;
        if (selected.sample.frame().cameraSampleId == live.cameraSampleId) immediate++;
    }

    private void complete(Slot selected, ZoneMainComposite.Peer peer, int target, boolean direct) {
        if (direct) selected.snapshot(target);
        else selected.world.present(target);
        commit(selected, peer);
    }

    private void commit(Slot selected, ZoneMainComposite.Peer peer) {
        releaseReplay();
        if (Features.DETAILS) {
            int sources = (selected.local.fragments() != 0 ? 1 : 0) | (peer.fragments() != 0 ? 2 : 0);
            if (displayed != null && ((sources ^ fragmentSources) & 2) != 0)
                ZoneRenderSession.diagnostic("zoneFragmentPeerChanges", ++peerFormatChanges);
            fragmentSources = sources;
            ZoneRenderSession.diagnostic("zonePairPixels", selected.output.width()*selected.output.height());
        }
        var view = selected.sample.frame();
        ZoneNativeTarget old = completed;
        completed = selected.world;
        selected.world = old;
        if (Features.DETAILS && floor != 0) skipped += Math.max(0, view.cameraSampleId - floor - 1);
        floor = view.cameraSampleId;
        displayed = selected.sample;
        transition = null;
        covering = false;
        waitingSince = 0;
    }

    private void releaseReplay() {
        if (replay == null) return;
        replay.image.close();
        replay = null;
    }

    private void redisplay(int target) {
        if (replay != null) {
            var slot = replay.slot;
            // commit moved this slot's original native background to completed.
            // No other sample may overwrite its opaque or translucent planes.
            try {
                replay.compositor.compose(slot.sample.frame(), slot.output, slot.local, peer(replay.image),
                    completed.framebuffer(), slot.crop, replay.peerSpecial);
            } catch (RuntimeException | Error failure) {
                displayed = transition = null;
                throw failure;
            } finally { releaseReplay(); }
        }
        completed.present(target);
    }

    private void missing(long now) {
        releaseReplay();
        if (waitingSince == 0) waitingSince = now;
        fresh = false;
        displayed = warpSource = transition = null;
        covering = false;
        if (Features.DETAILS) missed++;
    }

    boolean repeat(CameraFramePacket live, int target, long now) {
        fresh = false;
        covering = false;
        if (displayed == null || !valid(live, displayed, now)) {
            if (transition != null && now - transition.receivedAt() <= MAX_AGE && generation.sameGeneration(new Stamp(live))) {
                redisplay(target);
                covering = true;
                return false;
            }
            missing(now);
            return false;
        }
        redisplay(target);
        if (Features.DETAILS) repeated++;
        return true;
    }

    boolean fresh() { return fresh; }
    CameraFramePacket cover() { return covering ? transition.frame() : null; }
    boolean warped() { return warpSource != null; }
    boolean warpCurrent(ZoneFrameSync sync, ZoneFrameSync.Config config) {
        return warped() && sync != null && sync.canWarp(config, warpSource.frame().cameraSampleId)
            && clock.getAsLong() - warpSource.receivedAt() <= ZonePeerWarp.MAX_AGE;
    }
    boolean stalled() { return waitingSince != 0 && clock.getAsLong() - waitingSince >= MAX_AGE; }

    // Paint only the foreground window's back buffer. This must never certify a
    // scene, transfer focus, issue an input grant or enter a peer texture.
    boolean showWait(UiGeometry geometry) {
        // An unsupported framebuffer can reject the scene before present() runs.
        if (waitingSince == 0) {
            missing(clock.getAsLong());
            ZoneRenderSession.diagnostic("zonePairReason", "presentation_unavailable");
        }
        if (!stalled() || geometry == null || geometry.physicalWidth() <= 0 || geometry.physicalHeight() <= 0) return false;
        var sync = ZoneRenderSession.frames();
        if (sync != null && sync.peerConnected() && clock.getAsLong() - waitingSince < WAIT_NOTICE) return false;
        trackingPick = true;
        visiblePick = null;
        waiting.draw(0, geometry.physicalWidth(), geometry.physicalHeight(),
            ZoneLocalSession.platform().translate("epoch_nexus.gui.frame_wait"));
        waiting.recordCover("zoneWaitDraw", sync);
        return true;
    }

    // A brief glance away should not churn allocations. A sustained native-only
    // view does not need to keep several full-size world and depth textures.
    void idle() {
        invalidate();
        if (generation == null) return;
        long now = clock.getAsLong();
        if (idleSince == 0) idleSince = now;
        else if (now - idleSince >= IDLE_RELEASE) close();
    }

    void invalidate() {
        releaseReplay();
        for (Slot s : slots) if (s != null) {
            s.complete = false;
            s.sample = null;
        }
        writing = null;
        displayed = warpSource = null;
        visibleSource = null;
        sourcePick = null;
        java.util.Arrays.fill(aims, null);
        visibleSample = -1;
        trackingPick = false;
        currentPick = composedPick = visiblePick = null;
        transition = null;
        visibleConfig = null;
        visibleSync = null;
        covering = false;
        waitingSince = floor = pinned = previousPin = pinChanged = 0;
        fresh = false;
    }

    @Override public void close() {
        invalidate();
        waiting.close();
        completed.close();
        for (int i = slots.length - 1; i >= 0; --i) {
            if (slots[i] != null) slots[i].close();
            slots[i] = null;
        }
        cursor = limit = 0;
        idleSince = 0;
        generation = null;
    }
}
