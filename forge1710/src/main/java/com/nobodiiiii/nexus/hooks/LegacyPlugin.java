package com.nobodiiiii.nexus.hooks;

import com.nobodiiiii.nexus.Features;
import cpw.mods.fml.relauncher.FMLInjectionData;
import cpw.mods.fml.relauncher.IFMLLoadingPlugin;
import java.io.File;
import java.util.Map;

@IFMLLoadingPlugin.MCVersion("1.7.10")
@IFMLLoadingPlugin.SortingIndex(1001)
// The transformer itself reads Features. Loading it through the Mixin bootstrap
// can recursively invoke the same transformer before Features is defined.
@IFMLLoadingPlugin.TransformerExclusions({"com.nobodiiiii.nexus.hooks.", "com.nobodiiiii.nexus.Features"})
public final class LegacyPlugin implements IFMLLoadingPlugin {
    static final boolean COLOR = false;
    @Override public String[] getASMTransformerClass() {
        Features.Bootstrap.bind(((File) FMLInjectionData.data()[6]).toPath());
        return new String[]{"com.nobodiiiii.nexus.hooks.LegacyTransformer"};
    }
    @Override public String getModContainerClass() { return null; }
    @Override public String getSetupClass() { return null; }
    @Override public void injectData(Map<String,Object> data) {}
    @Override public String getAccessTransformerClass() { return null; }
}
