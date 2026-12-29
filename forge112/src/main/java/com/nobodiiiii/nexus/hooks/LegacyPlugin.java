package com.nobodiiiii.nexus.hooks;

import com.nobodiiiii.nexus.Features;
import net.minecraftforge.fml.relauncher.FMLInjectionData;
import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;
import java.io.File;
import java.util.Map;

@IFMLLoadingPlugin.MCVersion("1.12.2")
@IFMLLoadingPlugin.SortingIndex(1001)
@IFMLLoadingPlugin.TransformerExclusions("com.nobodiiiii.nexus.hooks.")
public final class LegacyPlugin implements IFMLLoadingPlugin {
    static final boolean COLOR = true;
    @Override public String[] getASMTransformerClass() {
        // Forge registers transformers before injectData. Slot 6 already holds FML's game directory.
        Features.Bootstrap.bind(((File) FMLInjectionData.data()[6]).toPath());
        return new String[]{"com.nobodiiiii.nexus.hooks.LegacyTransformer"};
    }
    @Override public String getModContainerClass() { return null; }
    @Override public String getSetupClass() { return null; }
    @Override public void injectData(Map<String,Object> data) {}
    @Override public String getAccessTransformerClass() { return null; }
}
