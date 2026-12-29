package com.nobodiiiii.nexus.bridge;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class ClientSettingsTest {
    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    private static void validation() {
        ClientSettings settings = new ClientSettings();
        settings.lang = " ZH_CN  ";
        settings.guiScale = 80;
        settings.maxFps = -1;
        settings.renderDistance = -8;
        settings.fov = 200.0;
        settings.fovEffectScale = -1.0;
        settings.gamma = -0.5;
        settings.mouseSensitivity = Double.NaN;
        settings.chatVisibility = 100;
        settings.mainHand = "middle";
        settings.soundLevels = new LinkedHashMap<>();
        settings.soundLevels.put("master", -1f);
        settings.soundLevels.put("music", 4f);
        settings.soundLevels.put("weather", Float.POSITIVE_INFINITY);
        settings.soundLevels.put("unknown", 0.5f);
        settings.validate();
        check("zh_cn".equals(settings.lang) && "zh_CN".equals(ClientSettings.legacyLangCase(settings.lang)),
                "Language normalization lost the 1.7.10 asset naming");
        check("zh_CN".equals(ClientSettings.matchLanguage(settings.lang, Arrays.asList("en_US", "zh_CN"))),
                "Language lookup did not return the asset's exact spelling");
        check(ClientSettings.matchLanguage("fr_fr", Collections.singletonList("en_US")) == null, "Unavailable language matched");
        check(settings.guiScale == 16 && settings.maxFps == 10 && settings.renderDistance == 2
                && settings.fov == 110 && settings.fovEffectScale == 0 && settings.gamma == 0 && settings.chatVisibility == 2, "Settings did not clamp");
        check(settings.mainHand == null && settings.mouseSensitivity == null, "Invalid option survived validation");
        check(settings.soundLevels.size() == 2 && settings.soundLevels.get("master") == 0f
                && settings.soundLevels.get("music") == 1f, "Sound validation failed");
    }

    private static void merge() {
        ClientSettings modern = new ClientSettings();
        modern.guiScale = 8;
        modern.renderDistance = 28;
        modern.graphicsMode = 2;
        modern.renderClouds = 1;
        modern.ao = 1;
        modern.autoJump = false;
        modern.mainHand = "left";
        modern.attackIndicator = 2;
        modern.entityShadows = true;
        modern.showSubtitles = true;
        modern.reducedDebugInfo = true;
        modern.soundLevels = Collections.singletonMap("voice", 0.25f);
        modern.fov = 93.0;
        modern.fovEffectScale = 0.6;
        modern.bobView = true;

        ClientSettings legacy = new ClientSettings();
        legacy.guiScale = 3;
        legacy.renderDistance = 16;
        legacy.graphicsMode = 1;
        legacy.renderClouds = 2;
        legacy.ao = 1;
        legacy.fov = modern.fov;
        legacy.bobView = modern.bobView;
        legacy.mergeFromPrior(modern, "1.7.10");
        check(modern.contentFingerprint().equals(legacy.contentFingerprint()), "Legacy capture lost canonical options");

        ClientSettings returning = new ClientSettings();
        returning.ao = 2;
        returning.fov = 86.0;
        returning.bobView = false;
        returning.fovEffectScale = 0.0;
        returning.mergeFromPrior(legacy, "1.20.1");
        check(returning.ao == 1, "Boolean AO lost its previous detail");
        check(returning.fov == 86 && !returning.bobView && returning.fovEffectScale == 0,
                "Previous settings overwrote the player's current view");
        legacy.graphicsMode = 0;
        legacy.renderClouds = 0;
        legacy.guiScale = 2;
        legacy.renderDistance = 12;
        legacy.mergeFromPrior(modern, "1.7.10");
        check(legacy.graphicsMode == 0 && legacy.renderClouds == 0 && legacy.guiScale == 2
                && legacy.renderDistance == 12, "Legacy user changes were overwritten");
    }

    private static void persistence(Path root) throws Exception {
        System.setProperty("nexus.minecraftRoot", root.toString());
        System.setProperty("nexus.sessionId", "test");
        System.setProperty("nexus.instanceId", "root");
        Path file = ClientSettings.sessionFile();
        check(ClientSettings.read(file, "test") == null, "Missing settings were accepted");
        ClientSettings.Session session = new ClientSettings.Session("1.20.1");
        ClientSettings live = new ClientSettings();
        live.lang = "en_us";
        session.capture(() -> live, false);
        ClientSettings saved = ClientSettings.read(file, "test");
        check(saved.revision == 1 && "root".equals(saved.sourceInstance) && "1.20.1".equals(saved.sourceVersion),
                "Settings metadata was not persisted");
        check(ClientSettings.read(file, "other") == null, "Accepted a different session");
        check(live.contentFingerprint().equals(saved.contentFingerprint()), "Settings changed on disk");
        session.capture(() -> live, true);
        check(ClientSettings.read(file, "test").revision == 1, "Unchanged settings advanced revision");
        live.lang = "zh_cn";
        session.capture(() -> live, true);
        check(ClientSettings.read(file, "test").revision == 2, "Changed settings did not replace the previous revision");
        Files.delete(file);
        session.capture(() -> live, true);
        check(ClientSettings.read(file, "test") != null, "Export did not restore the missing session file");
        try (DirectoryStream<Path> files = Files.newDirectoryStream(file.getParent(), "*.tmp")) {
            check(!files.iterator().hasNext(), "Atomic write left a temporary file");
        }
        Files.write(file, "{broken".getBytes(StandardCharsets.UTF_8));
        check(ClientSettings.read(file, "test") == null, "Malformed settings were accepted");
        Files.write(file, "{\"schema\":1,\"sessionId\":\"test\",\"futureOption\":true}".getBytes(StandardCharsets.UTF_8));
        check(ClientSettings.read(file, "test") != null, "Unknown option prevented reading a partial document");
    }

    public static void main(String[] args) throws Exception {
        validation();
        merge();
        PauseOverride pause = new PauseOverride();
        check(pause.userValue(true) && !pause.userValue(false), "Inactive override changed the user's choice");
        check(!pause.update(true, true) && pause.userValue(false), "Freeze lost the user's pause setting");
        check(pause.update(false, false) && !pause.userValue(false), "Freeze did not restore and clear its override");
        Path root = Files.createTempDirectory("nexus-client-settings-");
        try { persistence(root); }
        finally { TestFiles.deleteTree(root); }
        System.out.println("PASS client settings validation, narrow-version round trip, atomic persistence and pause override");
    }
}
