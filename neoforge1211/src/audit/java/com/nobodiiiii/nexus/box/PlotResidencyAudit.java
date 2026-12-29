package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

import java.nio.file.Files;
import java.util.*;

public final class PlotResidencyAudit {
    private static final class Grid implements MovingPlots.Provider {
        final Set<UUID> tickets = new HashSet<>();
        UUID owner = UUID.randomUUID();
        int installed;
        public boolean reserved(Level level, ChunkPos column) { return column.x > 100; }
        public UUID id(Level level, ChunkPos column) { return reserved(level,column) ? owner : null; }
        public MovingPlots.Pose pose(Level level, ChunkPos column) { throw new AssertionError(); }
        public boolean ensure(ServerLevel level, ChunkPos column, UUID expected) {
            if (!expected.equals(id(level,column))) return false;
            installed++;
            return true;
        }
        public void ticket(ServerLevel level, UUID id, UUID zone, boolean add) {
            if (add) tickets.add(id); else tickets.remove(id);
        }
    }

    public static void verify(java.util.function.Consumer<MovingPlots.Provider> install) throws Exception {
        var grid = new Grid();
        var root = Files.createTempDirectory("nexus-plot-");
        install.accept(grid);
        try {
            var bounds = ZoneBounds.emptyBox(0,64,0);
            var base = new BlockBoxManifest(UUID.randomUUID(),bounds,"host","guest","1.18.2",
                BlockBoxManifest.State.ACTIVE,1,1);
            var sparse = base.single(ZoneCells.pack(20_555_007,64,20_555_007),true);
            var wanted = new LinkedHashSet<ChunkPos>();
            for (var c : sparse.bounds().spatial().projectionColumns()) wanted.add(new ChunkPos(c.x,c.z));
            var first = new PlotResidency(null,sparse,root);
            first.update(sparse,wanted);
            assert first.ready() && grid.tickets.equals(Set.of(grid.owner));
            var saved = PlotResidency.read(sparse,root).keySet();
            assert saved.equals(wanted);
            assert PlotResidency.ticking(sparse,saved).size() == 1;
            assert PlotResidency.ticking(sparse,Set.of()).isEmpty();
            assert wanted.stream().allMatch(first::manages);
            assert !first.manages(new ChunkPos(0,0));
            var original = grid.owner;
            var reopened = new PlotResidency(null,sparse,root);
            reopened.update(sparse,wanted);
            grid.installed = 0;
            grid.owner = null;
            assert !reopened.ready();
            grid.owner = UUID.randomUUID();
            assert !reopened.ready() && grid.installed == 0;
            grid.owner = original;
            assert reopened.ready() && grid.installed == wanted.size();
            reopened.update(base, Set.of());
            assert grid.tickets.isEmpty() && !Files.exists(base.directory(root).resolve("plots.json"));
        } finally {
            install.accept(null);
            TestFiles.deleteTree(root);
        }
    }
}
