package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.protocol.CrossingMessage;
import com.nobodiiiii.nexus.protocol.FrameLayout;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.protocol.FrameLayout.Format;
import com.nobodiiiii.nexus.protocol.FrameNotice;
import com.nobodiiiii.nexus.protocol.FrameStamp;
import com.nobodiiiii.nexus.protocol.InputEdge;
import com.nobodiiiii.nexus.protocol.InputState;
import com.nobodiiiii.nexus.protocol.TransportHello;
import com.nobodiiiii.nexus.protocol.TransportHello.Backend;
import com.nobodiiiii.nexus.protocol.WireCodec;
import com.nobodiiiii.nexus.zone.ZoneTelemetry.Clock;
import com.nobodiiiii.nexus.zone.ZoneTelemetry.ClockKind;
import com.nobodiiiii.nexus.zone.ZoneTelemetry.Event;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

public final class ZoneWireCodecTest {
    private static final int BUDGET = FrameLayout.MAX_FRAME_BYTES;
    private static final FrameStamp GOLDEN_STAMP = new FrameStamp(
        0x1112131415161718L, 0x2122232425262728L, 0x3132333435363738L, 0x4142434445464748L);
    private static final long GOLDEN_SEQUENCE = 0x0102030405060708L;

    public static void main(String[] args) {
        frame();
        control();
        sceneSlot();
        clockDomains();
        System.out.println("PASS zone wire golden bytes, atomic 4K scene metadata, GPU offers and timeline clocks");
    }

    private static void frame() {
        var layout = new FrameLayout(256, 128, 1, 2, 5, 4, ColorSpace.SRGB, Format.R32F, Format.RGBA8);
        var notice = new FrameNotice(GOLDEN_STAMP, layout, GOLDEN_SEQUENCE, 2, 0x5152535455565758L);
        byte[] golden = hex("""
            4e585752 0100 0100 56000000
            0807060504030201 1817161514131211 2827262524232221 3837363534333231 4847464544434241
            00010000 80000000 01000000 02000000 05000000 04000000
            02 02 02 01 00 00 02000000 5857565554535251 40000000
            """);
        check(Arrays.equals(golden, WireCodec.encode(notice)), "little-endian frame golden bytes");
        var decoded = WireCodec.decodeFrameNotice(golden, 64);
        check(Arrays.equals(golden, WireCodec.encode(decoded)) && decoded.layout.payloadBytes() == 64
            && decoded.layout.format(0) == Format.R32F && decoded.layout.format(1) == Format.RGBA8
            && decoded.layout.colorSpace == ColorSpace.SRGB && decoded.slot == 2 && decoded.cycle == notice.cycle,
            "frame codec round trip");
        check(decoded.isCurrent(GOLDEN_STAMP, GOLDEN_SEQUENCE - 1)
            && !decoded.isCurrent(GOLDEN_STAMP, GOLDEN_SEQUENCE), "duplicate frame notice");
        check(!decoded.isCurrent(new FrameStamp(GOLDEN_STAMP.cameraSampleId, GOLDEN_STAMP.resourceEpoch,
            GOLDEN_STAMP.playerEpoch + 1, GOLDEN_STAMP.borderRevision), 0), "wrong frame epoch");

        for (int length = 0; length < golden.length; length++) {
            byte[] truncated = Arrays.copyOf(golden, length);
            invalid(() -> WireCodec.decodeFrameNotice(truncated, BUDGET));
        }
        invalid(() -> WireCodec.decodeFrameNotice(Arrays.copyOf(golden, golden.length + 1), BUDGET));
        invalid(() -> WireCodec.decodeFrameNotice(golden, 63));
        invalid(() -> WireCodec.decodeFrameNotice(withByte(golden, 4, 2), BUDGET));
        invalid(() -> WireCodec.decodeFrameNotice(withByte(golden, 6, 2), BUDGET));
        invalid(() -> WireCodec.decodeFrameNotice(withByte(golden, 8, 0xff), BUDGET));
        invalid(() -> WireCodec.decodeFrameNotice(withByte(golden, 79, 99), BUDGET));
        invalid(() -> WireCodec.decodeFrameNotice(withByte(golden, 80, 1), BUDGET));
        invalid(() -> WireCodec.decodeFrameNotice(withInt(golden, golden.length - 4, 63), BUDGET));
        invalid(() -> WireCodec.encode(new FrameNotice(GOLDEN_STAMP,
            new FrameLayout(8192, 8192, 0, 0, 8192, 8192, ColorSpace.LINEAR, Format.RGBA8), 1, FrameNotice.INLINE, 0)));
    }

