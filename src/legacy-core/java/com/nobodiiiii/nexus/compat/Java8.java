package com.nobodiiiii.nexus.compat;

import com.google.gson.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.*;

/**
 * Only shipped on the two Java 8 targets. The build links calls by exact JVM descriptor.
 * Keep this independent from game APIs and from the optional libraries of either loader.
 */
public final class Java8 {
    private Java8() {}

    public static <T> List<T> List_of(T[] items) { return List_copyOf(Arrays.asList(items)); }
    public static <T> List<T> List_copyOf(Collection<T> items) {
        ArrayList<T> out = new ArrayList<>(items.size());
        for (T item : items) out.add(Objects.requireNonNull(item));
        return Collections.unmodifiableList(out);
    }
    public static <T> Set<T> Set_of(T[] items) {
        Set<T> out = Set_copyOf(Arrays.asList(items));
        if (out.size() != items.length) throw new IllegalArgumentException("Duplicate set element");
        return out;
    }
    public static <T> Set<T> Set_copyOf(Collection<T> items) {
        Set<T> out = new LinkedHashSet<>();
        for (T item : items) out.add(Objects.requireNonNull(item));
        return Collections.unmodifiableSet(out);
    }
    public static <K,V> Map.Entry<K,V> Map_entry(K key, V value) {
        return new AbstractMap.SimpleImmutableEntry<>(Objects.requireNonNull(key), Objects.requireNonNull(value));
    }
    public static <K,V> Map<K,V> Map_copyOf(Map<K,V> source) {
        Map<K,V> out = new LinkedHashMap<>();
        source.forEach((key, value) -> out.put(Objects.requireNonNull(key), Objects.requireNonNull(value)));
        return Collections.unmodifiableMap(out);
    }
    public static Map<Object,Object> Map_of(Object[] pairs) {
        Map<Object,Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            if (out.put(Objects.requireNonNull(pairs[i]), Objects.requireNonNull(pairs[i + 1])) != null)
                throw new IllegalArgumentException("Duplicate map key");
        }
        return Collections.unmodifiableMap(out);
    }
    public static <K,V> Map<K,V> Map_ofEntries(Map.Entry<K,V>[] items) {
        Map<K,V> out = new LinkedHashMap<>();
        for (Map.Entry<K,V> item : items)
            if (out.put(Objects.requireNonNull(item.getKey()), Objects.requireNonNull(item.getValue())) != null)
                throw new IllegalArgumentException("Duplicate map key");
        return Collections.unmodifiableMap(out);
    }
    public static <T,K,V> Collector<T,?,Map<K,V>> Collectors_toUnmodifiableMap(Function<T,K> k, Function<T,V> v) {
        return Collectors.collectingAndThen(Collectors.toMap(k, v), Java8::Map_copyOf);
    }
    public static <T> List<T> Stream_toList(Stream<T> stream) {
        return Collections.unmodifiableList(stream.collect(Collectors.toList()));
    }
    public static <T> T[] Collection_toArray(Collection<?> items, IntFunction<T[]> constructor) {
        return items.toArray(constructor.apply(0));
    }
    public static <T> T Optional_orElseThrow(Optional<T> value) { return value.get(); }
    public static boolean Optional_isEmpty(Optional<?> value) { return !value.isPresent(); }
    public static int Objects_checkIndex(int index, int size) {
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index + " of " + size);
        return index;
    }
    public static int Arrays_compareUnsigned(byte[] a, byte[] b) {
        if (a == b) return 0;
        if (a == null || b == null) return a == null ? -1 : 1;
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            int cmp = Integer.compare(a[i] & 255, b[i] & 255);
            if (cmp != 0) return cmp;
        }
        return Integer.compare(a.length, b.length);
    }

    public static String String_repeat(String input, int count) {
        if (count < 0) throw new IllegalArgumentException("Negative repeat count");
        return String.join("", Collections.nCopies(count, input));
    }
    public static Path Files_writeString(Path file, CharSequence chars, OpenOption[] options) throws IOException {
        return Files.write(file, chars.toString().getBytes(StandardCharsets.UTF_8), options);
    }
    public static String String_formatted(String format, Object[] values) { return String.format(format, values); }
    public static boolean String_isBlank(String s) { return s.codePoints().allMatch(Character::isWhitespace); }
    public static String String_strip(String s) {
        int start = 0, end = s.length();
        while (start < end && Character.isWhitespace(s.charAt(start))) start++;
        while (start < end && Character.isWhitespace(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }
    public static Path Path_of(String first, String[] parts) { return Paths.get(first, parts); }
    public static String Files_readString(Path path) throws IOException { return Files_readString(path, StandardCharsets.UTF_8); }
    public static String Files_readString(Path path, Charset charset) throws IOException {
        return charset.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString();
    }
    public static void ByteArrayOutputStream_writeBytes(ByteArrayOutputStream out, byte[] bytes) { out.write(bytes, 0, bytes.length); }
    public static byte[] InputStream_readAllBytes(InputStream input) throws IOException {
        return InputStream_readNBytes(input, Integer.MAX_VALUE);
    }
    public static byte[] InputStream_readNBytes(InputStream input, int limit) throws IOException {
        if (limit < 0) throw new IllegalArgumentException("Negative byte limit");
        byte[] buffer = new byte[Math.min(limit, 8192)];
        ByteArrayOutputStream out = null;
        int used = 0;
        while (used < limit) {
            int size = Math.min(limit - used, buffer.length);
            int n = input.read(buffer, 0, size);
            if (n < 0) break;
            if (n == limit) return buffer;
            if (out == null) out = new ByteArrayOutputStream(n);
            out.write(buffer, 0, n);
            used += n;
        }
        return out == null ? new byte[0] : out.toByteArray();
    }

    private static final class Timers {
        static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, action -> {
            Thread thread = new Thread(action, "Nexus request timeouts");
            thread.setDaemon(true);
            return thread;
        });
        static { TIMER.setRemoveOnCancelPolicy(true); }
    }
    public static <T> CompletableFuture<T> CompletableFuture_copy(CompletableFuture<T> original) {
        return original.thenApply(Function.identity());
    }
    public static <T> CompletableFuture<T> CompletableFuture_failedFuture(Throwable failed) {
        CompletableFuture<T> answer = new CompletableFuture<>();
        answer.completeExceptionally(failed);
        return answer;
    }
    public static <T> CompletableFuture<T> CompletableFuture_orTimeout(
            CompletableFuture<T> task, long timeout, TimeUnit unit) {
        if (!task.isDone()) {
            ScheduledFuture<?> timer = Timers.TIMER.schedule(() -> task.completeExceptionally(new TimeoutException()), timeout, unit);
            task.whenComplete((value, failed) -> timer.cancel(false));
        }
        return task;
    }
    public static <T> CompletableFuture<T> CompletableFuture_completeOnTimeout(
            CompletableFuture<T> task, T fallback, long timeout, TimeUnit unit) {
        if (!task.isDone()) {
            ScheduledFuture<?> timer = Timers.TIMER.schedule(() -> task.complete(fallback), timeout, unit);
            task.whenComplete((value, failed) -> timer.cancel(false));
        }
        return task;
    }

    public static JsonElement JsonParser_parseString(String json) { return new JsonParser().parse(json); }
    public static JsonElement JsonElement_deepCopy(JsonElement element) {
        if (element.isJsonObject()) return JsonObject_deepCopy(element.getAsJsonObject());
        if (!element.isJsonArray()) return element;
        return JsonArray_deepCopy(element.getAsJsonArray());
    }
    public static JsonObject JsonObject_deepCopy(JsonObject data) {
        JsonObject result = new JsonObject();
        for (Map.Entry<String,JsonElement> entry : data.entrySet())
            result.add(entry.getKey(), JsonElement_deepCopy(entry.getValue()));
        return result;
    }
    public static JsonArray JsonArray_deepCopy(JsonArray array) {
        JsonArray result = new JsonArray();
        for (JsonElement value : array) result.add(JsonElement_deepCopy(value));
        return result;
    }
    public static Set<String> JsonObject_keySet(JsonObject data) {
        Set<String> keys = new LinkedHashSet<>();
        for (Map.Entry<String,JsonElement> entry : data.entrySet()) keys.add(entry.getKey());
        return keys;
    }
    public static int JsonObject_size(JsonObject data) { return data.entrySet().size(); }
    public static boolean JsonArray_isEmpty(JsonArray array) { return array.size() == 0; }
    public static void JsonArray_add(JsonArray array, Number value) { array.add(value == null ? JsonNull.INSTANCE : new JsonPrimitive(value)); }
    public static void JsonArray_add(JsonArray array, String value) { array.add(value == null ? JsonNull.INSTANCE : new JsonPrimitive(value)); }
    public static void JsonArray_add(JsonArray array, Boolean value) { array.add(value == null ? JsonNull.INSTANCE : new JsonPrimitive(value)); }
    public static boolean JsonArray_contains(JsonArray array, JsonElement value) {
        for (JsonElement candidate : array) if (Objects.equals(candidate, value)) return true;
        return false;
    }

    public static final class Hex {
        private static final Hex INSTANCE = new Hex();
        private static final String DIGITS = "0123456789abcdef";
        public static Hex of() { return INSTANCE; }
        public String formatHex(byte[] bytes) {
            char[] result = new char[2 * bytes.length];
            for (int i = 0; i < bytes.length; i++) {
                result[2 * i] = DIGITS.charAt((bytes[i] >> 4) & 15);
                result[2 * i + 1] = DIGITS.charAt(bytes[i] & 15);
            }
            return new String(result);
        }
        public byte[] parseHex(CharSequence chars) {
            if ((chars.length() & 1) != 0) throw new IllegalArgumentException("Odd hex length");
            byte[] bytes = new byte[chars.length() / 2];
            for (int i = 0; i < chars.length(); i++) {
                char c = chars.charAt(i);
                int digit = Character.digit(c, 16);
                if (c > 127 || digit < 0) throw new IllegalArgumentException("Invalid hex digit");
                bytes[i / 2] = (byte)((bytes[i / 2] << 4) | digit);
            }
            return bytes;
        }
    }

    /** Castagnoli polynomial, matching the journal on Java 17. */
    public static final class Crc32c {
        private static final int[] TABLE = new int[256];
        static {
            for (int i = 0; i < TABLE.length; i++) {
                int crc = i;
                for (int bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0x82f63b78);
                TABLE[i] = crc;
            }
        }
        private int crc = -1;
        public void update(byte[] raw) { for (byte b : raw) crc = (crc >>> 8) ^ TABLE[(crc ^ b) & 255]; }
        public long getValue() { return Integer.toUnsignedLong(~crc); }
    }
}
