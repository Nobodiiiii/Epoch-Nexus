package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;

/** Exercise real frame control, menu priority, GL transfer and display-only slot restoration. */
final class HotbarAudit extends ZoneHotbarPass<Integer> {
    private final List<Integer> slots = new ArrayList<>(Collections.nCopies(9, 0));
    private int slot;
    @Override int selected() { return slot; }
    @Override void select(int value) { slot = value; }
    @Override Integer get(int i) { return slots.get(i); }
    @Override void set(int i, Integer value) { slots.set(i, value); }
    @Override Integer copy(Integer value) { return value; }
    @Override boolean same(Integer a, Integer b) { return a.equals(b); }
    @Override String encode(List<Integer> items) { return items.get(5) + "," + items.get(8); }
    @Override List<Integer> decode(String payload) {
        List<Integer> result = new ArrayList<>(Collections.nCopies(9, 0));
        String[] counts = payload.split(",");
        result.set(5, Integer.valueOf(counts[0]));
        result.set(8, Integer.valueOf(counts[1]));
        return result;
    }

    void exchange(boolean guest, ZoneSessionState session, ZoneFrameSync sync, ZoneGpuFrames gpu, int target, FloatBuffer pixels,
                  ZoneBounds region, int w, int h) throws Exception {
        ZoneFrameWire.UiGeometry geometry = new ZoneFrameWire.UiGeometry(w,h,w,h,w,h,w,h,w,h,1,1,1,w,h);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        int stage = 0;
        if (!guest) { select(5); set(5, 64); set(8, 32); }
        while (System.nanoTime() < until) {
            if (!guest) {
                session.configure(region, 1, false, 1, 1);
                sync.configure(new ZoneFrameWire.RenderLayout(1,1,w,h),region,1,false,geometry,1,gpu.backend(w,h));
            }
            ZoneFrameSync.Config config = sync.config();
            ZoneSessionState.State state = session.current();
            if (config == null || state == null) { Thread.sleep(5); continue; }
            int menu = stage == 3 ? 17 : 0;
            int revision = prepare(sync, config, !guest && stage < 3, menu);
            gpu.configure(w,h,1,1,1,1,7,true,revision,!guest);
            glBindFramebuffer(GL_FRAMEBUFFER, target);
            if (guest) {
                int[] holder = {target};
                if (begin(w,h,false,() -> holder[0], id -> holder[0] = id)) {
                    glClearColor(slot / 8f, get(slot) / 64f, 0, 1);
                    glClear(GL_COLOR_BUFFER_BIT);
                    end(true);
                    if (slot != 0 || get(5) != 0 || get(8) != 0 || holder[0] != target)
                        throw new AssertionError("Observer inventory or framebuffer changed");
                    stage = 1;
                }
                ZoneSessionState.PlayerPose done = session.peerPose(state);
                if (stage == 1 && revision == 0 && done != null && done.x() == 25) return;
            } else if (stage == 3) {
                if (revision != menu || paint(target)) throw new AssertionError("Menu did not replace hotbar");
                session.publishPose(state, 25, 0, 0, 0, 0, 0);
                Thread.sleep(150);
                System.out.println("PASS native hotbar selection, count change, release and menu precedence");
                return;
            } else if (paint(target)) {
                glReadPixels(w / 2,h / 2,1,1,GL_RGBA,GL_FLOAT,pixels);
                if (Math.abs(pixels.get(0) - slot / 8f) > .01 || Math.abs(pixels.get(1) - get(slot) / 64f) > .01)
                    throw new AssertionError("Stale hotbar slot or count at stage " + stage);
                if (stage == 0) select(8);
                if (stage == 1) set(8, 31);
                stage++;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("Hotbar transfer stalled at " + stage + " " + gpu.diagnostics());
    }
}
