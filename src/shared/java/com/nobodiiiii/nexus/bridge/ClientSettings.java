package com.nobodiiiii.nexus.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Client options shared by the active writer and the next client in the session. */
public final class ClientSettings {
    private static final Gson GSON = new Gson();
    private static final Set<String> SOUND_CATEGORIES = new HashSet<>(Arrays.asList(
            "master", "music", "record", "weather", "block", "hostile", "neutral", "player", "ambient", "voice"));

    public int schema = 1;
    public String sessionId = "", sourceInstance = "", sourceVersion = "";
    public long revision;

    public String lang;
    public Boolean forceUnicodeFont;
    public Integer guiScale, maxFps, renderDistance, particles, renderClouds, graphicsMode, ao;
    public Double fov, gamma;
    public Boolean enableVsync, bobView, entityShadows;
    public Double mouseSensitivity;
    public Boolean invertYMouse, autoJump, touchscreen;
    public String mainHand;
    public Integer attackIndicator;
    public Map<String, Float> soundLevels;
    public Boolean showSubtitles;
    public Integer chatVisibility;
    public Boolean chatColors, chatLinks, chatLinksPrompt;
    public Double chatOpacity, chatScale, chatWidth, chatHeightFocused, chatHeightUnfocused;
    public Boolean heldItemTooltips, advancedItemTooltips, reducedDebugInfo;

    public static Path sessionFile() {
        Path root = MinecraftPaths.configuredRoot();
        return root == null ? null : root.resolve("nexus/session/client-settings.json");
    }

    public static String normalizeLang(String raw) {
        if (raw == null) return null;
        String code = raw.trim().toLowerCase(Locale.ROOT);
        return code.matches("[a-z0-9]+(?:_[a-z0-9]+)*") ? code : null;
    }

    public static String legacyLangCase(String normalized) {
        String code = normalizeLang(normalized);
        if (code == null) return null;
        int separator = code.indexOf('_') + 1;
        return separator == 0 ? code : code.substring(0, separator) + code.substring(separator).toUpperCase(Locale.ROOT);
    }

    public static String matchLanguage(String requested, Iterable<String> available) {
        if (requested != null) for (String code : available)
            if (requested.equalsIgnoreCase(code)) return code;
        return null;
    }

    public static int clampGuiScale(int value, String version) {
        return clampRange(value, 0, legacyGraphics(version) ? 3 : 16);
    }

    public static int clampRenderDistance(int value, String version) {
        return clampRange(value, 2, "1.7.10".equals(version) ? 16 : 32);
    }

    public static int clampMaxFps(int value) { return clampRange(value, 10, 260); }
    public static int clampRange(int value, int min, int max) { return Math.max(min, Math.min(value, max)); }
    public static double clampRange(double value, double min, double max) { return Math.max(min, Math.min(value, max)); }
    public static float clampRange(float value, float min, float max) { return Math.max(min, Math.min(value, max)); }

    private static boolean legacyGraphics(String version) {
        return "1.7.10".equals(version) || "1.12.2".equals(version);
    }

    private static Integer clampInteger(Integer value, int min, int max) {
        return value == null ? null : clampRange(value, min, max);
    }

    private static Double clampDecimal(Double value, double min, double max) {
        return value == null || !Double.isFinite(value) ? null : clampRange(value, min, max);
    }