    private static void control() {
        var hello = new TransportHello(WireCodec.VERSION, TransportHello.FRAME_VERSION,
            Backend.EXT.mask | Backend.WGL.mask, BUDGET);
        byte[] bytes = WireCodec.encode(hello);
        check(Arrays.equals(bytes, hex("4e585752 0100 0200 0d000000 0100 0500 03000000 00008008 00")),
            "transport hello golden bytes");
        var peer = WireCodec.decodeTransportHello(bytes);
        check(Arrays.equals(bytes, WireCodec.encode(peer)) && peer.frameBudget == BUDGET
            && peer.backendMask == 3 && peer.frameVersion == TransportHello.FRAME_VERSION && peer.controlVersion == WireCodec.VERSION,
            "separate GPU frame and control versions");
        invalid(() -> WireCodec.decodeTransportHello(withByte(bytes, bytes.length - 1, 1)));

        var state = new InputState(9, 123, Long.MIN_VALUE | 9, 13.25, -0.75, -4);
        byte[] held = WireCodec.encode(state);
        var decoded = WireCodec.decodeInputState(held);
        check(Arrays.equals(held, WireCodec.encode(decoded)) && decoded.heldMask == state.heldMask
            && decoded.mouseX == 13.25 && decoded.mouseY == -0.75 && decoded.scroll == -4, "held input state round trip");
        byte[] nonfinite = held.clone();
        ByteBuffer.wrap(nonfinite).order(ByteOrder.LITTLE_ENDIAN).putDouble(12 + 3 * Long.BYTES, Double.NaN);
        invalid(() -> WireCodec.decodeInputState(nonfinite));
        byte[] edge = WireCodec.encode(new InputEdge(9, 124, 63, InputEdge.Action.RELEASE));
        var release = WireCodec.decodeInputEdge(edge);
        check(Arrays.equals(edge, WireCodec.encode(release)) && release.binding == 63
            && release.inputSeq == 124 && release.action == InputEdge.Action.RELEASE, "ordered input edge round trip");
        invalid(() -> WireCodec.decodeInputEdge(withByte(edge, edge.length - 1, 17)));

        var session = new UUID(0x1122334455667788L, 0x0102030405060708L);
        var crossing = new UUID(0x0123456789abcdefL, 0xfedcba0987654321L);
        byte[] payload = {4, 5, 6};
        var sealed = new CrossingMessage(CrossingMessage.Stage.SOURCE_SEALED, session, crossing, 9, 3, 4, 2, 124, payload);
        payload[0] = 7;
        byte[] sealedBytes = WireCodec.encode(sealed);
        var read = WireCodec.decodeCrossingMessage(sealedBytes);
        read.payload()[1] = 9;
        check(Arrays.equals(sealedBytes, WireCodec.encode(read)) && read.sessionId.equals(session)
            && read.crossingId.equals(crossing) && read.sourceScopeEpoch == 3 && read.targetScopeEpoch == 4
            && read.finalInputSeq == 124 && Arrays.equals(read.payload(), new byte[]{4, 5, 6}), "crossing message round trip");
        invalid(() -> WireCodec.decodeCrossingMessage(Arrays.copyOf(sealedBytes, sealedBytes.length - 1)));
        int payloadLengthOffset = sealedBytes.length - payload.length - Integer.BYTES;
        invalid(() -> WireCodec.decodeCrossingMessage(withInt(sealedBytes, payloadLengthOffset, Integer.MAX_VALUE)));
        invalid(() -> WireCodec.decodeCrossingMessage(withInt(sealedBytes, payloadLengthOffset, -1)));
        invalid(() -> WireCodec.decodeCrossingMessage(Arrays.copyOf(sealedBytes, sealedBytes.length + CrossingMessage.MAX_PAYLOAD_BYTES)));
        invalid(() -> new CrossingMessage(CrossingMessage.Stage.PREPARE, session, crossing, 9, 3, 4, 2, 0,
            new byte[CrossingMessage.MAX_PAYLOAD_BYTES + 1]));
    }

