package com.nobodiiiii.nexus.runtime;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class AtomicFiles {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    private AtomicFiles() { }

    public static JsonElement readJson(Path path) throws IOException {
        String content = Files.readString(path, StandardCharsets.UTF_8);
        try {
            return JsonParser.parseString(content.startsWith("\ufeff") ? content.substring(1) : content);
        } catch (JsonParseException error) {
            throw new IOException("Invalid JSON: " + path, error);
        }
    }

    public static JsonObject readObject(Path path) throws IOException {
        JsonElement value = readJson(path);
        if (!value.isJsonObject()) throw new IOException("Expected a JSON object: " + path);
        return value.getAsJsonObject();
    }

    public static void atomicJson(Path path, JsonElement value) throws IOException {
        atomicBytes(path, JSON.toJson(value).getBytes(StandardCharsets.UTF_8));
    }

    public static void atomicBytes(Path path, byte[] data) throws IOException {
        path = path.toAbsolutePath();
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), path.getFileName() + ".", ".tmp");
        try {
            try (var file = java.nio.channels.FileChannel.open(temp, java.nio.file.StandardOpenOption.WRITE)) {
                var bytes = java.nio.ByteBuffer.wrap(data);
                while (bytes.hasRemaining()) file.write(bytes);
                file.force(true);
            }
            for (int attempt = 0; ; attempt++) {
                try {
                    try {
                        Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
                    }
                    return;
                } catch (AccessDeniedException busy) {
                    if (attempt == 29) throw busy;
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("Interrupted while writing " + path);
                    }
                }
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @FunctionalInterface
    interface FileChange { void run() throws IOException; }

    static void retryFileChange(FileChange change) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                change.run();
                return;
            } catch (AccessDeniedException | DirectoryNotEmptyException pending) {
                // Windows may keep a deleted child pending until a shared handle closes.
                if (attempt == 40) throw pending;
                try { Thread.sleep(10); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    InterruptedIOException failure = new InterruptedIOException("Interrupted while changing runtime files");
                    failure.initCause(pending);
                    throw failure;
                }
            }
        }
    }

    public static Path resolve(Path path) throws IOException {
        path = path.toAbsolutePath().normalize();
        try {
            return path.toRealPath();
        } catch (NoSuchFileException missing) {
            if (path.getParent() == null) return path;
            return resolve(path.getParent()).resolve(path.getFileName());
        }
    }

    public static boolean inside(Path path, Path root) throws IOException {
        return resolve(path).startsWith(resolve(root));
    }

    public static JsonObject object(JsonObject owner, String key) {
        JsonElement value = owner.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }

    public static String string(JsonObject owner, String key) {
        return string(owner, key, "");
    }

    public static String string(JsonObject owner, String key, String fallback) {
        JsonElement value = owner.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : fallback;
    }

    public static JsonObject objectOf(Object... pairs) {
        JsonObject result = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            String key = (String) pairs[i];
            Object value = pairs[i + 1];
            if (value == null) result.add(key, JsonNull.INSTANCE);
            else if (value instanceof JsonElement json) result.add(key, json);
            else if (value instanceof Number number) result.addProperty(key, number);
            else if (value instanceof Boolean flag) result.addProperty(key, flag);
            else result.addProperty(key, value.toString());
        }
        return result;
    }
}
