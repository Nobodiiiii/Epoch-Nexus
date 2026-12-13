package com.nobodiiiii.nexus.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;

/** Version 1 envelope: "NXWR", u16 version, u16 kind, u32 body length, then the body, all little-endian. */
public final class WireCodec {
    public static final int VERSION = 1;
    private static final int MAGIC = 0x5257584e, HEADER_BYTES = 12;
    private static final int FRAME = 1, HELLO = 2, STATE = 3, EDGE = 4, CROSSING = 5;
    private static final int FRAME_BYTES = 6 * Long.BYTES + 8 * Integer.BYTES + 2 + FrameLayout.MAX_PLANES;
    private static final int HELLO_BYTES = 2 * Short.BYTES + 2 * Integer.BYTES + 1;
    private static final int STATE_BYTES = 4 * Long.BYTES + 2 * Double.BYTES;
    private static final int EDGE_BYTES = 2 * Long.BYTES + 2;
    private static final int CROSSING_BYTES = 9 * Long.BYTES + Integer.BYTES + 1;

    public static byte[] encode(FrameNotice value) {
        FrameLayout layout = value.layout;
        int pixels = layout.payloadBytes();
        requireFrameBudget(pixels, FrameLayout.MAX_FRAME_BYTES);
        ByteBuffer out = packet(FRAME, FRAME_BYTES);
        out.putLong(value.frameSeq).putLong(value.stamp.cameraSampleId).putLong(value.stamp.resourceEpoch)
            .putLong(value.stamp.playerEpoch).putLong(value.stamp.borderRevision);
        out.putInt(layout.width).putInt(layout.height).putInt(layout.left).putInt(layout.top)
            .putInt(layout.right).putInt(layout.bottom);
        out.put((byte) layout.planeCount()).put((byte) layout.colorSpace.code);
        for (int i = 0; i < FrameLayout.MAX_PLANES; i++)
            out.put((byte) (i < layout.planeCount() ? layout.format(i).code : 0));
        out.putInt(value.slot).putLong(value.cycle).putInt(pixels);
        return out.array();
    }

    public static FrameNotice decodeFrameNotice(byte[] packet, int frameBudget) {
        ByteBuffer in = body(packet, FRAME, FRAME_BYTES, FRAME_BYTES);
        long sequence = in.getLong();
        FrameStamp stamp = new FrameStamp(in.getLong(), in.getLong(), in.getLong(), in.getLong());
        int width = in.getInt(), height = in.getInt(), left = in.getInt(), top = in.getInt();
        int right = in.getInt(), bottom = in.getInt();
        int planes = unsignedByte(in);
        if (planes < 1 || planes > FrameLayout.MAX_PLANES) throw new IllegalArgumentException("Invalid frame plane count");
        FrameLayout.ColorSpace colorSpace = FrameLayout.ColorSpace.read(unsignedByte(in));
        FrameLayout.Format[] formats = new FrameLayout.Format[planes];
        for (int i = 0; i < FrameLayout.MAX_PLANES; i++) {
            int code = unsignedByte(in);
            if (i < planes) formats[i] = FrameLayout.Format.read(code);
            else if (code != 0) throw new IllegalArgumentException("Nonzero unused frame plane");
        }
        FrameLayout layout = new FrameLayout(width, height, left, top, right, bottom, colorSpace, formats);
        int slot = in.getInt();
        long cycle = in.getLong();
        int pixels = in.getInt();
        requireFrameBudget(pixels, frameBudget);
        if (pixels != layout.payloadBytes()) throw new IllegalArgumentException("Frame payload size differs from its crop");
        return new FrameNotice(stamp, layout, sequence, slot, cycle);
    }

    public static byte[] encode(TransportHello value) {
        return packet(HELLO, HELLO_BYTES).putShort((short) value.controlVersion).putShort((short) value.frameVersion)
            .putInt(value.backendMask).putInt(value.frameBudget).put((byte) 0).array();
    }

    public static TransportHello decodeTransportHello(byte[] packet) {
        ByteBuffer in = body(packet, HELLO, HELLO_BYTES, HELLO_BYTES);
        int control = Short.toUnsignedInt(in.getShort()), frame = Short.toUnsignedInt(in.getShort());
        int backends = in.getInt(), budget = in.getInt();
        if (unsignedByte(in) != 0) throw new IllegalArgumentException("Nonzero GPU offer reserved byte");
        return new TransportHello(control, frame, backends, budget);
    }