    private static void sceneSlot() {
        var layout = new FrameLayout(3840, 2001, 31, 11, 3839, 2000, ColorSpace.LINEAR_FRAGMENTS,
            Format.RGBA8, Format.R32F, Format.RGBA8, Format.RGBA8);
        var frame = WireCodec.decodeFrameNotice(WireCodec.encode(new FrameNotice(GOLDEN_STAMP, layout, 41, 1, 41)), BUDGET);
        var stamp = new ZoneFrameWire.Stamp(frame);
        var area = new ZoneFrameWire.Area(frame.layout);
        check(stamp.width() == 3840 && stamp.height() == 2001 && stamp.cameraSampleId() == GOLDEN_STAMP.cameraSampleId
            && frame.slot == 1 && frame.cycle == 41 && area.equals(new ZoneFrameWire.Area(31, 11, 3839, 2000))
            && frame.layout.format(0) == Format.RGBA8 && frame.layout.format(1) == Format.R32F
            && frame.layout.format(2) == Format.RGBA8 && frame.layout.format(3) == Format.RGBA8
            && frame.layout.colorSpace == ColorSpace.LINEAR_FRAGMENTS
            && frame.layout.planeCount() == 4 && area.bytes(4) == layout.payloadBytes(),
            "the four planes share one slot, one crop and one generation");
    }

    private static void clockDomains() {
        var domain = new UUID(1, 2);
        var start = new Clock(ClockKind.JVM_NANO_TIME, domain, -1_000_000, 1_000_000_000);
        var receipt = new Clock(ClockKind.COORDINATOR_RECEIPT, domain, 2_000_000, 1_000_000_000);
        check(ZoneTelemetry.elapsedMillis(start, receipt) == 3, "coordinator receipt uses a common local clock");
        invalid(() -> ZoneTelemetry.elapsedMillis(receipt, start));
        invalid(() -> ZoneTelemetry.elapsedMillis(start,
            new Clock(ClockKind.JVM_NANO_TIME, new UUID(2, 1), 2_000_000, 1_000_000_000)));
        invalid(() -> ZoneTelemetry.elapsedMillis(start,
            new Clock(ClockKind.WINDOWS_QPC, domain, 2_000_000, 1_000_000_000)));
        var firstQpc = new Clock(ClockKind.WINDOWS_QPC, domain, 200, 10_000);
        var lastQpc = new Clock(ClockKind.WINDOWS_QPC, domain, 400, 10_000);
        check(ZoneTelemetry.elapsedMillis(firstQpc, lastQpc) == 20, "QPC frequency conversion");
        var durations = new ZoneTelemetry.Durations();
        for (int i=1; i<200; i++) durations.add(i*1000L);
        check(durations.add(200_000).equals("us n=128 p50=136 p95=194 p99=199"), "bounded interaction timings");
        var timeline = new ZoneTelemetry.Timeline("session", "main");
        timeline.recordFrame(Event.CAMERA_RECEIVED, receipt, 9, 2, 10, -1, "camera", null, null);
        var sample = timeline.snapshot().get(0);
        check(sample.sessionId().equals("session") && sample.instanceId().equals("main") && sample.playerEpoch() == 9
            && sample.cameraSampleId() == 10 && sample.clockKind() == ClockKind.COORDINATOR_RECEIPT
            && sample.qpc() == 2_000_000 && sample.qpcFrequency() == 1_000_000_000, "timeline correlation and clock fields");
        for (int frame = 1; frame <= 300; frame++)
            timeline.recordFrame(Event.FRAME_PUBLISHED, receipt, 9, 2, 10, frame, "main-depth", Backend.EXT, null);
        var recent = timeline.snapshot();
        check(recent.size() == 256 && recent.get(0).frameSeq() == 45 && recent.get(255).frameSeq() == 300,
            "timeline retains a bounded history");
    }

    private static byte[] hex(String value) { return HexFormat.of().parseHex(value.replaceAll("\\s+", "")); }

    private static byte[] withByte(byte[] bytes, int offset, int value) {
        byte[] changed = bytes.clone();
        changed[offset] = (byte) value;
        return changed;
    }

    private static byte[] withInt(byte[] bytes, int offset, int value) {
        byte[] changed = bytes.clone();
        ByteBuffer.wrap(changed).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value);
        return changed;
    }

    private static void invalid(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Expected invalid wire data or clock interval");
        } catch (IllegalArgumentException expected) {}
    }

    private static void check(boolean result, String reason) {
        if (!result) throw new AssertionError(reason);
    }
}
