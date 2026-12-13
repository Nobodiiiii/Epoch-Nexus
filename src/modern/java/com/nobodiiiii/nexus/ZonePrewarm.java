package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneRenderSchedule;
import net.minecraft.client.Minecraft;

import java.util.function.LongSupplier;

/** Advances ready-to-use client meshes in small render-thread turns. */
final class ZonePrewarm {
    static final int MAX_JOBS = 2;
    static final long BUDGET = 1_000_000L;

    static final class Step {
        private final LongSupplier clock;
        private final int limit;
        private int jobs, uploads;
        private long spent;

        Step(LongSupplier clock, int limit) { this.clock = clock; this.limit = limit; }
        boolean canSubmit() { return jobs < limit && elapsed() < BUDGET; }
        boolean submit(Runnable job) {
            if (!canSubmit()) return false;
            jobs++;
            run(job);
            return true;
        }
        void upload(java.util.Queue<Runnable> queue) {
            while (uploads < limit && elapsed() < BUDGET) {
                var upload = queue.poll();
                if (upload == null) break;
                uploads++;
                run(upload);
            }
        }
        int jobs() { return jobs; }
        int uploads() { return uploads; }
        long elapsed() { return spent; }
        private void run(Runnable action) {
            long start = clock.getAsLong();
            try { action.run(); }
            finally { spent += clock.getAsLong() - start; }
        }
    }

    private int cap = MAX_JOBS;
    private long started, worst = ZoneRenderSchedule.INITIAL_WARMUP, overruns;
    private ZoneFrameSync.Config last;
    private boolean measured;

    long prepare(Minecraft client, ZoneFrameSync.Config config, ZoneCameraMath.CameraFramePacket camera, boolean special) {
        if (camera == null || client.level == null) return worst;
        if (last != config) {
            last = config;
            started = System.nanoTime();
            measured = false;
        }
        var step = new Step(System::nanoTime, cap);
        var meshes = ZoneTerrainDraw.prewarm(client.levelRenderer, camera, step, special);
        if (step.elapsed() > BUDGET && (step.jobs() != 0 || step.uploads() != 0)) {
            cap = 1;
            Nexus.bridge().diagnostics.put("zonePrewarmBudgetOverruns", ++overruns);
        } else cap = MAX_JOBS;
        Nexus.bridge().diagnostics.put("zonePrewarmMeshJobs", step.jobs());
        Nexus.bridge().diagnostics.put("zonePrewarmVboUploads", step.uploads());
        if (meshes == null || !meshes.anyReady()) return worst;
        if (!measured && meshes.projectedReady()) {
            measured = true;
            // A bounded high-water estimate is conservative while there are few local warmups.
            worst = Math.min(2_000_000_000L, Math.max(worst, System.nanoTime() - started));
        }
        return worst;
    }
}
