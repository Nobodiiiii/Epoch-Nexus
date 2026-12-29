package com.nobodiiiii.nexus;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.Registry;
import net.minecraft.core.MappedRegistry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.neoforged.neoforge.registries.RegisterEvent;
import net.neoforged.bus.api.BusBuilder;
import java.util.List;
import com.nobodiiiii.nexus.box.BlockBoxMailboxTest;

public final class BlockBoxProxyBridgeTest {
    public static void main(String[] args) throws Exception {
        try { verify(); }
        finally { net.minecraft.Util.shutdownExecutors(); }
    }

    private static void verify() throws Exception {
        ZoneLocalSession.install(ModernSessionPlatform.INSTANCE);
        RegistryAudit.bootstrap();
        BlockBoxMailboxTest.terrainExchange(Nexus.VERSION);
        assert ModernPlatform.spawnReady(0, 0, null) && ModernPlatform.spawnReady(13, 9, null);
        assert !ModernPlatform.spawnReady(8, 9, null);
        register();
        components();
        NeoWorldFilesAudit.verify();
        if (System.getProperty("nexus.audit.readTerrain") != null) return;
        resources();
        world();
        placeholder();
        chunkDelivery();
        nativeAccess();
        NeoCameraAudit.verify();
        NeoPlotAudit.verify();
        com.nobodiiiii.nexus.box.NeoPortsAudit.verify();
        playerData();
        System.out.println("NeoForge native registries, terrain and components OK");
    }

    private static final class BatchListener extends net.minecraft.server.network.ServerGamePacketListenerImpl {
        int receipts;
        private BatchListener() { super(null, null, null, null); }
        @Override public void handleChunkBatchReceived(net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket packet) {
            receipts++;
        }
    }

    private static void chunkDelivery() throws Exception {
        // No resident player or admission token. Acknowledgements belong to
        // the connection even when the observer cannot send gameplay input.
        var listener = (BatchListener) NativeTerrainFixture.allocate(BatchListener.class);
        var ack = new net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket(9);
        ZoneServerWake.receivePacket(ack, listener);
        ZoneServerWake.dispatchPacket(ack, listener);
        assert listener.receipts == 2;
        assert !ModernPlatform.exempt(new net.minecraft.network.protocol.game.ServerboundMovePlayerPacket.Pos(0, 64, 0, true));
        System.out.println("PASS observer chunk and light acknowledgements cross both native packet fences");
    }

    public static void bootstrapHopper() throws Exception {
        ZoneLocalSession.install(ModernSessionPlatform.INSTANCE);
        RegistryAudit.bootstrap();
        register();
    }

    private static void register() throws Exception {
        var bus = BusBuilder.builder().build();
        new ForgeBindings(null, bus);
        var ctor = RegisterEvent.class.getDeclaredConstructor(ResourceKey.class, Registry.class);
        ctor.setAccessible(true);
        for (var registry : List.of(BuiltInRegistries.BLOCK, BuiltInRegistries.ITEM, BuiltInRegistries.BLOCK_ENTITY_TYPE)) {
            ((MappedRegistry<?>)registry).unfreeze();
            bus.post(ctor.newInstance(registry.key(), registry));
            registry.freeze();
        }
        var caps = net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent.class.getDeclaredConstructor();
        caps.setAccessible(true);
        var event = caps.newInstance();
        bus.post(event);
        bus.post(new net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent());
        var block = Nexus.ZONE_PROXY.get();
        assert event.isBlockRegistered(net.neoforged.neoforge.capabilities.Capabilities.ItemHandler.BLOCK, block);
        assert event.isBlockRegistered(net.neoforged.neoforge.capabilities.Capabilities.FluidHandler.BLOCK, block);
        assert event.isBlockRegistered(net.neoforged.neoforge.capabilities.Capabilities.EnergyStorage.BLOCK, block);
        assert Nexus.UNKNOWN_ENTITY.get().isValid(Nexus.UNKNOWN.get().defaultBlockState());
        assert Nexus.ZONE_PROXY_ENTITY.get().isValid(block.defaultBlockState());
        assert Nexus.ZONE_TUNER.get() != Nexus.CHUNK_TUNER.get();
    }

