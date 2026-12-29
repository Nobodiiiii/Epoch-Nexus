package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.util.text.StringTextComponent;
import com.mojang.blaze3d.matrix.MatrixStack;

final class LegacyRemoteScreen extends Screen {
    final com.nobodiiiii.nexus.zone.ZonePlayGate.Screen binding;
    final long geometry;
    final LoopbackHub.Lease lease;
    final ZoneMenuRelay relay;
    private double x = .5, y = .5;

    LegacyRemoteScreen(com.nobodiiiii.nexus.zone.ZonePlayGate.Screen binding, long geometry, LoopbackHub.Lease lease) {
        super(new StringTextComponent("Epoch Nexus"));
        this.binding = binding;
        this.geometry = geometry;
        this.lease = lease;
        relay = new ZoneMenuRelay(binding,geometry,lease);
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void render(MatrixStack stack, int x, int y, float partial) {}
    @Override public void tick() { if (current()) relay.flush(); }
    static int modifiers() {
        return (hasShiftDown() ? 1 : 0) | (hasControlDown() ? 2 : 0) | (hasAltDown() ? 4 : 0);
    }

    private void event(Kind kind, int code, int scan, int action, double amount) {
        if (current()) relay.event(kind,x,y,amount,code,scan,action,modifiers());
    }

    private boolean current() {
        ZoneFrameSync frames = ZoneRenderSession.frames();
        ZoneFrameSync.Config config = frames == null ? null : frames.config();
        if (config == null || lease != frames.connectedLease() || !frames.ownsAuthority(config)
            || config.epoch() != binding.id().epoch() || config.uiEpoch() != geometry) {
            relay.clear();
            return false;
        }
        return true;
    }

    private void pointer(double px, double py) {
        x = ZoneInteractionRules.normalize(px,width);
        y = ZoneInteractionRules.normalize(py,height);
    }
    @Override public void mouseMoved(double px, double py) { pointer(px,py); event(Kind.MOVE,0,0,0,0); }
    @Override public boolean mouseClicked(double px, double py, int button) {
        pointer(px,py); event(Kind.BUTTON,button,0,1,0); return true;
    }
    @Override public boolean mouseReleased(double px, double py, int button) {
        pointer(px,py);
        if (minecraft.options.keyUse.matchesMouse(button) && ZoneHeldUse.screenRelease(binding.id().interaction(),binding.menu()))
            event(Kind.USE_RELEASE,0,0,0,0);
        else event(Kind.BUTTON,button,0,0,0);
        return true;
    }
    @Override public boolean mouseScrolled(double px, double py, double amount) {
        pointer(px,py); event(Kind.SCROLL,0,0,0,Math.max(-100,Math.min(100,amount))); return true;
    }
    @Override public boolean keyPressed(int key, int scan, int mods) {
        event(minecraft.options.keyInventory.matches(key,scan) ? Kind.CLOSE : Kind.KEY,key,scan,1,0);
        return true;
    }
    @Override public boolean keyReleased(int key, int scan, int mods) {
        if (minecraft.options.keyUse.matches(key,scan) && ZoneHeldUse.screenRelease(binding.id().interaction(),binding.menu()))
            event(Kind.USE_RELEASE,0,0,0,0);
        else event(Kind.KEY,key,scan,0,0);
        return true;
    }
    @Override public boolean charTyped(char c, int mods) { event(Kind.CHARACTER,c,0,0,0); return true; }
    @Override public void removed() { event(Kind.BLUR,0,0,0,0); relay.clear(); }
}
