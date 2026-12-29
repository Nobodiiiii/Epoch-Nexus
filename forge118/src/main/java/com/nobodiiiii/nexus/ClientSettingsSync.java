package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ClientSettings;
import com.nobodiiiii.nexus.bridge.PauseOverride;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.client.AmbientOcclusionStatus;
import net.minecraft.client.AttackIndicatorStatus;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.ParticleStatus;
import net.minecraft.client.resources.language.LanguageInfo;
import net.minecraft.client.resources.language.LanguageManager;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.ChatVisiblity;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

/** Applies the session's common options on the Minecraft client thread. */
final class ClientSettingsSync {
    private static final String VERSION = "1.18.2";
    private static final ClientSettings.Session SESSION = new ClientSettings.Session(VERSION);

    private ClientSettingsSync() {}

    static void fullscreen(Minecraft mc, boolean value) { mc.options.fullscreen = value; }

    static ZoneWindowHandoff.ViewOptions viewOptions(Minecraft mc) {
        return new ZoneWindowHandoff.ViewOptions(mc.options.fov, mc.options.bobView, mc.options.fovEffectScale);
    }

    static void applyViewOptions(Minecraft mc, ZoneWindowHandoff.ViewOptions view) {
        mc.options.fov = view.fov();
        mc.options.bobView = view.bobView();
        mc.options.fovEffectScale = (float) view.fovEffectScale();
    }

    static void publishIfChanged(Minecraft mc) {
        if (WorldAccess.mayPublish()) SESSION.capture(() -> capture(mc), false);
    }

    static void captureNow(Minecraft mc) {
        SESSION.capture(() -> capture(mc), true);
    }

    private static ClientSettings capture(Minecraft mc) {
        Options options = mc.options;
        ClientSettings settings = new ClientSettings();
        settings.lang = options.languageCode;
        settings.forceUnicodeFont = options.forceUnicodeFont;
        settings.guiScale = options.guiScale;
        settings.maxFps = options.framerateLimit;
        settings.enableVsync = options.enableVsync;
        settings.renderDistance = options.renderDistance;
        settings.gamma = options.gamma;
        settings.particles = options.particles.getId();
        settings.renderClouds = options.renderClouds.ordinal();
        settings.graphicsMode = options.graphicsMode.getId();
        settings.ao = options.ambientOcclusion.getId();
        settings.entityShadows = options.entityShadows;
        settings.mouseSensitivity = options.sensitivity;
        settings.invertYMouse = options.invertYMouse;
        settings.autoJump = options.autoJump;
        settings.mainHand = options.mainHand == HumanoidArm.LEFT ? "left" : "right";
        settings.attackIndicator = options.attackIndicator.getId();
        settings.touchscreen = options.touchscreen;
        settings.showSubtitles = options.showSubtitles;
        settings.chatVisibility = options.chatVisibility.getId();
        settings.chatColors = options.chatColors;
        settings.chatLinks = options.chatLinks;
        settings.chatLinksPrompt = options.chatLinksPrompt;
        settings.chatOpacity = options.chatOpacity;
        settings.chatScale = options.chatScale;
        settings.chatWidth = options.chatWidth;
        settings.chatHeightFocused = options.chatHeightFocused;
        settings.chatHeightUnfocused = options.chatHeightUnfocused;
        settings.heldItemTooltips = options.heldItemTooltips;
        settings.advancedItemTooltips = options.advancedItemTooltips;
        settings.reducedDebugInfo = options.reducedDebugInfo;
        var view = viewOptions(mc);
        settings.fov = view.fov();
        settings.bobView = view.bobView();
        settings.fovEffectScale = view.fovEffectScale();
        settings.soundLevels = new LinkedHashMap<>();
        for (SoundSource category : SoundSource.values())
            settings.soundLevels.put(category.getName(), options.getSoundSourceVolume(category));
        return settings;
    }

