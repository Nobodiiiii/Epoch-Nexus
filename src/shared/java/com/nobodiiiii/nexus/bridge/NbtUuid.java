package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.UUID;

/** UUID encodings used by vanilla persistent NBT. */
public final class NbtUuid {
    private NbtUuid() {}

    public static UUID read(SnbtFields fields, String key) throws IOException {
        String raw = fields.raw(key);
        if (raw == null) throw new IOException("Missing UUID " + key);
        try {
            if (raw.startsWith("[I;") && raw.endsWith("]")) {
                String[] parts = raw.substring(3, raw.length() - 1).split(",", -1);
                if (parts.length != 4) throw new IOException("Invalid UUID array " + key);
                return new UUID(pair(parts[0], parts[1]), pair(parts[2], parts[3]));
            }
            if (!raw.startsWith("\"") && !raw.startsWith("'")) throw new IOException("Invalid UUID tag " + key);
            String value = fields.get(key);
            UUID uuid = UUID.fromString(value);
            if (!uuid.toString().equalsIgnoreCase(value)) throw new IOException("Invalid UUID string " + key);
            return uuid;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid UUID " + key, invalid);
        }
    }

    private static long pair(String high, String low) {
        return ((long) Integer.parseInt(high.trim()) << 32) | (Integer.parseInt(low.trim()) & 0xffffffffL);
    }

    public static UUID readPair(SnbtFields fields, String most, String least) throws IOException {
        return new UUID(readLong(fields.raw(most)), readLong(fields.raw(least)));
    }

    private static long readLong(String raw) throws IOException {
        if (raw == null || !raw.matches("[-+]?[0-9]+[lL]")) throw new IOException("Invalid UUID long");
        try {
            return Long.parseLong(raw.substring(0, raw.length() - 1));
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid UUID long", invalid);
        }
    }

    public static String intArray(UUID uuid) {
        long high = uuid.getMostSignificantBits(), low = uuid.getLeastSignificantBits();
        return "[I;" + (int) (high >> 32) + "," + (int) high + "," + (int) (low >> 32) + "," + (int) low + "]";
    }
}
