package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeWorldFileStorage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.maps.*;
import net.minecraft.world.level.storage.*;
import net.minecraft.world.scores.*;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

final class NativeWorldFiles implements NativeWorldFileStorage.Access<MapItemSavedData,CompoundTag> {
    private final DimensionDataStorage storage;
    private final Scoreboard scoreboard;
    private final Path folder;
    private final Map<String,SavedData> cache;

    NativeWorldFiles(ServerLevel world) {
        this(world.getDataStorage(),world.getScoreboard(),world.getServer().getWorldPath(LevelResource.ROOT).resolve("data"));
    }

    NativeWorldFiles(DimensionDataStorage storage,Scoreboard scoreboard,Path folder) {
        this.storage=storage;
        this.scoreboard=scoreboard;
        this.folder=folder;
        cache=NativeWorldFileStorage.existingMap(storage,DimensionDataStorage.class,"cache","f_78144_");
    }

    @Override public Path folder() { return folder; }
    @Override public Collection<String> cachedNames() { return NativeWorldFileStorage.loadedMaps(cache,MapItemSavedData.class); }
    @Override public int highWater() {
        CompoundTag tag=counters();
        return tag.contains("map",3)?tag.getInt("map"):-1;
    }
    @Override public int maxId() { return Integer.MAX_VALUE; }
    @Override public MapItemSavedData map(String name) { return storage.get(MapItemSavedData.factory(),name); }
    // The shared map record uses compound positions. Native 1.21 markers use int arrays,
    // lower-case keys and an implicit white banner colour.
    private static void markers(CompoundTag map, boolean toNative) throws IOException {
        for (String group : List.of("banners", "frames")) {
            var markers = map.getList(group, Tag.TAG_COMPOUND);
            if (map.contains(group) && !markers.equals(map.get(group))) throw new IOException("Invalid map " + group);
            for (Tag marker : markers) {
                var row = (CompoundTag)marker;
                if (toNative) {
                    var pos = row.getCompound("Pos");
                    if (!pos.contains("X", Tag.TAG_INT) || !pos.contains("Y", Tag.TAG_INT) || !pos.contains("Z", Tag.TAG_INT))
                        throw new IOException("Missing map marker position");
                    row.put("pos", NbtUtils.writeBlockPos(new BlockPos(pos.getInt("X"), pos.getInt("Y"), pos.getInt("Z"))));
                    row.remove("Pos");
                } else {
                    var pos = NbtUtils.readBlockPos(row, "pos").orElseThrow(() -> new IOException("Missing native map position"));
                    var coords = new CompoundTag();
                    coords.putInt("X", pos.getX());
                    coords.putInt("Y", pos.getY());
                    coords.putInt("Z", pos.getZ());
                    row.put("Pos", coords);
                    row.remove("pos");
                }
                if (group.equals("frames")) {
                    rename(row, "Rotation", "rotation", toNative);
                    rename(row, "EntityId", "entity_id", toNative);
                } else {
                    rename(row, "Color", "color", toNative);
                    rename(row, "Name", "name", toNative);
                    if (!toNative && !row.contains("Color")) row.putString("Color", "white");
                    if (toNative && "white".equals(row.getString("color"))) row.remove("color");
                }
            }
        }
    }

    private static void rename(CompoundTag row, String common, String nativeKey, boolean toNative) throws IOException {
        String from = toNative ? common : nativeKey, to = toNative ? nativeKey : common;
        if (row.contains(to)) throw new IOException("Conflicting marker field " + to);
        if (row.contains(from)) {
            row.put(to, row.get(from));
            row.remove(from);
        }
    }

    private static CompoundTag sharedMap(MapItemSavedData map) throws IOException {
        var tag = map.save(new CompoundTag(), ModernPlatform.registries());
        markers(tag, false);
        return tag;
    }

    @Override public String mapTag(MapItemSavedData map) throws IOException { return sharedMap(map).toString(); }

    @Override public MapItemSavedData prepareMap(String name,String body) throws Exception {
        CompoundTag tag=TagParser.parseTag(body);
        var nativeTag = tag.copy();
        markers(nativeTag, true);
        MapItemSavedData map=MapItemSavedData.load(nativeTag, ModernPlatform.registries());
        if (!NativeMapMarkers.preserved(tag, sharedMap(map)))
            throw new IOException("Native map lost projected data for "+name);
        return map;
    }
    @Override public void putMap(String name,MapItemSavedData map) { map.setDirty(); storage.set(name,map); }
    @Override public void maskMap(String name) { cache.put(name,null); }
    @Override public void reserve(int highWater) {
        if (highWater==highWater()) return;
        CompoundTag tag=counters();
        tag.putInt("map",highWater);
        MapIndex index=MapIndex.load(tag, ModernPlatform.registries());
        index.setDirty();
        storage.set(MapIndex.FILE_NAME,index);
    }

    private CompoundTag counters() {
        MapIndex index=storage.get(MapIndex.factory(),MapIndex.FILE_NAME);
        return index==null?new CompoundTag():index.save(new CompoundTag(), ModernPlatform.registries());
    }

    static boolean supportsCriterion(String name) { return ObjectiveCriteria.byName(name).isPresent(); }

    private static void slots(CompoundTag board, boolean toNative) throws IOException {
        if (!board.contains("DisplaySlots")) return;
        var source = board.getCompound("DisplaySlots");
        var result = new CompoundTag();
        for (var slot : DisplaySlot.values()) {
            String indexed = "slot_" + slot.id(), named = slot.getSerializedName();
            String from = toNative ? indexed : named;
            if (source.contains(from, Tag.TAG_STRING)) result.putString(toNative ? named : indexed, source.getString(from));
        }
        if (!board.contains("DisplaySlots", Tag.TAG_COMPOUND) || result.size() != source.size())
            throw new IOException("Unknown scoreboard display slot");
        board.put("DisplaySlots", result);
    }

    @Override public String scoreboard() throws IOException {
        var tag = new ScoreboardSaveData(scoreboard).save(new CompoundTag(), ModernPlatform.registries());
        slots(tag, false);
        return tag.toString();
    }
    @Override public CompoundTag prepareScoreboard(String body) throws Exception {
        CompoundTag tag=TagParser.parseTag(body);
        slots(tag, true);
        new ScoreboardSaveData(new Scoreboard()).load(tag, ModernPlatform.registries());
        return tag;
    }
    @Override public void putScoreboard(CompoundTag body) {
        for (Objective objective:new ArrayList<>(scoreboard.getObjectives())) scoreboard.removeObjective(objective);
        for (PlayerTeam team:new ArrayList<>(scoreboard.getPlayerTeams())) scoreboard.removePlayerTeam(team);
        ScoreboardSaveData fresh=new ScoreboardSaveData(scoreboard);
        fresh.load(body, ModernPlatform.registries());
        SavedData saved=cache.get(ScoreboardSaveData.FILE_ID);
        if (!(saved instanceof ScoreboardSaveData)) {
            storage.set(ScoreboardSaveData.FILE_ID,fresh);
            saved=fresh;
        }
        saved.setDirty();
    }
}
