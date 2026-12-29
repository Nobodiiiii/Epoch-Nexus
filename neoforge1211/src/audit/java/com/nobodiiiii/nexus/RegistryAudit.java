package com.nobodiiiii.nexus;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/** Minimal loader state for native registries in an offscreen JVM. */
final class RegistryAudit {
    private static boolean ready;
    static synchronized void bootstrap() throws Exception {
        if (ready) return;
        var dist = net.neoforged.fml.loading.FMLLoader.class.getDeclaredField("dist");
        dist.setAccessible(true);
        dist.set(null, net.neoforged.api.distmarker.Dist.DEDICATED_SERVER);
        net.neoforged.fml.loading.LoadingModList.of(java.util.List.of(), java.util.List.of(),
            java.util.List.of(), java.util.List.of(), java.util.Map.of());
        net.neoforged.fml.ModList.of(java.util.List.of(), java.util.List.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // An offscreen level has no loader registry event. Entity's field initializer dereferences
        // the empty fluid even when the entity is never registered, spawned or ticked.
        var holder=net.neoforged.neoforge.registries.DeferredHolder.class.getDeclaredField("holder");
        holder.setAccessible(true);
        var empty=net.neoforged.neoforge.common.NeoForgeMod.EMPTY_TYPE;
        if (holder.get(empty)==null) holder.set(empty,net.minecraft.core.Holder.direct(
            new net.neoforged.neoforge.fluids.FluidType(net.neoforged.neoforge.fluids.FluidType.Properties.create())));
        var attrs=net.neoforged.neoforge.common.NeoForgeMod.class.getDeclaredField("ATTRIBUTES");
        attrs.setAccessible(true);
        var entries=net.neoforged.neoforge.registries.DeferredRegister.class.getDeclaredField("entries");
        entries.setAccessible(true);
        var registered=(java.util.Map<?,?>)entries.get(attrs.get(null));
        for(var pair:registered.entrySet()) {
            var prior=(net.minecraft.core.Holder<?>)holder.get(pair.getKey());
            if(prior==null || !prior.isBound())
                holder.set(pair.getKey(),net.minecraft.core.Holder.direct(((java.util.function.Supplier<?>)pair.getValue()).get()));
        }
        ready = true;
    }
}
