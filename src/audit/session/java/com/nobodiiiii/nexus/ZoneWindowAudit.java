package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowInfo;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderLayout;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;

import static com.nobodiiiii.nexus.ZoneWindowHandoff.*;

/** Replay the two windows' presentation decisions without touching a desktop. */
public final class ZoneWindowAudit {
    private static UiGeometry size(int w, int h) {
        return new UiGeometry(w,h,w,h,w,h,w,h,w,h,1,1,2,w/2,h/2);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        var mouse = new MouseCapture();
        int[] calls = {0};
        java.util.function.BooleanSupplier delayedFocus = () -> ++calls[0] >= 3;
        mouse.begin(4, 0);
        for (int frame = 0; frame < 6; frame++) mouse.poll(4, true, frame * 16_000_000L, delayedFocus);
        check(calls[0] == 3, "Native mouse capture must survive delayed activation and stop on success");
        mouse.begin(5, 0);
        mouse.poll(5, false, 1, delayedFocus);
        mouse.poll(5, true, 2, delayedFocus);
        mouse.begin(6, 0);
        mouse.poll(7, true, 1, delayedFocus);
        mouse.begin(8, 0);
        mouse.poll(8, true, 2_000_000_000L, delayedFocus);
        check(calls[0] == 3, "Blur, ownership changes and timeout must cancel a pending mouse grab");
        // The donor can render several observer frames before the first landing swap.
        check(holdSwap(true,true,false,true,false), "Observer before ownership update leaked to the display");
        check(holdSwap(true,false,true,true,true), "Ownership changed after the old player view was drawn");
        check(holdSwap(true,false,false,true,false), "Observer clear replaced the last visible world");
        check(!holdSwap(false,false,false,true,false), "The outgoing window did not resume after focus passed");
        check(!holdSwap(false,true,true,false,false), "Covered window cannot process a pending resize");
        check(holdSwap(false,true,true,true,false), "Incoming overlay or missing donor presented");
        check(!holdSwap(false,true,true,true,true), "Complete landing frame was held");
        check(!holdSwap(true,true,true,true,false), "Normal native menus must still swap");

        var full = size(3840,2160);
        var config = new ZoneFrameSync.Config(new RenderLayout(9,1,3840,2160),
            new ZoneBounds(0,1,0,1,-64,320),4,1,full,1,0);
        var saved = new Restore(-1460,100,1280,720,false);
        var rear = new WindowInfo(11,41,1,-3840,0,0,2160);
        var front = new WindowInfo(11,41,5,-3840,0,0,2160);
        var before = new Status(rear,full,false,-1,-1,-1,null,null,saved,null);
        check(stableBuffer(before,front,full), "Focus alone invalidated the frame");
        check(!stableBuffer(null,front,full), "Unobserved drawable was ready");
        check(!stableBuffer(before,front,size(3840,2000)), "Windowed frame used for fullscreen");
        check(!stableBuffer(before,new WindowInfo(11,41,1,0,0,3840,2160),full), "Monitor changed mid-swap");
        check(!stableBuffer(before,new WindowInfo(12,41,1,-3840,0,0,2160),full), "Recreated window kept a frame");
        for (int flags : new int[]{0,3}) {
            var unavailable = new WindowInfo(11,41,flags,-3840,0,0,2160);
            var stale = new Status(unavailable,full,false,-1,4,9,null,null,saved,null);
            check(!stableBuffer(before,unavailable,full) && !stableBuffer(stale,rear,full),
                "Restored window inherited an earlier swap");
            check(!mayOffer(stale,config,true), "Granted focus to a hidden or minimized target");
        }
        var view = new ViewOptions(91.75, true, .35);
        var ready = new Status(front,full,true,4,4,9,null,null,saved,view);
        var received = Status.read(new com.google.gson.Gson().toJsonTree(ready).getAsJsonObject());
        class Client implements ViewAccess {
            ViewOptions live = new ViewOptions(70, false, 0);
            public ViewOptions viewOptions() { return live; }
            public void applyViewOptions(ViewOptions next) {
                live = new ViewOptions(Math.round(next.fov()), next.bobView(), next.fovEffectScale());
            }
        }
        var client = new Client();
        var incoming = new ZoneFrameSync.Config(config.layout(),config.bounds(),5,0,full,1,0);
        var later = new ZoneFrameSync.Config(config.layout(),config.bounds(),7,0,full,1,0);
        try (var sync = new ZoneFrameSync(null)) {
            var handoff = new ZoneWindowHandoff(sync, false);
            var primary = new ZoneWindowHandoff(sync, true);
            check(!handoff.blocksInput(), "An inactive main session blocked local input");
            sync.configure(config.layout(), config.bounds(), config.epoch(), true, full, 1, 0);
            check(handoff.blocksInput() && !primary.blocksInput(), "Only the rear window should reject input");
            sync.configure(incoming.layout(), incoming.bounds(), incoming.epoch(), false, full, 1, 0);
            check(handoff.blocksInput(), "Authority alone must not unlock a pending landing");
            sync.clear();
            check(!handoff.blocksInput(), "A detached main window stayed locked");
            check(!handoff.prepareView(config, received, client) && !handoff.prepareView(later, received, client)
                    && !handoff.prepareView(incoming, before, client)
                    && !new ZoneWindowHandoff(sync, true).prepareView(incoming, received, client),
                "A stale or background window replaced the active player's preferences");
            check(handoff.prepareView(incoming, received, client) && client.live.equals(new ViewOptions(92, true, .35))
                    && handoff.currentView(client).equals(view), "Rounded FOV replaced the original preference");
            client.live = new ViewOptions(84, false, 0);
            check(!handoff.prepareView(incoming, received, client) && handoff.currentView(client).equals(client.live)
                    && handoff.scaleFov(1.2f) == 1f, "Repeated frame overwrote local edits on the return trip");
        }
        var old = new ViewOptions(91.75, true, 1);
        check(old.retainPrecision(view, old).equals(view), "A client without a slider discarded the FOV effect scale");
        check(old.scaleFov(1.2f) == 1.2f && Math.abs(view.scaleFov(1.2f) - 1.07f) < .00001f,
            "Legacy movement zoom ignored the inherited scale");
        check(Status.focused(ready,config) && mayPark(ready,config,false,false,rear), "Verified replacement rejected");
        var resized = new ZoneFrameSync.Config(new RenderLayout(10,1,3840,2160),config.bounds(),4,1,full,1,0);
        check(!Status.focused(ready,resized) && !mayPark(ready,resized,false,false,rear),
            "Resource change reused old fullscreen readiness");
        System.out.println("PASS view options, fullscreen handoff, observer holds, delayed swap, restore and monitor changes");
    }
}
