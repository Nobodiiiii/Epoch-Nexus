package com.nobodiiiii.nexus;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;

@Mod(value = ModIdentity.ID, dist = Dist.CLIENT)
public final class NexusMod {
    public NexusMod(IEventBus bus) {
        com.nobodiiiii.nexus.boot.FeatureHooks.verify();
        if (Features.SESSION) SablePlots.register();
        new ForgeBindings(Features.SESSION ? new Nexus() : null, bus);
    }
}
