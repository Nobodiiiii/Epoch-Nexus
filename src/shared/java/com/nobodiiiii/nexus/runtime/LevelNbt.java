package com.nobodiiiii.nexus.runtime;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Bounded level.dat editor that preserves the raw names and payloads of untouched tags. */
public final class LevelNbt {
    private static final int MAX_BYTES = 64 * 1024 * 1024;

    private LevelNbt() {}

    public static final class Tag {
        private final int kind;
        private final byte[] payload;
        private final byte[] raw;

        private Tag(int kind, byte[] payload, byte[] raw) {
            this.kind = kind;
            this.payload = payload;
            this.raw = raw;
        }

        public int kind() { return kind; }
        public byte[] payload() { return payload.clone(); }
    }

    public static final class Compound {
        private final Map<String, Tag> fields = new LinkedHashMap<>();

        public Compound() {}

        public Compound(byte[] payload) {
            if (end(payload, 0, 10, 0) != payload.length)
                throw new IllegalArgumentException("Trailing NBT data");
            for (int offset = 0; payload[offset] != 0;) {
                int start = offset;
                int kind = payload[offset++] & 255;
                int nameEnd = stringEnd(payload, offset);
                String key = new String(payload, offset + 2, nameEnd - offset - 2, StandardCharsets.ISO_8859_1);
                offset = end(payload, nameEnd, kind, 0);
                Tag previous = fields.put(key, new Tag(kind, Arrays.copyOfRange(payload, nameEnd, offset),
                        Arrays.copyOfRange(payload, start, offset)));
                if (previous != null) throw new IllegalArgumentException("Duplicate NBT field");
            }
        }

        public Tag field(String name) { return fields.get(key(name)); }

        public byte[] get(String name, int kind) {
            Tag tag = field(name);
            if (tag == null || tag.kind != kind)
                throw new IllegalArgumentException("Missing or invalid NBT field: " + name);
            return tag.payload();
        }

        public Compound compound(String name) { return new Compound(get(name, 10)); }

        public Compound set(String name, int kind, byte[] payload) {
            if (end(payload, 0, kind, 0) != payload.length)
                throw new IllegalArgumentException("Invalid replacement NBT");
            byte[] encodedName = string(name);
            byte[] raw = ByteBuffer.allocate(1 + encodedName.length + payload.length)
                    .put((byte) kind).put(encodedName).put(payload).array();
            fields.put(new String(encodedName, 2, encodedName.length - 2, StandardCharsets.ISO_8859_1),
                    new Tag(kind, payload.clone(), raw));
            return this;
        }

        public Compound setByte(String name, int value) { return set(name, 1, new byte[]{(byte) value}); }
        public Compound setShort(String name, int value) { return set(name, 2, ByteBuffer.allocate(2).putShort((short) value).array()); }
        public Compound setInt(String name, int value) { return set(name, 3, ByteBuffer.allocate(4).putInt(value).array()); }
        public Compound setLong(String name, long value) { return set(name, 4, ByteBuffer.allocate(8).putLong(value).array()); }
        public Compound setFloat(String name, float value) { return set(name, 5, ByteBuffer.allocate(4).putFloat(value).array()); }
        public Compound setDouble(String name, double value) { return set(name, 6, ByteBuffer.allocate(8).putDouble(value).array()); }
        public Compound setString(String name, String value) { return set(name, 8, string(value)); }
        public Compound setCompound(String name, Compound value) { return set(name, 10, value.encode()); }

        public byte[] encode() {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            fields.values().forEach(tag -> bytes.writeBytes(tag.raw));
            bytes.write(0);
            return bytes.toByteArray();
        }

        private static String key(String name) {
            byte[] encoded = string(name);
            return new String(encoded, 2, encoded.length - 2, StandardCharsets.ISO_8859_1);
        }
    }

    public static final class Document {
        private final byte[] header;
        private final Compound root;

        public Document(Compound root) { this(new byte[]{10, 0, 0}, root); }

        private Document(byte[] header, Compound root) {
            this.header = header;
            this.root = root;
        }

        public Compound root() { return root; }

        public void write(Path path) throws IOException {
            try (OutputStream file = Files.newOutputStream(path);
                 GZIPOutputStream out = new GZIPOutputStream(file)) {
                out.write(header);
                out.write(root.encode());
            }
        }
    }

    public static Document read(Path path) throws IOException {
        try (GZIPInputStream stream = new GZIPInputStream(Files.newInputStream(path))) {
            byte[] raw = stream.readNBytes(MAX_BYTES + 1);
            if (raw.length > MAX_BYTES || raw.length == 0 || raw[0] != 10)
                throw new IllegalArgumentException("Invalid or oversized level.dat");
            int headerEnd = stringEnd(raw, 1);
            return new Document(Arrays.copyOf(raw, headerEnd), new Compound(Arrays.copyOfRange(raw, headerEnd, raw.length)));
        }
    }

    public static long seed(Path path) throws IOException { return seed(read(path).root()); }

    static long seed(Compound root) {
        Compound data = root.compound("Data");
        byte[] seed = data.field("WorldGenSettings") == null ? data.get("RandomSeed", 4)
                : data.compound("WorldGenSettings").get("seed", 4);
        return ByteBuffer.wrap(seed).getLong();
    }

    private static byte[] string(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            new DataOutputStream(bytes).writeUTF(value);
        } catch (IOException oversized) {
            throw new IllegalArgumentException("Invalid NBT string length", oversized);
        }
        return bytes.toByteArray();
    }

    private static int take(byte[] bytes, int start, long count) {
        if (count < 0 || start < 0 || count > bytes.length - start)
            throw new IllegalArgumentException("Truncated or invalid NBT payload");
        return start + (int) count;
    }

    private static int stringEnd(byte[] data, int offset) {
        int start = take(data, offset, 2);
        int length = ((data[offset] & 255) << 8) | (data[offset + 1] & 255);
        return take(data, start, length);
    }

    private static int integer(byte[] data, int offset) {
        take(data, offset, 4);
        return ((data[offset] & 255) << 24) | ((data[offset + 1] & 255) << 16)
                | ((data[offset + 2] & 255) << 8) | (data[offset + 3] & 255);
    }

    private static int end(byte[] data, int offset, int kind, int depth) {
        if (depth > 64) throw new IllegalArgumentException("NBT nesting is too deep");
        return switch (kind) {
            case 1 -> take(data, offset, 1);
            case 2 -> take(data, offset, 2);
            case 3, 5 -> take(data, offset, 4);
            case 4, 6 -> take(data, offset, 8);
            case 7, 11, 12 -> {
                int width = switch (kind) { case 7 -> 1; case 11 -> 4; default -> 8; };
                yield take(data, offset + 4, (long) integer(data, offset) * width);
            }
            case 8 -> stringEnd(data, offset);
            case 9 -> {
                int child = data[take(data, offset, 1) - 1] & 255;
                int count = integer(data, offset + 1);
                offset += 5;
                if (count < 0 || count > data.length - offset || count > 0 && (child < 1 || child > 12))
                    throw new IllegalArgumentException("Invalid NBT list");
                for (int index = 0; index < count; index++) offset = end(data, offset, child, depth + 1);
                yield offset;
            }
            case 10 -> {
                int child;
                while ((child = data[take(data, offset++, 1) - 1] & 255) != 0)
                    offset = end(data, stringEnd(data, offset), child, depth + 1);
                yield offset;
            }
            default -> throw new IllegalArgumentException("Unknown NBT tag: " + kind);
        };
    }
}
