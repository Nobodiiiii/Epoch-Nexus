package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeWorldFileStorage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.maps.*;
import net.minecraft.world.level.storage.*;
import net.minecraft.world.scores.*;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import net.minecraftforge.common.util.DummySavedData;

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
    @Override public MapItemSavedData map(String name) { return storage.get(MapItemSavedData::load,name); }
    @Override public String mapTag(MapItemSavedData map) { return map.save(new CompoundTag()).toString(); }
    @Override public MapItemSavedData prepareMap(String name,String body) throws Exception {
        CompoundTag tag=TagParser.parseTag(body);
        MapItemSavedData map=MapItemSavedData.load(tag);
        if (!NativeMapMarkers.preserved(tag,map.save(new CompoundTag())))
            throw new IOException("Native map lost projected data for "+name);
        return map;
    }
    @Override public void putMap(String name,MapItemSavedData map) { map.setDirty(); storage.set(name,map); }
    @Override public void maskMap(String name) { cache.put(name,DummySavedData.DUMMY); }
    @Override public void reserve(int highWater) {
        if (highWater==highWater()) return;
        CompoundTag tag=counters();
        tag.putInt("map",highWater);
        MapIndex index=MapIndex.load(tag);
        index.setDirty();
        storage.set(MapIndex.FILE_NAME,index);
    }

    private CompoundTag counters() {
        MapIndex index=storage.get(MapIndex::load,MapIndex.FILE_NAME);
        return index==null?new CompoundTag():index.save(new CompoundTag());
    }

    static boolean supportsCriterion(String name) { return ObjectiveCriteria.byName(name).isPresent(); }

    @Override public String scoreboard() { return new ScoreboardSaveData(scoreboard).save(new CompoundTag()).toString(); }
    @Override public CompoundTag prepareScoreboard(String body) throws Exception {
        CompoundTag tag=TagParser.parseTag(body);
        new ScoreboardSaveData(new Scoreboard()).load(tag);
        return tag;
    }
    @Override public void putScoreboard(CompoundTag body) {
        for (Objective objective:new ArrayList<>(scoreboard.getObjectives())) scoreboard.removeObjective(objective);
        for (PlayerTeam team:new ArrayList<>(scoreboard.getPlayerTeams())) scoreboard.removePlayerTeam(team);
        ScoreboardSaveData fresh=new ScoreboardSaveData(scoreboard);
        fresh.load(body);
        SavedData saved=cache.get(ScoreboardSaveData.FILE_ID);
        if (!(saved instanceof ScoreboardSaveData)) {
            storage.set(ScoreboardSaveData.FILE_ID,fresh);
            saved=fresh;
        }
        saved.setDirty();
    }
}