    public void validate() {
        lang = normalizeLang(lang);
        if (!"left".equals(mainHand) && !"right".equals(mainHand)) mainHand = null;
        guiScale = clampInteger(guiScale, 0, 16);
        maxFps = clampInteger(maxFps, 10, 260);
        renderDistance = clampInteger(renderDistance, 2, 32);
        particles = clampInteger(particles, 0, 2);
        renderClouds = clampInteger(renderClouds, 0, 2);
        graphicsMode = clampInteger(graphicsMode, 0, 2);
        ao = clampInteger(ao, 0, 2);
        attackIndicator = clampInteger(attackIndicator, 0, 2);
        chatVisibility = clampInteger(chatVisibility, 0, 2);
        fov = clampDecimal(fov, 30, 110);
        gamma = clampDecimal(gamma, 0, 1);
        mouseSensitivity = clampDecimal(mouseSensitivity, 0, 1);
        chatOpacity = clampDecimal(chatOpacity, 0, 1);
        chatScale = clampDecimal(chatScale, 0, 1);
        chatWidth = clampDecimal(chatWidth, 0, 1);
        chatHeightFocused = clampDecimal(chatHeightFocused, 0, 1);
        chatHeightUnfocused = clampDecimal(chatHeightUnfocused, 0, 1);
        if (soundLevels != null) {
            Map<String, Float> valid = new TreeMap<>();
            soundLevels.forEach((category, level) -> {
                if (SOUND_CATEGORIES.contains(category) && level != null && Float.isFinite(level))
                    valid.put(category, clampRange(level, 0f, 1f));
            });
            soundLevels = valid.isEmpty() ? null : valid;
        }
        revision = Math.max(0, revision);
    }

    private static boolean sameToggle(Integer current, Integer previous) {
        return current != null && previous != null && (current > 0) == (previous > 0);
    }

    public void mergeFromPrior(ClientSettings prior, String currentVersion) {
        if (prior == null) return;
        if (legacyGraphics(currentVersion)) {
            if (prior.guiScale != null && guiScale != null && guiScale == clampGuiScale(prior.guiScale, currentVersion))
                guiScale = prior.guiScale;
            if (sameToggle(graphicsMode, prior.graphicsMode)) graphicsMode = prior.graphicsMode;
        }
        if ("1.7.10".equals(currentVersion)) {
            if (entityShadows == null) entityShadows = prior.entityShadows;
            if (autoJump == null) autoJump = prior.autoJump;
            if (mainHand == null) mainHand = prior.mainHand;
            if (attackIndicator == null) attackIndicator = prior.attackIndicator;
            if (showSubtitles == null) showSubtitles = prior.showSubtitles;
            if (reducedDebugInfo == null) reducedDebugInfo = prior.reducedDebugInfo;
            if (prior.soundLevels != null && prior.soundLevels.containsKey("voice")) {
                soundLevels = soundLevels == null ? new TreeMap<>() : new TreeMap<>(soundLevels);
                soundLevels.putIfAbsent("voice", prior.soundLevels.get("voice"));
            }
            if (sameToggle(renderClouds, prior.renderClouds)) renderClouds = prior.renderClouds;
            if (prior.renderDistance != null && renderDistance != null
                    && renderDistance == clampRenderDistance(prior.renderDistance, currentVersion))
                renderDistance = prior.renderDistance;
        }
        if ("1.20.1".equals(currentVersion)) {
            if (sameToggle(ao, prior.ao)) ao = prior.ao;
            if (fov != null && prior.fov != null && fov == (double) Math.round(prior.fov)) fov = prior.fov;
            if (heldItemTooltips == null) heldItemTooltips = prior.heldItemTooltips;
        }
        if (Boolean.getBoolean("nexus.fixedView")) {
            if (prior.fov != null) fov = prior.fov;
            if (prior.bobView != null) bobView = prior.bobView;
        }
    }

    public String contentFingerprint() {
        JsonObject content = GSON.toJsonTree(this).getAsJsonObject();
        for (String key : Arrays.asList("schema", "sessionId", "sourceInstance", "sourceVersion", "revision"))
            content.remove(key);
        if (soundLevels != null) content.add("soundLevels", GSON.toJsonTree(new TreeMap<>(soundLevels)));
        return GSON.toJson(content);
    }

