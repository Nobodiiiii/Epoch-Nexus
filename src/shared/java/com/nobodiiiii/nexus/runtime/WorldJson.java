package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** Canonical JSON and compression shared by the world journal and local relay. */
final class WorldJson {
    private static final Pattern INTEGER = Pattern.compile("-?(0|[1-9][0-9]*)");
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final Comparator<String> CODE_POINTS = WorldJson::compareCodePoints;

    static JsonElement parse(byte[] bytes) {
        return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
    }

    static JsonObject object(Object... fields) {
        JsonObject result = new JsonObject();
        for (int i = 0; i < fields.length; i += 2) result.add((String) fields[i], value(fields[i + 1]));
        return result;
    }

    static JsonArray array(Object... elements) {
        JsonArray result = new JsonArray(elements.length);
        for (Object element : elements) result.add(value(element));
        return result;
    }

    static JsonElement value(Object data) {
        if (data == null) return JsonNull.INSTANCE;
        if (data instanceof JsonElement json) return json;
        if (data instanceof String text) return new JsonPrimitive(text);
        if (data instanceof Number number) return new JsonPrimitive(number);
        if (data instanceof Boolean flag) return new JsonPrimitive(flag);
        throw new IllegalArgumentException("Unsupported JSON value: " + data.getClass());
    }

    static JsonElement get(JsonObject data, String name) {
        JsonElement field = data.get(name);
        return field == null ? JsonNull.INSTANCE : field;
    }

    static String string(JsonObject data, String key) { return data.get(key).getAsString(); }
    static String string(JsonObject data, String key, String fallback) {
        JsonElement field = get(data, key);
        return field.isJsonNull() ? fallback : field.getAsString();
    }
    static long number(JsonObject data, String key) { return data.get(key).getAsLong(); }
    static long number(JsonObject data, String key, long fallback) {
        JsonElement field = get(data, key);
        return field.isJsonNull() ? fallback : field.getAsLong();
    }
    static int integer(JsonObject data, String key) { return Math.toIntExact(number(data, key)); }
    static boolean jsonString(JsonElement data) { return data.isJsonPrimitive() && data.getAsJsonPrimitive().isString(); }
    static boolean jsonInteger(JsonElement data) {
        if (!jsonNumber(data) || !INTEGER.matcher(data.getAsString()).matches()) return false;
        try { Long.parseLong(data.getAsString()); return true; }
        catch (NumberFormatException outsideLong) { return false; }
    }
    static boolean jsonNumber(JsonElement data) { return data.isJsonPrimitive() && data.getAsJsonPrimitive().isNumber(); }
    static boolean flag(JsonObject data, String key) {
        JsonElement field = get(data, key);
        return field.isJsonPrimitive() && field.getAsJsonPrimitive().isBoolean() && field.getAsBoolean();
    }

    static byte[] encode(JsonElement data) {
        StringBuilder output = new StringBuilder();
        append(output, data);
        return output.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static void append(StringBuilder output, JsonElement data) {
        if (data.isJsonObject()) {
            output.append('{');
            boolean first = true;
            JsonObject object = data.getAsJsonObject();
            for (String key : object.keySet().stream().sorted(CODE_POINTS).toList()) {
                if (!first) output.append(',');
                first = false;
                string(output, key);
                output.append(':');
                append(output, object.get(key));
            }
            output.append('}');
        } else if (data.isJsonArray()) {
            output.append('[');
            boolean first = true;
            for (JsonElement item : data.getAsJsonArray()) {
                if (!first) output.append(',');
                first = false;
                append(output, item);
            }
            output.append(']');
        } else if (jsonString(data)) string(output, data.getAsString());
        else if (jsonNumber(data)) {
            String number = data.getAsString();
            output.append(INTEGER.matcher(number).matches() ? (number.equals("-0") ? "0" : number) : decimal(data.getAsDouble()));
        } else output.append(data);
    }

    private static void string(StringBuilder output, String text) {
        output.append('"');
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '"' -> output.append("\\\"");
                case '\\' -> output.append("\\\\");
                case '\b' -> output.append("\\b");
                case '\f' -> output.append("\\f");
                case '\n' -> output.append("\\n");
                case '\r' -> output.append("\\r");
                case '\t' -> output.append("\\t");
                default -> {
                    if (ch >= 32 && ch < 127) output.append(ch);
                    else output.append("\\u").append(HEX[ch >>> 12]).append(HEX[ch >>> 8 & 15])
                        .append(HEX[ch >>> 4 & 15]).append(HEX[ch & 15]);
                }
            }
        }
        output.append('"');
    }

    private static int compareCodePoints(String left, String right) {
        int a = 0, b = 0;
        while (a < left.length() && b < right.length()) {
            int first = left.codePointAt(a), second = right.codePointAt(b);
            if (first != second) return Integer.compare(first, second);
            a += Character.charCount(first);
            b += Character.charCount(second);
        }
        return Integer.compare(left.length() - a, right.length() - b);
    }

    private static String decimal(double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Non-finite world number");
        if (value == 0) return Double.toString(value);
        // The canonical encoder uses the shortest decimal that rounds back to the same binary64.
        BigDecimal exact = new BigDecimal(value);
        int magnitude = exact.precision() - exact.scale() - 1;
        boolean asymmetric = (Double.doubleToLongBits(value) & 0x000f_ffff_ffff_ffffL) == 0;
        BigDecimal rounded = exact;
        for (int precision = 1; precision <= 17; precision++) {
            rounded = exact.round(new MathContext(precision, RoundingMode.HALF_EVEN)).stripTrailingZeros();
            if (rounded.doubleValue() == value) break;
            // A power of two has a wider rounding interval on the side of its larger neighbour.
            // Check the other decimal of the same precision in that interval as well.
            if (!asymmetric) continue;
            BigDecimal step = BigDecimal.ONE.scaleByPowerOfTen(magnitude - precision + 1);
            BigDecimal alternate = rounded.compareTo(exact) < 0 ? rounded.add(step) : rounded.subtract(step);
            if (alternate.doubleValue() == value) {
                rounded = alternate.stripTrailingZeros();
                break;
            }
        }
        int exponent = rounded.precision() - rounded.scale() - 1;
        if (exponent >= -4 && exponent < 16)
            return rounded.scale() > 0 ? rounded.toPlainString() : rounded.toPlainString() + ".0";
        int digits = Math.abs(exponent);
        return rounded.movePointLeft(exponent).toPlainString() + "e" + (exponent < 0 ? "-" : "+")
            + (digits < 10 ? "0" : "") + digits;
    }

    static byte[] compress(byte[] data) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(1);
        try (DeflaterOutputStream stream = new DeflaterOutputStream(bytes, deflater)) {
            stream.write(data);
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
        finally { deflater.end(); }
        return bytes.toByteArray();
    }

    static byte[] decompress(byte[] data) {
        try (InflaterInputStream stream = new InflaterInputStream(new ByteArrayInputStream(data))) {
            return stream.readAllBytes();
        } catch (IOException failure) { throw new UncheckedIOException("Invalid compressed world record", failure); }
    }

    static JsonElement compressed(byte[] data) { return parse(decompress(data)); }

    static boolean sameCompressed(byte[] left, byte[] right) {
        return Arrays.equals(left, right) || left != null && right != null && Arrays.equals(decompress(left), decompress(right));
    }

    static byte[] sha256(byte[] data) {
        try { return MessageDigest.getInstance("SHA-256").digest(data); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private WorldJson() {}
}
