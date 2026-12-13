package com.nobodiiiii.nexus.box;

import com.google.gson.JsonElement;

import java.util.UUID;

final class BoxJson {
    private BoxJson() {}

    static String string(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("方块盒数据需要字符串");
        return value.getAsString();
    }

    static UUID uuid(JsonElement value) {
        String text = string(value);
        UUID id = UUID.fromString(text);
        if (!id.toString().equals(text)) throw new IllegalArgumentException("无效方块盒 UUID");
        return id;
    }

    static long number(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("方块盒数据需要整数");
        try {
            return value.getAsBigDecimal().longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("方块盒整数超出范围", invalid);
        }
    }

    static int integer(JsonElement value) {
        long number = number(value);
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) throw new IllegalArgumentException("方块盒整数超出范围");
        return (int) number;
    }
}
