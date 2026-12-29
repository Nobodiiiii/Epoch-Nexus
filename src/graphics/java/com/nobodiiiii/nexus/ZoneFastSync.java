package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.GpuBridgeLoader;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.protocol.FrameLayout;
import com.nobodiiiii.nexus.protocol.FrameNotice;
import com.nobodiiiii.nexus.protocol.FrameStamp;
import com.nobodiiiii.nexus.protocol.TransportHello;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.ScissorRect;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Lock-free shared-memory + Win32 event hot path for camera wakeup, SCENE completion
 * notices, and peer in-flight sample tracking. Zero backpressure, never blocks writers.
 */
final class ZoneFastSync implements AutoCloseable {
    private static final int FLAG_TRANSFORM = 1, FLAG_PLAYER = 2, FLAG_ACTORS = 16, FLAG_HELD = 32;
    private static final int CAMERA_BYTES = 1520; // native sync.cpp CAM_MAX
    private static final int SCENE_BYTES = 84;

    record CameraPayload(long sampleId, long resourceEpoch, long borderRev, long ownerEpoch, long layoutRevision,
                         long qpc, long frequency, double posX, double posY, double posZ,
                         double playerX, double playerY, double playerZ, double speed, ZoneFrameSync.PlayerView player,
                         float yaw, float pitch, float roll, float fov, float nearPlane, float farPlane, float partialTick,
                         ZoneViewTransform transform, ScissorRect actors, ZoneCells held) {
        CameraFramePacket toPacket(ZoneFrameSync.Config config, ZoneBounds scene) {
            return new CameraFramePacket(sampleId, new ZoneCameraMath.Vec3(posX, posY, posZ),
                yaw, pitch, roll, fov, nearPlane, farPlane, config.layout().width, config.layout().height, partialTick,
                ownerEpoch, resourceEpoch, borderRev, scene, transform, config.bounds(), actors);
        }
    }