    private static com.google.gson.JsonElement resource(String path) throws Exception {
        try (var bytes = BlockBoxProxyBridgeTest.class.getResourceAsStream("/data/epoch_nexus/" + path + ".json")) {
            if (bytes == null) throw new AssertionError("Missing native data file " + path);
            return com.google.gson.JsonParser.parseString(new String(bytes.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static void resources() throws Exception {
        var registries = ModernPlatform.registries();
        var ops = registries.createSerializationContext(com.mojang.serialization.JsonOps.INSTANCE);
        for (String id : List.of("zone_tuner", "chunk_tuner")) {
            var recipe = net.minecraft.world.item.crafting.Recipe.CODEC.parse(ops, resource("recipe/" + id)).getOrThrow();
            var expected = id.equals("zone_tuner") ? Nexus.ZONE_TUNER.get() : Nexus.CHUNK_TUNER.get();
            assert recipe.getResultItem(registries).is(expected) && recipe.getIngredients().size() == 2;
        }
        var loot = net.minecraft.world.level.storage.loot.LootTable.DIRECT_CODEC.parse(ops,
            resource("loot_table/blocks/unknown_block")).getOrThrow();
        assert loot.getParamSet() == net.minecraft.world.level.storage.loot.parameters.LootContextParamSets.BLOCK;
        System.out.println("PASS 1.21.1 native recipe and block loot codecs");
    }

    private static void components() throws Exception {
        var stone = new ItemStack(Items.STONE, 13);
        var simple = ItemTransfer.portable(stone);
        assert simple.equals(TagParser.parseTag("{id:'minecraft:stone',Count:13b}")) : simple;
        assert ItemStack.matches(stone, ModernPlatform.parse(ItemTransfer.decode(simple)));
        var tool = new ItemStack(Items.SHEARS);
        for (int damage : new int[]{0, 19}) {
            tool.setDamageValue(damage);
            var encoded = ItemTransfer.portable(tool);
            assert encoded.getCompound("tag").getInt("Damage") == damage;
            assert ItemStack.matches(tool, ModernPlatform.parse(ItemTransfer.decode(encoded)));
        }
        var transientStack = stone.copy();
        var temporary = net.minecraft.core.component.DataComponentType.<Integer>builder()
            .networkSynchronized(net.minecraft.network.codec.ByteBufCodecs.VAR_INT).build();
        transientStack.set(temporary, 7);
        try {
            ItemTransfer.portable(transientStack);
            throw new AssertionError("Non-persistent component was silently dropped");
        } catch (IllegalArgumentException expected) {}
        var complex = stone.copy();
        complex.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("跨版本 / test"));
        complex.set(DataComponents.CUSTOM_DATA, CustomData.of(TagParser.parseTag("{x:1b,nested:{k:[I;2,4,6]}}")));
        complex.set(DataComponents.MAX_STACK_SIZE, 24);
        complex.remove(DataComponents.RARITY);
        NativeItemViews.exchange(complex);
        var captured = ItemTransfer.portable(complex);
        captured.putByte("Slot", (byte)150);
        assert captured.getCompound("NexusComponents").contains("!minecraft:rarity") : captured;
        var path = System.getProperty("nexus.audit.writeTerrain");
        if (path != null) java.nio.file.Files.writeString(java.nio.file.Path.of(path + ".item"), captured.toString());
        var inputs = System.getProperty("nexus.audit.readTerrain");
        if (inputs != null) for (String input : inputs.split(java.io.File.pathSeparator)) {
            var file = java.nio.file.Path.of(input);
            if (!file.getFileName().toString().matches("1[.](18[.]2|20[.]1)[.]nbt")) continue;
            var returned = TagParser.parseTag(java.nio.file.Files.readString(java.nio.file.Path.of(input + ".item")));
            var expected = captured.copy();
            expected.putByte("Count", (byte)5);
            expected.putByte("Slot", (byte)7);
            assert expected.equals(returned) : returned;
            var stack = ModernPlatform.parse(ItemTransfer.decode(returned));
            assert stack.getCount() == 5 && stack.getComponentsPatch().equals(complex.getComponentsPatch());
            System.out.println("PASS 1.21.1 component patch -> " + file.getFileName() + " sealed split -> 1.21.1");
        }
        var decoded = ItemTransfer.decode(TagParser.parseTag(captured.toString()));
        assert decoded.getByte("Slot") == (byte)150;
        var result = ModernPlatform.parse(decoded);
        assert ItemStack.matches(complex, result);
        assert result.getComponentsPatch().equals(complex.getComponentsPatch());
        var foreign = TagParser.parseTag("{id:'example:missing',Count:9b,Slot:3b,tag:{mode:4s}}");
        var sealed = ModernPlatform.parse(ItemTransfer.decode(foreign));
        assert sealed.is(Nexus.UNAVAILABLE_ITEM.get());
        var split = sealed.split(2);
        var payload = ItemTransfer.portable(split);
        foreign.remove("Slot");
        foreign.putByte("Count", (byte)2);
        assert payload.equals(foreign) && ItemTransfer.portable(sealed).getByte("Count") == 7;
        var malformed = captured.copy();
        malformed.getCompound("NexusComponents").putInt("example:missing", 1);
        try {
            ItemTransfer.decode(malformed);
            throw new AssertionError("Unknown native component was silently discarded");
        } catch (IllegalArgumentException expected) {}
    }

    private static void nativeAccess() throws Exception {
        var level = (net.minecraft.server.level.ServerLevel)NativeTerrainFixture.allocate(net.minecraft.server.level.ServerLevel.class);
        var listeners = level.getClass().getDeclaredField("capListenerHolder");
        listeners.setAccessible(true);
        listeners.set(level,new net.neoforged.neoforge.capabilities.CapabilityListenerHolder());
        com.nobodiiiii.nexus.box.NeoPortsAudit.lifetimes(level,ModernPlatform.devices(level));
        NativeTerrainFixture.baseline(ModernTerrain.class,level,x ->
            ModernTerrain.block(level,new net.minecraft.core.BlockPos(x,64,1)));
        for (String name : List.of("ZoneMouseBaseline", "ZoneNativeMining$Fields", "ZoneClientMining$Fields",
                "ZoneHeldKeys$Binding", "ZoneCameraClient$DynamicFov", "ModernPlatform$NativePose",
                "ZonePlayerKinematics$Client", "ZoneNativeStorage", "ZoneTickSchedule", "SectionAccess$Grid",
                "SectionAccess$Native", "NativeDragonFight", "NativeEnderDragon", "NativeEnderPearl",
                "NativeExperienceOrb", "NativeArrowAnchors", "TerrainTransfer$PendingStorage")) {
            Class<?> binding = Class.forName("com.nobodiiiii.nexus." + name);
            for (var field : binding.getDeclaredFields()) {
                if (field.getType() != java.lang.reflect.Field.class || !java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                assert field.get(null) != null : field;
            }
        }
    }

    private static void playerData() throws Exception {
        var effect = new net.minecraft.world.effect.MobEffectInstance(net.minecraft.world.effect.MobEffects.MOVEMENT_SPEED,
            350, 2, false, true, false);
        var saved = (CompoundTag)effect.save();
        var portable = EnvironmentTransfer.effect(saved, false, null);
        var nativeEffects = EnvironmentTransfer.projectPlayerEffects("{ActiveEffects:[" + portable + "]}");
        assert nativeEffects.size() == 1 && saved.equals(nativeEffects.getFirst()) : nativeEffects;
        var attribute = new net.minecraft.world.entity.ai.attributes.AttributeInstance(
            net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH, ignored -> {});
        attribute.setBaseValue(28);
        attribute.addPermanentModifier(new net.minecraft.world.entity.ai.attributes.AttributeModifier(
            net.minecraft.resources.ResourceLocation.parse("test:bonus"), 4,
            net.minecraft.world.entity.ai.attributes.AttributeModifier.Operation.ADD_VALUE));
        var list = new net.minecraft.nbt.ListTag();
        list.add(attribute.save());
        assert EnvironmentTransfer.importAttributes(EnvironmentTransfer.exportAttributes(list), null).equals(list);
    }

    private static void placeholder() throws Exception {
        var registries = ModernPlatform.registries();
        var state = Nexus.UNKNOWN.get().defaultBlockState();
        var source = new Nexus.UnknownEntity(net.minecraft.core.BlockPos.ZERO, state);
        source.originalState = "{Name:'example:unknown'}";
        source.originalNbt = "中".repeat(30000);
        source.sourceVersion = "1.20.1";
        source.sourceInstance = "fixture";
        var item = new ItemStack(Nexus.UNKNOWN_ITEM.get());
        source.saveToItem(item, registries);
        var copy = ModernPlatform.parse(ItemTransfer.decode(ItemTransfer.portable(item)));
        var data = copy.get(DataComponents.BLOCK_ENTITY_DATA);
        var restored = new Nexus.UnknownEntity(net.minecraft.core.BlockPos.ZERO, state);
        assert data != null && data.loadInto(restored, registries);
        assert source.originalState.equals(restored.originalState) && source.originalNbt.equals(restored.originalNbt)
            && source.sourceVersion.equals(restored.sourceVersion) && source.sourceInstance.equals(restored.sourceInstance);
    }

    private static void world() throws Exception {
        var root = java.nio.file.Files.createTempDirectory(java.nio.file.Path.of("."), "neo-save-").toRealPath();
        var id = java.util.UUID.randomUUID();
        var shape = com.nobodiiiii.nexus.zone.ZoneBounds.blockBox(-3, 58, -3, 3, 64, 3);
        var manifest = new com.nobodiiiii.nexus.box.BlockBoxManifest(id, shape, "main", "peer", Nexus.VERSION,
            com.nobodiiiii.nexus.box.BlockBoxManifest.State.CREATING, 2, 4);
        try {
            manifest.save(root);
            var generation = new com.nobodiiiii.nexus.runtime.LevelNbt.Compound().setLong("seed", 63);
            var main = new com.nobodiiiii.nexus.runtime.LevelNbt.Compound().setCompound("WorldGenSettings", generation)
                .setLong("Time", 90000).setLong("DayTime", 41000).setByte("raining", 1);
            new com.nobodiiiii.nexus.runtime.LevelNbt.Document(new com.nobodiiiii.nexus.runtime.LevelNbt.Compound()
                .setCompound("Data", main)).write(root.resolve("level.dat"));
            com.nobodiiiii.nexus.runtime.SaveFormat.prepareBox(root, manifest, "fixture", id);
            var access = net.minecraft.world.level.storage.LevelStorageSource.createDefault(root.resolve("saves"));
            try (var world = access.validateAndCreateAccess(manifest.peerWorld(root).toString())) {
                var file = world.getLevelPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("level.dat");
                var data = net.minecraft.nbt.NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.create(1 << 20)).getCompound("Data");
                assert data.getInt("DataVersion") == SharedConstants.getCurrentVersion().getDataVersion().getVersion();
                assert data.getLong("Time") == 90000 && data.getLong("DayTime") == 41000 && data.getBoolean("raining");
                var registries = net.minecraft.data.registries.VanillaRegistries.createLookup();
                var ops = registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE);
                var parsed = net.minecraft.world.level.levelgen.WorldGenSettings.CODEC.parse(ops, data.get("WorldGenSettings")).getOrThrow();
                assert parsed.options().seed() == 63;
                assert parsed.dimensions().overworld() instanceof net.minecraft.world.level.levelgen.FlatLevelSource;
                System.out.println("PASS 1.21.1 native save, clock and registry-aware WorldGenSettings");
            }
            BlockBoxMailboxTest.verify(root, manifest);
        } finally {
            com.nobodiiiii.nexus.bridge.TestFiles.deleteTree(root);
        }
    }
}
