package com.nobodiiiii.nexus;

import com.google.gson.Gson;
import com.nobodiiiii.nexus.bridge.NativeWorldFileStorage;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.WorldFileData;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.BlankFormat;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.scores.*;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

/** Exercise both native SavedData codecs, including a round trip through each Forge reader. */
final class NeoWorldFilesAudit {
    static void verify() throws Exception {
        Path folder = Files.createTempDirectory(Path.of("."), "neo-world-data-").toRealPath();
        try {
            var lookup = ModernPlatform.registries();
            var storage = new DimensionDataStorage(folder.toFile(), DataFixers.getDataFixer(), lookup);
            var board = new Scoreboard();
            var access = new NativeWorldFiles(storage, board, folder);
            var objective = board.addObjective("wins", ObjectiveCriteria.DUMMY, Component.literal("局数"),
                ObjectiveCriteria.RenderType.INTEGER, true, BlankFormat.INSTANCE);
            for (var slot : DisplaySlot.values()) board.setDisplayObjective(slot, objective);
            var score = board.getOrCreatePlayerScore(ScoreHolder.forNameOnly("Alex"), objective);
            score.set(37);
            score.display(Component.literal("选手"));
            score.numberFormatOverride(BlankFormat.INSTANCE);

            var raw = MapItemSavedData.createFresh(0, 0, (byte)0, true, false, Level.OVERWORLD)
                .save(new CompoundTag(), lookup);
            raw.getByteArray("colors")[67] = 93;
            var markers = TagParser.parseTag("""
                {banners:[{pos:[I;-1,62,3],color:'red'},{pos:[I;5,64,2]}],
                 frames:[{pos:[I;4,65,-5],rotation:180,entity_id:123}]}
                """);
            var flags = markers.getList("banners", Tag.TAG_COMPOUND);
            flags.getCompound(0).putString("name", Component.Serializer.toJson(Component.literal("营地"), lookup));
            flags.getCompound(1).putString("name", Component.Serializer.toJson(
                Component.literal("原点").withStyle(net.minecraft.ChatFormatting.GREEN).append(" / home"), lookup));
            raw.merge(markers);
            var map = MapItemSavedData.load(raw, lookup);
            access.putMap("map_17", map);
            var source = WorldFileData.capture(Nexus.VERSION, NativeWorldFileStorage.capture(access), null);
            String output = System.getProperty("nexus.audit.writeTerrain");
            if (output != null) Files.writeString(Path.of(output + ".world"), new Gson().toJson(source));
            String inputs = System.getProperty("nexus.audit.readTerrain");
            if (inputs == null) {
                var view = WorldFileData.project(source, "1.20.1", "dummy"::equals);
                assert !view.nativeFiles.scoreboard.contains("format") && !view.nativeFiles.scoreboard.contains("display_auto_update");
                var returned = WorldFileData.capture("1.20.1", view.nativeFiles, view.carry);
                restore(access, board, returned, map);
            } else for (String input : inputs.split(java.io.File.pathSeparator)) {
                if (!Path.of(input).getFileName().toString().matches("1[.](18[.]2|20[.]1)[.]nbt")) continue;
                var returned = new Gson().fromJson(Files.readString(Path.of(input + ".world")), WorldFileData.class);
                restore(access, board, returned, map);
                System.out.println("PASS native scoreboard and map markers via " + Path.of(input).getFileName());
            }
            storage.save();
            // ServerLevel.save(flush=true) waits for this queue after DimensionDataStorage.save.
            net.neoforged.neoforge.common.IOUtilities.waitUntilIOWorkerComplete();
            var reopened = new DimensionDataStorage(folder.toFile(), DataFixers.getDataFixer(), lookup);
            var saved = new NativeWorldFiles(reopened, new Scoreboard(), folder);
            assert saved.highWater() == 17 && saved.mapTag(saved.map("map_17")).equals(access.mapTag(map));
            var persisted = NbtIo.readCompressed(folder.resolve("scoreboard.dat"), NbtAccounter.create(1 << 20)).getCompound("data");
            assert persisted.getCompound("DisplaySlots").getString("sidebar.team.white").equals("wins");
            System.out.println("PASS 1.21.1 native map markers, scoreboard slots, number formats and disk reload");
        } finally {
            net.neoforged.neoforge.common.IOUtilities.waitUntilIOWorkerComplete();
            TestFiles.deleteTree(folder);
        }
    }

    private static void restore(NativeWorldFiles access, Scoreboard board, WorldFileData returned,
                                MapItemSavedData map) throws Exception {
        var plan = WorldFileData.project(returned, Nexus.VERSION, NativeWorldFiles::supportsCriterion);
        NativeWorldFileStorage.prepare(access, plan.nativeFiles).apply();
        var objective = board.getObjective("wins");
        assert objective != null && objective.displayAutoUpdate() && objective.numberFormat() == BlankFormat.INSTANCE;
        for (var slot : DisplaySlot.values()) assert board.getDisplayObjective(slot) == objective : slot;
        var score = board.getPlayerScoreInfo(ScoreHolder.forNameOnly("Alex"), objective);
        assert score != null && score.value() == 37 && score.numberFormat() == BlankFormat.INSTANCE;
        assert board.getOrCreatePlayerScore(ScoreHolder.forNameOnly("Alex"), objective).display().getString().equals("选手");
        assert access.mapTag(access.map("map_17")).equals(access.mapTag(map));
    }
}