    private final long handle;
    private final ByteBuffer camWrite = ByteBuffer.allocateDirect(CAMERA_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer camRead = ByteBuffer.allocateDirect(CAMERA_BYTES + Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer sceneWrite = ByteBuffer.allocateDirect(256).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer sceneRead = ByteBuffer.allocateDirect(256).order(ByteOrder.LITTLE_ENDIAN);
    private final long[] inFlightBuf = new long[2];
    private ZoneCells sentCells, receivedCells;
    private long[] sentPositions, receivedPositions;
    private final Consumer<CameraPayload> onCamera;
    private final BiConsumer<Long, FrameNotice> onScene;
    private final Thread waiter;
    private volatile boolean closed;
    private long lastCamSeq, lastSceneSeq;

    private ZoneFastSync(long handle, Consumer<CameraPayload> onCamera, BiConsumer<Long, FrameNotice> onScene) {
        this.handle = handle;
        this.onCamera = onCamera;
        this.onScene = onScene;
        waiter = new Thread(this::loop, "Epoch Nexus fast sync");
        waiter.setDaemon(true);
        waiter.start();
    }

    static ZoneFastSync open(Consumer<CameraPayload> onCamera, BiConsumer<Long, FrameNotice> onScene) {
        if (!GpuBridgeLoader.available()) return null;
        long handle = NativeGpuBridge.syncOpen();
        return handle > NativeGpuBridge.BUSY ? new ZoneFastSync(handle, onCamera, onScene) : null;
    }

    static ZoneFastSync openImported(NativeGpuBridge.SyncOffer offer,
                                     Consumer<CameraPayload> onCamera, BiConsumer<Long, FrameNotice> onScene) {
        if (!GpuBridgeLoader.available() || offer == null) return null;
        long handle = NativeGpuBridge.syncImport(offer);
        return handle > NativeGpuBridge.BUSY ? new ZoneFastSync(handle, onCamera, onScene) : null;
    }

    NativeGpuBridge.SyncOffer exportTo(NativeGpuBridge.Identity peer) {
        if (closed || peer == null) return null;
        var res = NativeGpuBridge.syncExport(handle, peer);
        return res.status() == NativeGpuBridge.OK ? res.data() : null;
    }

    synchronized boolean writeCamera(ZoneFrameSync.Sample sample, long layoutRevision) {
        if (closed || sample == null) return false;
        int len = encodeCamera(camWrite, sample, layoutRevision);
        return len > 0 && NativeGpuBridge.syncWrite(handle, NativeGpuBridge.SYNC_CAMERA, camWrite, len) > 0;
    }

    synchronized boolean writeScene(long generation, FrameNotice notice) {
        if (closed || notice == null) return false;
        encodeScene(sceneWrite, generation, notice);
        return NativeGpuBridge.syncWrite(handle, NativeGpuBridge.SYNC_SCENE, sceneWrite, SCENE_BYTES) > 0;
    }

    void markRendering(long sampleId, long epoch) {
        if (!closed) NativeGpuBridge.syncWriteInFlight(handle, sampleId, epoch);
    }

    synchronized long peerInFlight(long expectedEpoch) {
        if (closed || !NativeGpuBridge.syncReadInFlight(handle, inFlightBuf)) return 0;
        return inFlightBuf[1] == expectedEpoch ? inFlightBuf[0] : 0;
    }

    private void loop() {
        while (!closed) {
            int mask = NativeGpuBridge.syncWait(handle, 25);
            if (mask < 0 || closed) break;
            if ((mask & 1) != 0 || mask == 0) drainCamera();
            if ((mask & 2) != 0 || mask == 0) drainScene();
        }
    }

    private void drainCamera() {
        long seq = NativeGpuBridge.syncRead(handle, NativeGpuBridge.SYNC_CAMERA, lastCamSeq, camRead);
        if (seq <= 0) return;
        lastCamSeq = seq;
        int len = camRead.getInt(0);
        if (len < 144 || len > CAMERA_BYTES) return;
        try {
            var payload = decodeCamera(camRead, 4, len);
            if (payload != null) onCamera.accept(payload);
        } catch (RuntimeException ignored) {
            // Invalid payload; TCP fallback remains authoritative.
        }
    }

    private void drainScene() {
        long seq = NativeGpuBridge.syncRead(handle, NativeGpuBridge.SYNC_SCENE, lastSceneSeq, sceneRead);
        if (seq <= 0) return;
        lastSceneSeq = seq;
        int len = sceneRead.getInt(0);
        if (len != SCENE_BYTES) return;
        try {
            decodeScene(sceneRead, 4, onScene);
        } catch (RuntimeException ignored) {
            // Invalid notice; TCP fallback remains authoritative.
        }
    }

    private int encodeCamera(ByteBuffer buf, ZoneFrameSync.Sample sample, long layoutRevision) {
        var cam = sample.frame();
        buf.clear();
        buf.putLong(cam.cameraSampleId).putLong(cam.resourceEpoch).putLong(cam.borderRev)
            .putLong(cam.activeOwnerEpoch).putLong(layoutRevision).putLong(sample.qpc()).putLong(sample.frequency());
        buf.putDouble(cam.position.x).putDouble(cam.position.y).putDouble(cam.position.z)
            .putDouble(sample.playerX()).putDouble(sample.playerY()).putDouble(sample.playerZ()).putDouble(sample.speed());
        buf.putFloat(cam.yaw).putFloat(cam.pitch).putFloat(cam.roll).putFloat(cam.fov)
            .putFloat(cam.nearPlane).putFloat(cam.farPlane).putFloat(cam.partialTick);
        int flags = 0;
        if (cam.transform != null) flags |= FLAG_TRANSFORM;
        if (sample.player()!=null) flags |= FLAG_PLAYER;
        if (cam.actors != null) flags |= FLAG_ACTORS;
        if (!sample.held().isEmpty()) flags |= FLAG_HELD;
        buf.putInt(flags);
        var player=sample.player();
        if (player!=null) buf.putDouble(player.oldX()).putDouble(player.oldY()).putDouble(player.oldZ()).putFloat(player.eyeHeight());
        if (cam.transform != null) cam.transform.write(buf);
        if (cam.actors != null) putRect(buf, cam.actors);
        if ((flags & FLAG_HELD) != 0) {
            // One self-contained snapshot per sample. Never truncate a bulk edit.
            if (sample.held().size() > ZoneRenderCells.LIMIT || sample.held().size() > buf.remaining() / Long.BYTES) return 0;
            if (sentCells != sample.held()) {
                sentPositions = sample.held().positions();
                sentCells = sample.held();
            }
            for (long position : sentPositions) buf.putLong(position);
        }
        return buf.position();
    }

    private CameraPayload decodeCamera(ByteBuffer buf, int offset, int length) {
        buf.limit(offset + length).position(offset);
        long sampleId = buf.getLong(), resource = buf.getLong(), border = buf.getLong();
        long epoch = buf.getLong(), layoutRev = buf.getLong(), qpc = buf.getLong(), freq = buf.getLong();
        if (sampleId < 1) return null;
        double px = buf.getDouble(), py = buf.getDouble(), pz = buf.getDouble();
        double plx = buf.getDouble(), ply = buf.getDouble(), plz = buf.getDouble(), speed = buf.getDouble();
        if (!Double.isFinite(plx) || !Double.isFinite(ply) || !Double.isFinite(plz) || !Double.isFinite(speed) || speed < 0)
            return null;
        float yaw = buf.getFloat(), pitch = buf.getFloat(), roll = buf.getFloat(), fov = buf.getFloat();
        float near = buf.getFloat(), far = buf.getFloat(), partial = buf.getFloat();
        int flags = buf.getInt();
        if ((flags & ~(FLAG_TRANSFORM | FLAG_PLAYER | FLAG_ACTORS | FLAG_HELD)) != 0) return null;
        var player=(flags & FLAG_PLAYER)==0 ? null
            : new ZoneFrameSync.PlayerView(buf.getDouble(),buf.getDouble(),buf.getDouble(),buf.getFloat());
        ZoneViewTransform transform = (flags & FLAG_TRANSFORM) != 0 ? ZoneViewTransform.read(buf) : null;
        ScissorRect actors = (flags & FLAG_ACTORS) != 0 ? getRect(buf) : null;
        ZoneCells held = ZoneCells.EMPTY;
        if ((flags & FLAG_HELD) != 0) {
            int count = buf.remaining() / Long.BYTES;
            if (count < 1 || count > ZoneRenderCells.LIMIT || buf.remaining() % Long.BYTES != 0) return null;
            held = readCells(buf, count);
            if (held == null) return null;
        }
        if (buf.hasRemaining()) return null;
        return new CameraPayload(sampleId, resource, border, epoch, layoutRev, qpc, freq,
            px, py, pz, plx, ply, plz, speed, player, yaw, pitch, roll, fov, near, far, partial, transform, actors, held);
    }

    // The waiter is the sole reader. Compare every address before reusing
    // immutable pages, even when the layout revision did not change.
    private ZoneCells readCells(ByteBuffer input, int count) {
        if (receivedPositions != null && receivedPositions.length == count) {
            int start = input.position();
            int i = 0;
            while (i < count && input.getLong() == receivedPositions[i]) i++;
            if (i == count) return receivedCells;
            input.position(start);
        }
        long[] positions = new long[count];
        var cells = new ZoneCells.Builder();
        for (int i = 0; i < count; i++) {
            positions[i] = input.getLong();
            cells.set(positions[i], true);
        }
        if (cells.size() != count) return null;
        receivedCells = cells.build();
        receivedPositions = positions;
        return receivedCells;
    }

    static void encodeScene(ByteBuffer buf, long generation, FrameNotice notice) {
        buf.clear();
        buf.putInt(TransportHello.FRAME_VERSION).putLong(generation).putLong(notice.cycle).putLong(notice.stamp.cameraSampleId)
            .putLong(notice.stamp.resourceEpoch).putLong(notice.stamp.playerEpoch).putLong(notice.stamp.borderRevision);
        buf.putInt(notice.slot).putInt(notice.layout.width).putInt(notice.layout.height)
            .putInt(notice.layout.left).putInt(notice.layout.top).putInt(notice.layout.right).putInt(notice.layout.bottom)
            .putInt(notice.layout.colorSpace.ordinal());
    }

    static void decodeScene(ByteBuffer buf, int offset, BiConsumer<Long, FrameNotice> sink) {
        buf.limit(offset + SCENE_BYTES).position(offset);
        if (buf.getInt() != TransportHello.FRAME_VERSION) return;
        long generation = buf.getLong(), cycle = buf.getLong(), sampleId = buf.getLong();
        long resource = buf.getLong(), epoch = buf.getLong(), border = buf.getLong();
        int slot = buf.getInt(), w = buf.getInt(), h = buf.getInt();
        int left = buf.getInt(), top = buf.getInt(), right = buf.getInt(), bottom = buf.getInt();
        int csIndex = buf.getInt();
        FrameLayout.ColorSpace[] values = FrameLayout.ColorSpace.values();
        if (csIndex < 0 || csIndex >= values.length) return;
        var layout = new FrameLayout(w, h, left, top, right, bottom, values[csIndex], ZoneGpuFrames.Lane.SCENE.formats());
        var notice = new FrameNotice(new FrameStamp(sampleId, resource, epoch, border), layout, cycle, slot, cycle);
        sink.accept(generation, notice);
    }

    private static void putRect(ByteBuffer buf, ScissorRect r) {
        buf.putInt(r.left).putInt(r.top).putInt(r.right).putInt(r.bottom);
    }

    private static ScissorRect getRect(ByteBuffer buf) {
        return new ScissorRect(buf.getInt(), buf.getInt(), buf.getInt(), buf.getInt());
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        NativeGpuBridge.syncClose(handle);
        waiter.interrupt();
    }
}
