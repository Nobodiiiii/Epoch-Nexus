package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Spatial host only. A plot can be unloaded and its coordinates can later be reused.
 * Bind sparse cells as well as explicit areas before permitting projection writes. */
final class PlotResidency {
    private final ServerLevel level;
    private final UUID zone;
    private final Path root;
    private final Path file;
    private final Map<ChunkPos, UUID> bindings = new LinkedHashMap<>();
    private final Set<UUID> tickets = new HashSet<>();
    private final Set<ChunkPos> columns = new LinkedHashSet<>();
    private boolean dirty;

    PlotResidency(ServerLevel level, BlockBoxManifest manifest, Path root) {
        this.level = level;
        this.root = root;
        zone = manifest.zoneId();
        file = manifest.directory(root).resolve("plots.json");
        try {
            bindings.putAll(read(manifest,root));
            tickets.addAll(bindings.values());
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    static Map<ChunkPos,UUID> read(BlockBoxManifest manifest, Path root) throws IOException {
        var result=new LinkedHashMap<ChunkPos,UUID>();
        SpaceColumns.read(manifest,root).forEach((key,id)->result.put(new ChunkPos(key.x,key.z),id));
        return result;
    }

    static Set<ChunkPos> ticking(BlockBoxManifest manifest, Set<ChunkPos> bound) {
        return ticking(manifest,bound,true);
    }

    static Set<ChunkPos> ticking(BlockBoxManifest manifest,Set<ChunkPos> bound,boolean special) {
        var result = new HashSet<ChunkPos>();
        var bounds = manifest.bounds();
        if (special) for (var part : bounds.terrain().parts()) if (part.plotId() != null)
            for (var c : part.columns()) result.add(new ChunkPos(c.x,c.z));
        for (var column : bound) {
            if (special && bounds.spatial().volume(column.x,column.z)>0) result.add(column);
            if (!special && !bounds.solidColumnAt(column.x,column.z)) result.add(column);
        }
        return result;
    }

    void update(BlockBoxManifest manifest, Set<ChunkPos> wanted) {
        dirty |= bindings.keySet().retainAll(wanted);
        columns.clear();
        manifest.spaces().forEach((at,id) -> bind(new ChunkPos(net.minecraft.core.BlockPos.of(at)),id));
        for (var part : manifest.bounds().terrain().parts()) if (part.plotId() != null)
            for (var c : part.spatial().projectionColumns()) {
                var key = new ChunkPos(c.x,c.z);
                if (wanted.contains(key)) bind(key, part.plotId());
            }
        for (var column : wanted) {
            if (!bindings.containsKey(column) && !MovingPlots.reserved(level, column)) continue;
            columns.add(column);
            if (!bindings.containsKey(column)) {
                var id = MovingPlots.id(level,column);
                if (id != null) bind(column,id);
            }
        }
        var active = new HashSet<>(bindings.values());
        for (var id : tickets) if (!active.contains(id)) MovingPlots.ticket(level, id, zone, false);
        tickets.clear();
        save();
    }

    boolean manages(ChunkPos column) { return columns.contains(column); }
    boolean tracking() { return !columns.isEmpty() || !bindings.isEmpty(); }

    UUID binding(ChunkPos column) { return columns.contains(column) ? bindings.get(column) : null; }

    boolean bound(ChunkPos column) {
        if (!columns.contains(column)) return !MovingPlots.reserved(level,column);
        UUID expected = bindings.get(column);
        boolean matches = expected!=null && expected.equals(MovingPlots.id(level,column));
        if (!matches) Count.SPACE_MISMATCH.hit();
        return matches;
    }

    private void bind(ChunkPos column, UUID id) {
        UUID old = bindings.putIfAbsent(column, id);
        if (old != null && !old.equals(id)) throw new IllegalStateException("子世界存储区已被另一个子世界占用");
        dirty |= old == null;
    }

    boolean ready() {
        boolean ready = true;
        for (var column : columns) {
            var id = bindings.get(column);
            if (id == null) {
                id = MovingPlots.id(level,column);
                if (id == null) { ready = false; continue; }
                bind(column,id);
            }
            if (!MovingPlots.ensure(level, column, id)) {
                tickets.remove(id);
                ready = false;
            } else if (tickets.add(id)) MovingPlots.ticket(level, id, zone, true);
        }
        save();
        return ready;
    }

    private void save() {
        if (!dirty) return;
        try {
            var data = new JsonObject();
            bindings.forEach((column, id) -> data.addProperty(column.x + "," + column.z, id.toString()));
            var live=LiveMount.find(root,zone);
            if (live!=null) live.plots(data);
            else if (bindings.isEmpty()) Files.deleteIfExists(file);
            else AtomicFiles.atomicJson(file, data);
            dirty = false;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