    public static byte[] encode(InputState value) {
        return packet(STATE, STATE_BYTES).putLong(value.playerEpoch).putLong(value.inputSeq).putLong(value.heldMask)
            .putDouble(value.mouseX).putDouble(value.mouseY).putLong(value.scroll).array();
    }

    public static InputState decodeInputState(byte[] packet) {
        ByteBuffer in = body(packet, STATE, STATE_BYTES, STATE_BYTES);
        return new InputState(in.getLong(), in.getLong(), in.getLong(), in.getDouble(), in.getDouble(), in.getLong());
    }

    public static byte[] encode(InputEdge value) {
        return packet(EDGE, EDGE_BYTES).putLong(value.playerEpoch).putLong(value.inputSeq)
            .put((byte) value.binding).put((byte) value.action.code).array();
    }

    public static InputEdge decodeInputEdge(byte[] packet) {
        ByteBuffer in = body(packet, EDGE, EDGE_BYTES, EDGE_BYTES);
        return new InputEdge(in.getLong(), in.getLong(), unsignedByte(in), InputEdge.Action.read(unsignedByte(in)));
    }

    public static byte[] encode(CrossingMessage value) {
        ByteBuffer out = packet(CROSSING, CROSSING_BYTES + value.payloadLength()).put((byte) value.stage.code);
        putId(out, value.sessionId);
        putId(out, value.crossingId);
        out.putLong(value.playerEpoch).putLong(value.sourceScopeEpoch).putLong(value.targetScopeEpoch)
            .putLong(value.borderRevision).putLong(value.finalInputSeq).putInt(value.payloadLength());
        value.writePayload(out);
        return out.array();
    }

    public static CrossingMessage decodeCrossingMessage(byte[] packet) {
        ByteBuffer in = body(packet, CROSSING, CROSSING_BYTES, CROSSING_BYTES + CrossingMessage.MAX_PAYLOAD_BYTES);
        CrossingMessage.Stage stage = CrossingMessage.Stage.read(unsignedByte(in));
        UUID session = getId(in), crossing = getId(in);
        long player = in.getLong(), sourceScope = in.getLong(), targetScope = in.getLong();
        long border = in.getLong(), lastInput = in.getLong();
        int size = in.getInt();
        if (size != in.remaining()) throw new IllegalArgumentException("Invalid crossing payload length");
        byte[] payload = new byte[size];
        in.get(payload);
        return new CrossingMessage(stage, session, crossing, player, sourceScope, targetScope, border, lastInput, payload);
    }

    private static ByteBuffer packet(int kind, int length) {
        return ByteBuffer.allocate(HEADER_BYTES + length).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC).putShort((short) VERSION).putShort((short) kind).putInt(length);
    }

    private static ByteBuffer body(byte[] packet, int kind, int min, int max) {
        if (packet.length < HEADER_BYTES + min || packet.length > HEADER_BYTES + max)
            throw new IllegalArgumentException("Invalid wire packet size");
        ByteBuffer in = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        if (in.getInt() != MAGIC) throw new IllegalArgumentException("Invalid wire magic");
        if (in.getShort() != VERSION) throw new IllegalArgumentException("Unsupported wire version");
        if (in.getShort() != kind) throw new IllegalArgumentException("Unexpected wire message type");
        if (in.getInt() != in.remaining()) throw new IllegalArgumentException("Invalid wire body length");
        return in;
    }

    private static void requireFrameBudget(int bytes, int budget) {
        if (bytes < 1 || bytes > budget || budget > FrameLayout.MAX_FRAME_BYTES)
            throw new IllegalArgumentException("Frame exceeds the pixel budget");
    }

    private static int unsignedByte(ByteBuffer in) { return Byte.toUnsignedInt(in.get()); }
    private static UUID getId(ByteBuffer in) { return new UUID(in.getLong(), in.getLong()); }
    private static void putId(ByteBuffer out, UUID id) { out.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()); }

    private WireCodec() {}
}
