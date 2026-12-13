package com.nobodiiiii.nexus.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Splits opaque SNBT so every native NBT string can be written with DataOutput.writeUTF. */
public final class NbtStringParts {
    public static final String ORIGINAL_NBT = "OriginalNbt";
    public static final String ORIGINAL_NBT_PARTS = "OriginalNbtParts";
    private static final int MAX_UTF_BYTES = 65535;

    private NbtStringParts() {}

    public static List<String> split(String value) {
        if (value.length() <= MAX_UTF_BYTES / 3) return Collections.singletonList(value);

        List<String> parts = null;
        int start = 0;
        int bytes = 0;
        for (int index = 0; index < value.length();) {
            char unit = value.charAt(index);
            int units = 1;
            int size = unit >= 1 && unit <= 0x7f ? 1 : unit <= 0x7ff ? 2 : 3;
            // Keep valid surrogate pairs together when chunks also travel through JSON.
            if (Character.isHighSurrogate(unit) && index + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(index + 1))) {
                units = 2;
                size = 6;
            }
            if (bytes + size > MAX_UTF_BYTES) {
                if (parts == null) parts = new ArrayList<>();
                parts.add(value.substring(start, index));
                start = index;
                bytes = 0;
            }
            bytes += size;
            index += units;
        }
        if (parts == null) return Collections.singletonList(value);
        parts.add(value.substring(start));
        return parts;
    }

    public static String join(List<String> parts) {
        StringBuilder value = new StringBuilder();
        for (String part : parts) value.append(part);
        return value.toString();
    }
}