    public static ClientSettings read(Path file, String expectedSessionId) {
        if (file == null) return null;
        try {
            if (Files.size(file) > 64 * 1024) return null;
            JsonObject document = new JsonParser().parse(
                    new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonElement schema = document.get("schema");
            if (schema == null || !schema.isJsonPrimitive() || !schema.getAsJsonPrimitive().isNumber()
                    || schema.getAsDouble() != 1) return null;
            ClientSettings settings = GSON.fromJson(document, ClientSettings.class);
            if (expectedSessionId != null && !expectedSessionId.isEmpty()
                    && !expectedSessionId.equals(settings.sessionId)) return null;
            settings.validate();
            return settings;
        } catch (IOException | RuntimeException invalid) { return null; }
    }

    public static void writeAtomic(Path file, ClientSettings settings) throws IOException {
        Path target = file.toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "client-settings-", ".tmp");
        try {
            Files.write(temporary, GSON.toJson(settings).getBytes(StandardCharsets.UTF_8));
            for (int attempt = 0; ; attempt++) {
                try {
                    try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                    catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                    return;
                } catch (AccessDeniedException sharingViolation) {
                    if (attempt >= 40) throw sharingViolation;
                    try { Thread.sleep(5); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    /** Client-thread state. Each new owner reads the previous writer's canonical settings before publishing. */
    public static final class Session {
        private final String version;
        private String id = "", fingerprint;
        private ClientSettings prior;
        private String unavailableLanguage, localLanguage;
        private Integer requestedGuiScale, effectiveGuiScale;
        private Integer requestedRenderDistance, effectiveRenderDistance;

        public Session(String version) { this.version = version; }

        private boolean active() {
            String current = AutoRuntime.activeSessionId();
            if (!current.equals(id)) {
                id = current;
                remember(null);
                unavailableLanguage = localLanguage = null;
                requestedGuiScale = effectiveGuiScale = null;
                requestedRenderDistance = effectiveRenderDistance = null;
            }
            return !id.isEmpty();
        }

        private void remember(ClientSettings settings) {
            prior = settings;
            fingerprint = settings == null ? null : settings.contentFingerprint();
        }

        public ClientSettings readForApply() {
            if (!active()) return null;
            ClientSettings settings = read(sessionFile(), id);
            if (settings != null) remember(settings);
            return settings;
        }

        public void languageAvailability(String requested, String current, boolean available) {
            unavailableLanguage = available ? null : requested;
            localLanguage = normalizeLang(current);
        }

        public void guiScaleApplied(Integer requested, int effective) {
            requestedGuiScale = requested;
            effectiveGuiScale = effective;
        }

        public void renderDistanceApplied(Integer requested, int effective) {
            requestedRenderDistance = requested;
            effectiveRenderDistance = effective;
        }

        public void capture(java.util.function.Supplier<ClientSettings> live, boolean ensureFile) {
            if (!active()) return;
            Path file = sessionFile();
            if (file == null) return;
            if (prior == null || ensureFile && !Files.isRegularFile(file)) remember(read(file, id));
            ClientSettings settings = live.get();
            settings.validate();
            if (unavailableLanguage != null && Objects.equals(localLanguage, settings.lang))
                settings.lang = unavailableLanguage;
            else unavailableLanguage = null;
            if (requestedGuiScale != null && Objects.equals(settings.guiScale, effectiveGuiScale))
                settings.guiScale = requestedGuiScale;
            else requestedGuiScale = null;
            if (requestedRenderDistance != null && Objects.equals(settings.renderDistance, effectiveRenderDistance))
                settings.renderDistance = requestedRenderDistance;
            else requestedRenderDistance = null;
            settings.mergeFromPrior(prior, version);
            String content = settings.contentFingerprint();
            if (content.equals(fingerprint)) return;
            settings.sessionId = id;
            settings.sourceInstance = System.getProperty("nexus.instanceId", "");
            settings.sourceVersion = version;
            settings.revision = prior == null ? 1 : Math.min(prior.revision, Long.MAX_VALUE - 1) + 1;
            if (!id.equals(AutoRuntime.activeSessionId())) return;
            try {
                writeAtomic(file, settings);
                remember(settings);
            } catch (IOException failure) {
                System.err.println("[Epoch Nexus] Cannot write client settings: " + failure);
            }
        }
    }
}