    static void applyFromSession(Minecraft mc, PauseOverride focusPause) {
        ClientSettings settings = SESSION.readForApply();
        if (settings == null) return;
        Options options = mc.options;
        boolean langChanged = applyLanguage(mc, settings.lang);
        boolean rendererChanged = set(options.renderDistance, settings.renderDistance == null ? null : ClientSettings.clampRenderDistance(settings.renderDistance, VERSION), value -> options.renderDistance = value);
        boolean graphicsChanged = set(options.graphicsMode, settings.graphicsMode == null ? null : GraphicsStatus.byId(settings.graphicsMode), value -> options.graphicsMode = value);
        boolean aoChanged = set(options.ambientOcclusion, settings.ao == null ? null : AmbientOcclusionStatus.byId(settings.ao), value -> options.ambientOcclusion = value);
        Integer guiScale = settings.guiScale == null ? null : ClientSettings.clampGuiScale(settings.guiScale, VERSION);
        boolean guiChanged = set(options.guiScale, guiScale, value -> options.guiScale = value);
        boolean fontChanged = set(options.forceUnicodeFont, settings.forceUnicodeFont, value -> options.forceUnicodeFont = value);
        if (fontChanged) selectMainFont(mc, options.forceUnicodeFont);

        boolean fpsChanged = set(options.framerateLimit, settings.maxFps, value -> options.framerateLimit = value);
        boolean vsyncChanged = set(options.enableVsync, settings.enableVsync, value -> options.enableVsync = value);
        if (fpsChanged) mc.getWindow().setFramerateLimit(options.framerateLimit);
        if (vsyncChanged) mc.getWindow().updateVsync(options.enableVsync);
        boolean chatChanged = set(options.chatScale, settings.chatScale, value -> options.chatScale = value);
        chatChanged |= set(options.chatWidth, settings.chatWidth, value -> options.chatWidth = value);
        boolean anyChanged = langChanged || rendererChanged || graphicsChanged || aoChanged || guiChanged
                || fontChanged || fpsChanged || vsyncChanged || chatChanged;
        // Only the outgoing window can supply the current view. The session file may be older.
        anyChanged |= set(options.gamma, settings.gamma, value -> options.gamma = value);
        anyChanged |= set(options.particles, settings.particles == null ? null : ParticleStatus.byId(settings.particles), value -> options.particles = value);
        anyChanged |= set(options.renderClouds, settings.renderClouds == null ? null : CloudStatus.values()[settings.renderClouds], value -> options.renderClouds = value);
        anyChanged |= set(options.entityShadows, settings.entityShadows, value -> options.entityShadows = value);
        anyChanged |= set(options.sensitivity, settings.mouseSensitivity, value -> options.sensitivity = value);
        anyChanged |= set(options.invertYMouse, settings.invertYMouse, value -> options.invertYMouse = value);
        anyChanged |= set(options.autoJump, settings.autoJump, value -> options.autoJump = value);
        anyChanged |= set(options.mainHand, settings.mainHand == null ? null : "left".equals(settings.mainHand) ? HumanoidArm.LEFT : HumanoidArm.RIGHT, value -> options.mainHand = value);
        anyChanged |= set(options.attackIndicator, settings.attackIndicator == null ? null : AttackIndicatorStatus.byId(settings.attackIndicator), value -> options.attackIndicator = value);
        anyChanged |= set(options.touchscreen, settings.touchscreen, value -> options.touchscreen = value);
        anyChanged |= set(options.showSubtitles, settings.showSubtitles, value -> options.showSubtitles = value);
        anyChanged |= set(options.chatVisibility, settings.chatVisibility == null ? null : ChatVisiblity.byId(settings.chatVisibility), value -> options.chatVisibility = value);
        anyChanged |= set(options.chatColors, settings.chatColors, value -> options.chatColors = value);
        anyChanged |= set(options.chatLinks, settings.chatLinks, value -> options.chatLinks = value);
        anyChanged |= set(options.chatLinksPrompt, settings.chatLinksPrompt, value -> options.chatLinksPrompt = value);
        anyChanged |= set(options.chatOpacity, settings.chatOpacity, value -> options.chatOpacity = value);
        anyChanged |= set(options.chatHeightFocused, settings.chatHeightFocused, value -> options.chatHeightFocused = value);
        anyChanged |= set(options.chatHeightUnfocused, settings.chatHeightUnfocused, value -> options.chatHeightUnfocused = value);
        anyChanged |= set(options.heldItemTooltips, settings.heldItemTooltips, value -> options.heldItemTooltips = value);
        anyChanged |= set(options.advancedItemTooltips, settings.advancedItemTooltips, value -> options.advancedItemTooltips = value);
        anyChanged |= set(options.reducedDebugInfo, settings.reducedDebugInfo, value -> options.reducedDebugInfo = value);
        if (settings.soundLevels != null) {
            for (SoundSource category : SoundSource.values()) {
                Float volume = settings.soundLevels.get(category.getName());
                if (volume != null && Math.abs(options.getSoundSourceVolume(category) - volume) > 0.001f) {
                    options.setSoundCategoryVolume(category, volume);
                    anyChanged = true;
                }
            }
        }
        if (!anyChanged) return;

        if ((rendererChanged || graphicsChanged || aoChanged) && mc.level != null)
            mc.levelRenderer.allChanged();
        if (langChanged) mc.updateTitle();
        if (guiChanged || fontChanged) mc.resizeDisplay();
        else if (langChanged && mc.screen != null && !(mc.screen instanceof ForgeBindings.FreezeScreen))
            mc.screen.init(mc, mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight());
        if (langChanged || guiChanged || fontChanged || chatChanged) mc.gui.getChat().rescaleChat();
        boolean temporaryPause = options.pauseOnLostFocus;
        options.pauseOnLostFocus = focusPause.userValue(temporaryPause);
        try { options.save(); }
        finally { options.pauseOnLostFocus = temporaryPause; }
    }

    private static boolean applyLanguage(Minecraft mc, String requested) {
        if (requested == null) return false;
        LanguageManager languages = mc.getLanguageManager();
        LanguageInfo selected = languages.getSelected();
        String current = selected == null ? mc.options.languageCode : selected.getCode();
        LanguageInfo target = null;
        for (LanguageInfo entry : languages.getLanguages()) {
            LanguageInfo language = entry;
            if (requested.equalsIgnoreCase(language.getCode())) {
                target = language;
                break;
            }
        }
        SESSION.languageAvailability(requested, mc.options.languageCode, target != null);
        if (target == null || requested.equalsIgnoreCase(current)) return false;
        languages.setSelected(target);
        mc.options.languageCode = target.getCode();
        languages.onResourceManagerReload(mc.getResourceManager());
        return true;
    }

    private static void selectMainFont(Minecraft mc, boolean unicode) {
        try {
            // The 1.18.2 font selector is package-private.
            ObfuscationReflectionHelper.findMethod(Minecraft.class, "m_91336_", boolean.class).invoke(mc, unicode);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot select the Minecraft font", failure);
        }
    }

    private static <T> boolean set(T current, T target, Consumer<T> update) {
        if (target == null || Objects.equals(current, target)) return false;
        update.accept(target);
        return true;
    }
}
