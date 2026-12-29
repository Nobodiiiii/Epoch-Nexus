package com.nobodiiiii.nexus;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;

/** Read the exact byte range appended to a native chunk builder, including after a grow. */
final class ZoneModelBuffer {
    private final Field data, cursor, format;

    ZoneModelBuffer(Class<?> builder, String bytes, String offset, String layout) {
        data = field(builder, bytes, "buffer");
        cursor = field(builder, offset, "nextElementByte");
        format = field(builder, layout, "format");
    }

    private static Field field(Class<?> owner, String srg, String mapped) {
        for (String name : new String[]{srg, mapped}) {
            try {
                Field field = owner.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException | RuntimeException ignored) {}
        }
        return null;
    }

    int start(Object builder, Object expected) {
        if (data == null || cursor == null || format == null || !data.getDeclaringClass().isInstance(builder)) return -1;
        try {
            return format.get(builder) == expected ? cursor.getInt(builder) : -1;
        } catch (IllegalAccessException | IllegalArgumentException ignored) { return -1; }
    }

    void finish(ZoneModelGeometry layout, int x, int y, int z, Object state, int layer,
                Object builder, Object expected, int stride, int from) {
        if (from < 0) return;
        int to = start(builder, expected);
        if (to < from) return;
        try {
            if (data.get(builder) instanceof ByteBuffer bytes)
                layout.emitted(x,y,z,state,layer,bytes,from,to,stride);
        } catch (IllegalAccessException ignored) {}
    }
}
