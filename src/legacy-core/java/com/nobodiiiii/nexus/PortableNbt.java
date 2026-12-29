package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.SnbtFields;

import java.io.*;
import java.util.*;
import java.util.zip.*;

/**
 * Legacy 1.7 list text embeds element indices and its compounds may contain unquoted strings.
 * Use NBT's binary types at both native edges and the existing canonical SNBT on the relay.
 */
final class PortableNbt {
    private static final int MAX = 16 * 1024 * 1024;
    private PortableNbt() {}

    static SnbtFields decode(byte[] compressed) throws IOException {
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] raw = stream.readNBytes(MAX + 1);
            if (raw.length > MAX) throw new IOException("Portable NBT exceeds limit");
            var input = new DataInputStream(new ByteArrayInputStream(raw));
            if (input.readUnsignedByte() != 10) throw new IOException("Expected compound");
            input.readUTF();
            var fields = readCompound(input, 0);
            if (input.available() != 0) throw new IOException("Trailing portable NBT");
            return fields;
        }
    }

    private static SnbtFields readCompound(DataInputStream in, int depth) throws IOException {
        var fields = new SnbtFields();
        for (int tag; (tag = in.readUnsignedByte()) != 0;) {
            String name = in.readUTF();
            fields.raw(name, read(in, tag, depth + 1));
        }
        return fields;
    }

    private static String read(DataInputStream in, int tag, int depth) throws IOException {
        if (depth > 64) throw new IOException("NBT too deep");
        return switch (tag) {
            case 1 -> in.readByte() + "b";
            case 2 -> in.readShort() + "s";
            case 3 -> Integer.toString(in.readInt());
            case 4 -> in.readLong() + "L";
            case 5 -> in.readFloat() + "f";
            case 6 -> in.readDouble() + "d";
            case 8 -> SnbtFields.quote(in.readUTF());
            case 7, 9, 11, 12 -> {
                int kind = tag == 9 ? in.readUnsignedByte() : tag == 7 ? 1 : tag == 12 ? 4 : 3;
                int count = in.readInt();
                if (count < 0 || count > in.available()) throw new IOException("Invalid list length");
                var out = new StringBuilder(tag == 7 ? "[B;" : tag == 11 ? "[I;" : tag == 12 ? "[L;" : "[");
                for (int i = 0; i < count; i++) {
                    if (i != 0) out.append(',');
                    out.append(read(in, kind, depth + 1));
                }
                yield out.append(']').toString();
            }
            case 10 -> readCompound(in, depth).toString();
            default -> throw new IOException("Unsupported native NBT type " + tag);
        };
    }

    static byte[] encode(SnbtFields fields) throws IOException {
        var encoded = new ByteArrayOutputStream();
        try (var stream = new DataOutputStream(new GZIPOutputStream(encoded))) {
            stream.writeByte(10);
            stream.writeUTF("");
            writeCompound(stream, fields, 0);
        } catch (NumberFormatException malformed) { throw new IOException("Invalid NBT number", malformed); }
        return encoded.toByteArray();
    }

    private static void writeCompound(DataOutputStream out, SnbtFields fields, int depth) throws IOException {
        for (String name : fields.keys()) {
            String raw = fields.raw(name);
            int tag = type(raw);
            out.writeByte(tag);
            out.writeUTF(name);
            write(out, tag, raw, depth + 1);
        }
        out.writeByte(0);
    }

    private static int type(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) throw new IOException("Missing NBT value");
        if (raw.startsWith("{")) return 10;
        if (raw.startsWith("[L;")) return 12;
        if (raw.startsWith("[I;")) return 11;
        if (raw.startsWith("[B;")) return 7;
        if (raw.startsWith("[")) return 9;
        if (raw.startsWith("\"") || raw.startsWith("'")) return 8;
        if ("true".equals(raw) || "false".equals(raw)) return 1;
        if (!raw.matches("[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?[bBsSlLfFdD]?")) return 8;
        return switch (Character.toLowerCase(raw.charAt(raw.length() - 1))) {
            case 'b' -> 1;
            case 's' -> 2;
            case 'l' -> 4;
            case 'f' -> 5;
            case 'd' -> 6;
            default -> raw.indexOf('.') >= 0 || raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0 ? 6 : 3;
        };
    }

    private static void write(DataOutputStream out, int tag, String text, int depth) throws IOException {
        if (depth > 64) throw new IOException("NBT too deep");
        String number = tag <= 6 && Character.isLetter(text.charAt(text.length() - 1))
            ? text.substring(0, text.length() - 1) : text;
        switch (tag) {
            case 1 -> out.writeByte("true".equals(text) ? 1 : "false".equals(text) ? 0 : Byte.parseByte(number));
            case 2 -> out.writeShort(Short.parseShort(number));
            case 3 -> out.writeInt(Integer.parseInt(number));
            case 4 -> out.writeLong(Long.parseLong(number));
            case 5 -> out.writeFloat(Float.parseFloat(number));
            case 6 -> out.writeDouble(Double.parseDouble(number));
            case 8 -> {
                var field = new SnbtFields();
                field.raw("string", text);
                out.writeUTF(field.get("string"));
            }
            case 7, 9, 11, 12 -> {
                var parts = SnbtFields.list(tag == 9 ? text : "[" + text.substring(3));
                int kind = tag == 7 ? 1 : tag == 11 ? 3 : tag == 12 ? 4 : parts.isEmpty() ? 0 : type(parts.get(0));
                if (tag == 9) out.writeByte(kind);
                out.writeInt(parts.size());
                for (String part : parts) {
                    if (kind != type(part)) throw new IOException("Mixed NBT list");
                    write(out, kind, part, depth + 1);
                }
            }
            case 10 -> writeCompound(out, SnbtFields.parse(text), depth);
            default -> throw new IOException("Unsupported NBT type");
        }
    }
}
