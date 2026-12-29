package com.nobodiiiii.nexus;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

@Mod(ModIdentity.ID)
public final class NexusMod {
    public NexusMod() {
        if (FMLEnvironment.dist == Dist.CLIENT) initializeClient();
    }

    private static void initializeClient() {
        com.nobodiiiii.nexus.boot.FeatureHooks.verify();
        new ForgeBindings(Features.SESSION ? new Nexus() : null);
    }
}
