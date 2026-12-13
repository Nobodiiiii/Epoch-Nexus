package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.WorldData;
import net.minecraftforge.common.ForgeMod;
import net.minecraftforge.fluids.FluidType;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.ForgeRegistry;
import net.minecraftforge.registries.NewRegistryEvent;
import net.minecraftforge.registries.RegistryBuilder;
import net.minecraftforge.registries.RegistryObject;

final class ProjectileFixturePlatform {
    static void seedEgg(net.minecraft.world.entity.projectile.ThrownEgg egg, long seed) throws ReflectiveOperationException {
        java.lang.reflect.Field random = Entity.class.getDeclaredField("random");
        random.setAccessible(true);
        random.set(egg, net.minecraft.util.RandomSource.create(seed));
    }

    static void seedAwards(net.minecraft.world.level.Level level, long seed) throws ReflectiveOperationException {
        java.lang.reflect.Field random = net.minecraft.world.level.Level.class.getDeclaredField("random");
        random.setAccessible(true);
        random.set(level, net.minecraft.util.RandomSource.create(seed));
    }

    static boolean save(Entity entity, CompoundTag tag) {
        return entity.save(tag);
    }

    static void seedTargetEvent(net.minecraft.world.entity.Mob mob) {
        new net.minecraftforge.event.entity.living.LivingEvent(mob).getListenerList();
        new net.minecraftforge.event.entity.living.LivingChangeTargetEvent(mob, null,
            net.minecraftforge.event.entity.living.LivingChangeTargetEvent.LivingTargetType.MOB_TARGET).getListenerList();
    }

    static Entity project(ServerLevel level, WorldObjects.Actor actor) throws Exception {
        return NativeDynamics.project(level, actor, null);
    }

    static void initLevel(ServerLevel level) throws ReflectiveOperationException {
        // The native arrow reader resolves its stored lastState using the level's block lookup.
        Field access=Level.class.getDeclaredField("registryAccess");
        access.setAccessible(true);
        access.set(level, RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        DedicatedServer server=NativeProjectileTest.allocate(DedicatedServer.class);
        Field worldData=MinecraftServer.class.getDeclaredField("worldData");
        worldData.setAccessible(true);
        worldData.set(server, Proxy.newProxyInstance(WorldData.class.getClassLoader(), new Class<?>[]{WorldData.class},
                (proxy,method,args)-> {
                    if (method.getName().equals("enabledFeatures")) return FeatureFlags.DEFAULT_FLAGS;
                    throw new UnsupportedOperationException(method.getName());
                }));
        Field owner=ServerLevel.class.getDeclaredField("server");
        owner.setAccessible(true);
        owner.set(level,server);
    }

    static void registerEntityDependencies() throws ReflectiveOperationException {
        // Standalone bootstrap does not dispatch the Forge registry events for these types.
        NewRegistryEvent event = new NewRegistryEvent();
        event.create(new RegistryBuilder<FluidType>().setName(ForgeRegistries.Keys.FLUID_TYPES.location()));
        event.create(new RegistryBuilder<net.minecraft.world.item.ItemDisplayContext>()
                .setName(ForgeRegistries.Keys.DISPLAY_CONTEXTS.location()));
        Method fill = NewRegistryEvent.class.getDeclaredMethod("fill");
        fill.setAccessible(true);
        fill.invoke(event);
        ForgeRegistry<net.minecraft.world.item.ItemDisplayContext> contexts =
                (ForgeRegistry<net.minecraft.world.item.ItemDisplayContext>) ForgeRegistries.DISPLAY_CONTEXTS.get();
        for (net.minecraft.world.item.ItemDisplayContext context : net.minecraft.world.item.ItemDisplayContext.values())
            contexts.register(context.getId(), new net.minecraft.resources.ResourceLocation(context.getSerializedName()), context);
        ForgeRegistry<FluidType> types = (ForgeRegistry<FluidType>) ForgeRegistries.FLUID_TYPES.get();
        Field registry = ForgeMod.class.getDeclaredField("VANILLA_FLUID_TYPES");
        registry.setAccessible(true);
        Field entries = DeferredRegister.class.getDeclaredField("entries");
        entries.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<RegistryObject<FluidType>, Supplier<? extends FluidType>> stock =
                (Map<RegistryObject<FluidType>, Supplier<? extends FluidType>>) entries.get(registry.get(null));
        for (RegistryObject<FluidType> key : List.of(ForgeMod.EMPTY_TYPE, ForgeMod.WATER_TYPE, ForgeMod.LAVA_TYPE)) {
            FluidType fluid = stock.get(key).get();
            types.register(-1, key.getId(), fluid);
            UnknownNbtTest.bind(key, fluid);
        }
    }
}
