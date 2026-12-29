package com.nobodiiiii.nexus.boot;

import com.nobodiiiii.nexus.Features;
import cpw.mods.modlauncher.Launcher;
import cpw.mods.modlauncher.api.IEnvironment;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import java.util.List;
import java.util.Set;

/** Publish decisions before game class transformation. Coremod scripts can only read
 * boolean flags through ASMAPI. NeoForge 7 resolves the coremod property indirectly. */
public final class FeatureHooks implements IMixinConfigPlugin {
    private static void skip(String key, boolean skip) {
        String property = "epoch_nexus.skip." + key;
        System.setProperty(property, Boolean.toString(skip));
        System.setProperty("coremod." + property, property);
    }

    public static void bindGameDirectory() {
        Features.Bootstrap.bind(Launcher.INSTANCE.environment().getProperty(IEnvironment.Keys.GAMEDIR.get())
            .orElseThrow(() -> new IllegalStateException("ModLauncher 未提供游戏目录")));
    }

    @Override public void onLoad(String pkg) {
        bindGameDirectory();
        skip("session", !Features.SESSION);
        skip("effects", !Features.ENTITY_QUERY);
        skip("damage", !Features.ENTITY_DAMAGE);
        skip("audio", !Features.AUDIO);
        skip("window", !Features.BORDERLESS);
        skip("feedback", !Features.FEEDBACK_SOUND && !Features.FEEDBACK_EVENT);
        skip("cracks", !Features.FEEDBACK_CRACK);
        skip("use", !Features.BLOCK_USE && !Features.ITEM_RESUME);
        skip("menu", !Features.MENU);
        skip("space", !Features.SPACE);
        System.setProperty("epoch_nexus.hooks.profile", Features.PROFILE);
    }

    public static void verify() {
        bindGameDirectory();
        if (!Features.PROFILE.equals(System.getProperty("epoch_nexus.hooks.profile")))
            throw new IllegalStateException("Nexus 功能配置未在加载器变换阶段加载，无法确认挂接状态。");
    }

    @Override public boolean shouldApplyMixin(String target, String mixin) {
        return Features.SESSION && (!mixin.endsWith(".BroadcastFeedbackMixin")
            || Features.FEEDBACK_SOUND || Features.FEEDBACK_EVENT);
    }
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> own, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
