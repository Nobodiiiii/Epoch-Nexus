package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;

import java.nio.file.Path;
import com.nobodiiiii.nexus.bridge.GameVersion;
import java.util.UUID;



import com.nobodiiiii.nexus.runtime.LevelNbt.Compound;
import com.nobodiiiii.nexus.box.BlockBoxManifest;

/** Create a native level.dat without replacing a previously initialized save. */
public final class SaveFormat {
    private SaveFormat() {}

    static void validateSaveName(String name) {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.contains("/") || name.contains("\\") || !Path.of(name).equals(Path.of(name).getFileName()))
            throw new IllegalArgumentException("world_name must be a single save directory name");
    }

    static boolean writeZoneLevel(String version, Path save, String worldName, String username, String playerUuid,
                                  long seed, JsonObject definition) throws IOException {
        return writeLevel(version, save, worldName, username, playerUuid, seed, definition, null);
    }

    public static void prepareBox(Path main, BlockBoxManifest manifest, String username, UUID player) throws IOException {
        Path save = manifest.peerWorld(main).toRealPath();
        if (!save.equals(manifest.peerWorld(main)) || !AtomicFiles.inside(save, main)) throw new IOException("原生客端目录与清单不符");
        Path metadata = save.resolve("level.dat");
        if (Files.isRegularFile(metadata) || Files.isRegularFile(save.resolve("level.dat_old"))) return;
        var bounds = manifest.bounds();
        int x = bounds.minX + (bounds.maxX - bounds.minX) / 2, z = bounds.minZ + (bounds.maxZ - bounds.minZ) / 2;
        var source = LevelNbt.read(main.resolve("level.dat")).root().compound("Data");
        var definition = WorldDefinition.overlay(WorldDefinition.nativeDefinition(source),
            AtomicFiles.objectOf("SpawnX", x, "SpawnY", bounds.minY, "SpawnZ", z));
        writeLevel(manifest.targetVersion(), save, "Epoch Nexus Box " + manifest.zoneId(), username, player.toString(),
            definition.get("seed").getAsLong(), definition, source);
    }

    private static boolean writeLevel(String version, Path save, String worldName, String username, String playerUuid,
                                      long seed, JsonObject definition, Compound boxSource) throws IOException {
        var profile = GameVersion.require(version);
        int dataVersion = profile.dataVersion();
        Path level = save.resolve("level.dat");
        if (Files.exists(level)) return false;

        UUID uuid = playerUuid == null
                ? UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8))
                : parseUuid(playerUuid);
        Compound data = new Compound();
        if (dataVersion > 0) data.setInt("DataVersion", dataVersion).setCompound("Version",
            new Compound().setInt("Id", dataVersion).setString("Name", version).setByte("Snapshot", 0));
        levelData(data, worldName);
        boolean legacy = profile.supports(GameVersion.Feature.LEGACY_LEVEL_DATA);
        if (boxSource != null) {
            // Seed Time only at creation, before the guest has any native scheduled work.
            for (String name : new String[]{"Time", "DayTime", "raining", "thundering", "rainTime", "thunderTime", "clearWeatherTime"}) {
                var tag = boxSource.field(name);
                if (tag != null && tag.kind() == data.field(name).kind()) data.set(name, tag.kind(), tag.payload());
            }
        }
        if (legacy) {
            // Both flat generators suppress decorations when given an explicit empty feature list.
            data.setLong("RandomSeed", seed).setByte("MapFeatures", boxSource == null ? 1 : 0)
                .setString("generatorName", boxSource == null ? "default" : "flat").setInt("generatorVersion", 0)
                .setString("generatorOptions", boxSource == null ? "" : profile == GameVersion.CLASSIC ? "2;0;1;" : "3;minecraft:air;1;");
        } else {
            data.setCompound("WorldGenSettings", generation(profile, seed, boxSource != null));
        }
        data.setCompound("Player", player(uuid, legacy));
        if (definition != null) WorldDefinition.apply(data, definition);
        if (boxSource != null) {
            var visitor = data.compound("Player");
            double x = ByteBuffer.wrap(data.get("SpawnX", 3)).getInt() + .5;
            double y = ByteBuffer.wrap(data.get("SpawnY", 3)).getInt();
            double z = ByteBuffer.wrap(data.get("SpawnZ", 3)).getInt() + .5;
            visitor.set("Pos", 9, list(6, doubles(x, y, z)));
            data.setCompound("Player", visitor);
        }
        Files.createDirectories(save);
        Path temporary = Files.createTempFile(save, "level-", ".tmp");
        try {
            new LevelNbt.Document(new Compound().setCompound("Data", data)).write(temporary);
            try {
                Files.move(temporary, level);
            } catch (FileAlreadyExistsException alreadyCreated) {
                return false;
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        return true;
    }

    private static void levelData(Compound data, String name) {
        double border = 59999968;
        Compound rules = new Compound();
        data.setInt("version", 19133).setString("LevelName", name).setInt("GameType", 1)
                .setByte("hardcore", 0).setByte("allowCommands", 1).setByte("initialized", 1)
                .setByte("Difficulty", 0).setByte("DifficultyLocked", 0)
                .setInt("SpawnX", 0).setInt("SpawnY", 64).setInt("SpawnZ", 0).setLong("Time", 1000)
                .setLong("DayTime", 6000).setLong("LastPlayed", 0).setLong("SizeOnDisk", 0)
                .setByte("raining", 0).setByte("thundering", 0).setInt("rainTime", 1000000)
                .setInt("thunderTime", 1000000).setInt("clearWeatherTime", 1000000)
                .setDouble("BorderCenterX", 0).setDouble("BorderCenterZ", 0).setDouble("BorderSize", border)
                .setDouble("BorderSizeLerpTarget", border).setLong("BorderSizeLerpTime", 0)
                .setDouble("BorderSafeZone", 0).setDouble("BorderDamagePerBlock", .2)
                .setDouble("BorderWarningBlocks", 2).setDouble("BorderWarningTime", 5).setCompound("GameRules", rules);
    }

    private static Compound player(UUID uuid, boolean legacy) {
        Compound abilities = new Compound().setFloat("walkSpeed", .1f).setFloat("flySpeed", .05f)
                .setByte("mayfly", 1).setByte("flying", 0).setByte("invulnerable", 1)
                .setByte("instabuild", 1).setByte("mayBuild", 1);
        Compound player = new Compound().setString("id", "minecraft:player");
        byte[] words = ByteBuffer.allocate(20).putInt(4).putLong(uuid.getMostSignificantBits())
            .putLong(uuid.getLeastSignificantBits()).array();
        if (legacy) player.setLong("UUIDMost", uuid.getMostSignificantBits()).setLong("UUIDLeast", uuid.getLeastSignificantBits());
        else player.set("UUID", 11, words);
        player
                .set("Pos", 9, list(6, doubles(.5, 64, -3.5))).set("Motion", 9, list(6, doubles(0, 0, 0)))
                .set("Rotation", 9, list(5, floats(0, 10)));
        if (legacy) player.setInt("Dimension", 0);
        else player.setString("Dimension", "minecraft:overworld");
        player.setFloat("Health", 20).setInt("foodLevel", 20).setShort("Air", 300)
                .setByte("OnGround", 1).set("Inventory", 9, list(10))
                .setInt("SelectedItemSlot", 0).setInt("playerGameType", 1).setCompound("abilities", abilities);
        return player;
    }

    private static Compound generation(GameVersion profile, long seed, boolean box) {
        var generation = generation(profile, seed);
        if (box) {
            var settings = new Compound().setString("biome", "minecraft:the_void").setByte("features", 0).setByte("lakes", 0)
                .set("layers", 9, list(10, new Compound().setInt("height", 1).setString("block", "minecraft:air").encode()));
            if (profile.supports(GameVersion.Feature.FLAT_STRUCTURES))
                settings.setCompound("structures", new Compound().setCompound("structures", new Compound()));
            else settings.set("structure_overrides", 9, list(8));
            var flat = new Compound().setString("type", "minecraft:flat").setCompound("settings", settings);
            var dimensions = generation.compound("dimensions").setCompound("minecraft:overworld", dimension("overworld", flat));
            generation.setCompound("dimensions", dimensions).setByte("generate_features", 0);
        }
        return generation;
    }

    private static Compound generation(GameVersion profile, long seed) {
        Compound overworldBiome = profile == GameVersion.NETHER
            ? biome("vanilla_layered").setLong("seed", seed).setByte("large_biomes", 0).setByte("legacy_biome_init_layer", 0)
            : biome("multi_noise").setString("preset", "minecraft:overworld");
        Compound overworld = noise("overworld", seed, overworldBiome);
        Compound netherBiome = biome("multi_noise").setString("preset", "minecraft:nether");
        if (profile == GameVersion.NETHER) netherBiome.setLong("seed", seed);
        Compound dimensions = new Compound().setCompound("minecraft:overworld", dimension("overworld", overworld))
                .setCompound("minecraft:the_nether", dimension("the_nether", noise("nether", seed, netherBiome)))
                .setCompound("minecraft:the_end", dimension("the_end", noise("end", seed, biome("the_end").setLong("seed", seed))));
        return new Compound().setLong("seed", seed).setByte("generate_features", 1)
                .setByte("bonus_chest", 0).setCompound("dimensions", dimensions);
    }

    private static Compound dimension(String type, Compound generator) {
        return new Compound().setString("type", "minecraft:" + type).setCompound("generator", generator);
    }

    private static Compound biome(String type) { return new Compound().setString("type", "minecraft:" + type); }

    private static Compound noise(String settings, long seed, Compound biome) {
        return new Compound().setString("type", "minecraft:noise").setLong("seed", seed)
                .setString("settings", "minecraft:" + settings).setCompound("biome_source", biome);
    }

    private static byte[] list(int child, byte[]... values) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        result.write(child);
        result.writeBytes(ByteBuffer.allocate(4).putInt(values.length).array());
        for (byte[] value : values) result.writeBytes(value);
        return result.toByteArray();
    }

    private static byte[][] doubles(double... values) {
        byte[][] result = new byte[values.length][];
        for (int index = 0; index < values.length; index++)
            result[index] = ByteBuffer.allocate(8).putDouble(values[index]).array();
        return result;
    }

    private static byte[][] floats(float... values) {
        byte[][] result = new byte[values.length][];
        for (int index = 0; index < values.length; index++)
            result[index] = ByteBuffer.allocate(4).putFloat(values[index]).array();
        return result;
    }

    static UUID parseUuid(String value) {
        String hex = value.startsWith("urn:uuid:") ? value.substring(9) : value;
        if (hex.startsWith("{") && hex.endsWith("}")) hex = hex.substring(1, hex.length() - 1);
        hex = hex.replace("-", "");
        if (!hex.matches("[0-9a-fA-F]{32}")) throw new IllegalArgumentException("Invalid UUID: " + value);
        return UUID.fromString(hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16)
                + "-" + hex.substring(16, 20) + "-" + hex.substring(20));
    }
}
