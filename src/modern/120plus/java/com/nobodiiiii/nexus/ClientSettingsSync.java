package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ClientSettings;
import com.nobodiiiii.nexus.bridge.PauseOverride;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.client.AttackIndicatorStatus;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.ParticleStatus;
import net.minecraft.client.resources.language.LanguageManager;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.ChatVisiblity;

/** Applies the session's common options on the Minecraft client thread. */
final class ClientSettingsSync {
    private static final String VERSION = Nexus.VERSION;
    private static final ClientSettings.Session SESSION = new ClientSettings.Session(VERSION);

    private ClientSettingsSync() {}

    static void fullscreen(Minecraft mc, boolean value) { mc.options.fullscreen().set(value); }

    static ZoneWindowHandoff.ViewOptions viewOptions(Minecraft mc) {
        return new ZoneWindowHandoff.ViewOptions(mc.options.fov().get(), mc.options.bobView().get(), mc.options.fovEffectScale().get());
    }

    static void applyViewOptions(Minecraft mc, ZoneWindowHandoff.ViewOptions view) {
        set(mc.options.fov(), ClientSettings.clampRange((int) Math.round(view.fov()), 30, 110));
        set(mc.options.bobView(), view.bobView());
        set(mc.options.fovEffectScale(), view.fovEffectScale());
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
        settings.forceUnicodeFont = options.forceUnicodeFont().get();
        settings.guiScale = options.guiScale().get();
        settings.maxFps = options.framerateLimit().get();
        settings.enableVsync = options.enableVsync().get();
        settings.renderDistance = options.renderDistance().get();
        settings.gamma = options.gamma().get();
        settings.particles = options.particles().get().getId();
        settings.renderClouds = options.cloudStatus().get().getId();
        settings.graphicsMode = options.graphicsMode().get().getId();
        settings.ao = options.ambientOcclusion().get() ? 2 : 0;
        settings.entityShadows = options.entityShadows().get();
        settings.mouseSensitivity = options.sensitivity().get();
        settings.invertYMouse = options.invertYMouse().get();
        settings.autoJump = options.autoJump().get();
        settings.mainHand = options.mainHand().get() == HumanoidArm.LEFT ? "left" : "right";
        settings.attackIndicator = options.attackIndicator().get().getId();
        settings.touchscreen = options.touchscreen().get();
        settings.showSubtitles = options.showSubtitles().get();
        settings.chatVisibility = options.chatVisibility().get().getId();
        settings.chatColors = options.chatColors().get();
        settings.chatLinks = options.chatLinks().get();
        settings.chatLinksPrompt = options.chatLinksPrompt().get();
        settings.chatOpacity = options.chatOpacity().get();
        settings.chatScale = options.chatScale().get();
        settings.chatWidth = options.chatWidth().get();
        settings.chatHeightFocused = options.chatHeightFocused().get();
        settings.chatHeightUnfocused = options.chatHeightUnfocused().get();
        settings.advancedItemTooltips = options.advancedItemTooltips;
        settings.reducedDebugInfo = options.reducedDebugInfo().get();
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
        Integer distance = settings.renderDistance;
        if (distance != null && options.renderDistance().values() instanceof OptionInstance.IntRange range)
            distance = Math.min(distance, range.maxInclusive());
        boolean distanceChanged = set(options.renderDistance(), distance);
        SESSION.renderDistanceApplied(settings.renderDistance, options.renderDistance().get());
        boolean graphicsChanged = set(options.graphicsMode(), settings.graphicsMode == null ? null : GraphicsStatus.byId(settings.graphicsMode));
        boolean aoChanged = set(options.ambientOcclusion(), settings.ao == null ? null : settings.ao > 0);
        boolean fontChanged = set(options.forceUnicodeFont(), settings.forceUnicodeFont);
        Integer guiScale = settings.guiScale == null ? null : ClientSettings.clampGuiScale(settings.guiScale, VERSION);
        if (guiScale != null) guiScale = Math.min(guiScale, mc.getWindow().calculateScale(0, mc.isEnforceUnicode()));
        boolean guiChanged = set(options.guiScale(), guiScale);
        SESSION.guiScaleApplied(settings.guiScale, options.guiScale().get());

        boolean fpsChanged = set(options.framerateLimit(), settings.maxFps);
        boolean vsyncChanged = set(options.enableVsync(), settings.enableVsync);
        boolean chatChanged = set(options.chatScale(), settings.chatScale);
        chatChanged |= set(options.chatWidth(), settings.chatWidth);
        boolean anyChanged = langChanged || distanceChanged || graphicsChanged || aoChanged || guiChanged
                || fontChanged || fpsChanged || vsyncChanged || chatChanged;
        // Only the outgoing window can supply the current view. The session file may be older.
        anyChanged |= set(options.gamma(), settings.gamma);
        anyChanged |= set(options.particles(), settings.particles == null ? null : ParticleStatus.byId(settings.particles));
        anyChanged |= set(options.cloudStatus(), settings.renderClouds == null ? null : CloudStatus.values()[settings.renderClouds]);
        anyChanged |= set(options.entityShadows(), settings.entityShadows);
        anyChanged |= set(options.sensitivity(), settings.mouseSensitivity);
        anyChanged |= set(options.invertYMouse(), settings.invertYMouse);
        anyChanged |= set(options.autoJump(), settings.autoJump);
        anyChanged |= set(options.mainHand(), settings.mainHand == null ? null : "left".equals(settings.mainHand) ? HumanoidArm.LEFT : HumanoidArm.RIGHT);
        anyChanged |= set(options.attackIndicator(), settings.attackIndicator == null ? null : AttackIndicatorStatus.byId(settings.attackIndicator));
        anyChanged |= set(options.touchscreen(), settings.touchscreen);
        anyChanged |= set(options.showSubtitles(), settings.showSubtitles);
        anyChanged |= set(options.chatVisibility(), settings.chatVisibility == null ? null : ChatVisiblity.byId(settings.chatVisibility));
        anyChanged |= set(options.chatColors(), settings.chatColors);
        anyChanged |= set(options.chatLinks(), settings.chatLinks);
        anyChanged |= set(options.chatLinksPrompt(), settings.chatLinksPrompt);
        anyChanged |= set(options.chatOpacity(), settings.chatOpacity);
        anyChanged |= set(options.chatHeightFocused(), settings.chatHeightFocused);
        anyChanged |= set(options.chatHeightUnfocused(), settings.chatHeightUnfocused);
        anyChanged |= set(options.advancedItemTooltips, settings.advancedItemTooltips, value -> options.advancedItemTooltips = value);
        anyChanged |= set(options.reducedDebugInfo(), settings.reducedDebugInfo);
        if (settings.soundLevels != null) {
            for (SoundSource category : SoundSource.values()) {
                Float volume = settings.soundLevels.get(category.getName());
                if (volume != null && Math.abs(options.getSoundSourceVolume(category) - volume) > 0.001f) {
                    options.getSoundSourceOptionInstance(category).set(volume.doubleValue());
                    anyChanged = true;
                }
            }
        }
        if (!anyChanged) return;

        // Ambient occlusion already rebuilds the level renderer through its option callback.
        if (graphicsChanged && !aoChanged && mc.level != null) mc.levelRenderer.allChanged();
        if (langChanged) mc.updateTitle();
        if (guiChanged) mc.resizeDisplay();
        else if (langChanged && !fontChanged && mc.screen != null && !(mc.screen instanceof ForgeBindings.FreezeScreen))
            mc.screen.init(mc, mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight());
        if (langChanged || guiChanged || fontChanged) mc.gui.getChat().rescaleChat();
        boolean temporaryPause = options.pauseOnLostFocus;
        options.pauseOnLostFocus = focusPause.userValue(temporaryPause);
        try { options.save(); }
        finally { options.pauseOnLostFocus = temporaryPause; }
    }

    private static boolean applyLanguage(Minecraft mc, String requested) {
        if (requested == null) return false;
        LanguageManager languages = mc.getLanguageManager();
        String current = languages.getSelected();
        String target = ClientSettings.matchLanguage(requested, languages.getLanguages().keySet());
        SESSION.languageAvailability(requested, mc.options.languageCode, target != null);
        if (target == null || target.equalsIgnoreCase(current)) return false;
        languages.setSelected(target);
        mc.options.languageCode = target;
        languages.onResourceManagerReload(mc.getResourceManager());
        return true;
    }

    private static <T> boolean set(T current, T target, Consumer<T> update) {
        if (target == null || Objects.equals(current, target)) return false;
        update.accept(target);
        return true;
    }

    private static <T> boolean set(OptionInstance<T> option, T target) {
        if (target == null) return false;
        T previous = option.get();
        if (Objects.equals(previous, target)) return false;
        option.set(target);
        return !Objects.equals(previous, option.get());
    }
}
