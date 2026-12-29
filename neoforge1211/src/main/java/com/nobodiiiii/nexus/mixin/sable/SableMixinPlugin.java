package com.nobodiiiii.nexus.mixin.sable;

import net.neoforged.fml.loading.FMLLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/** Avoid loading or matching Sable mixins when Sable is not installed in the modpack. */
public final class SableMixinPlugin implements IMixinConfigPlugin {
    @Override public void onLoad(String mixinPackage) {
        com.nobodiiiii.nexus.boot.FeatureHooks.bindGameDirectory();
    }
    @Override public String getRefMapperConfig() { return null; }

    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!com.nobodiiiii.nexus.Features.SPACE) return false;
        var mods = FMLLoader.getLoadingModList();
        if (mods == null) throw new IllegalStateException("Loading mod list unavailable while selecting " + mixinClassName);
        return mods.getModFileById("sable") != null;
    }

    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
