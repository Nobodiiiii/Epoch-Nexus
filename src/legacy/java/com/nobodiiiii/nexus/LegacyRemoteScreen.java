package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZonePlayGate.Screen;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind;
import net.minecraft.client.gui.GuiScreen;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

/** Cursor surface only. The real screen and menu still belong to the other native client. */
final class LegacyRemoteScreen extends GuiScreen {
    final Screen binding;
    final long geometry;
    final LoopbackHub.Lease lease;
    final ZoneMenuRelay relay;
    private double x = .5, y = .5;

    LegacyRemoteScreen(Screen binding, long geometry, LoopbackHub.Lease lease) {
        this.binding = binding;
        this.geometry = geometry;
        this.lease = lease;
        relay = new ZoneMenuRelay(binding,geometry,lease);
    }

    @Override public boolean doesGuiPauseGame() { return false; }
    @Override public void drawScreen(int x, int y, float partial) {}
    @Override public void updateScreen() { if (current()) relay.flush(); }

    static int modifiers() {
        return (Keyboard.isKeyDown(42) || Keyboard.isKeyDown(54) ? 1 : 0)
            | (Keyboard.isKeyDown(29) || Keyboard.isKeyDown(157) ? 2 : 0)
            | (Keyboard.isKeyDown(56) || Keyboard.isKeyDown(184) ? 4 : 0);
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

    @Override public void handleMouseInput() {
        x = ZoneInteractionRules.normalize(Mouse.getEventX()+.5,mc.displayWidth);
        y = ZoneInteractionRules.normalize(mc.displayHeight-Mouse.getEventY()-.5,mc.displayHeight);
        int button = Mouse.getEventButton();
        int wheel = Mouse.getEventDWheel();
        if (button>=0 && !Mouse.getEventButtonState() && button-100==mc.gameSettings.keyBindUseItem.getKeyCode()
                && ZoneHeldUse.screenRelease(binding.id().interaction(),binding.menu())) event(Kind.USE_RELEASE,0,0,0,0);
        else if (button >= 0) event(Kind.BUTTON,button,0,Mouse.getEventButtonState() ? 1 : 0,0);
        else if (wheel != 0) event(Kind.SCROLL,0,0,0,Math.max(-100,Math.min(100,wheel/120.0)));
        else event(Kind.MOVE,0,0,0,0);
    }

    @Override public void handleKeyboardInput() {
        int code = Keyboard.getEventKey();
        boolean pressed = Keyboard.getEventKeyState();
        boolean close = code == mc.gameSettings.keyBindInventory.getKeyCode();
        int action = !pressed ? 0 : Keyboard.isRepeatEvent() ? 2 : 1;
        if (action == 2 && (close || code == Keyboard.KEY_ESCAPE)) return;
        if (!pressed && code!=0 && code==mc.gameSettings.keyBindUseItem.getKeyCode()
                && ZoneHeldUse.screenRelease(binding.id().interaction(),binding.menu())) event(Kind.USE_RELEASE,0,0,0,0);
        else if (code != 0) event(close && pressed ? Kind.CLOSE : Kind.KEY,LegacyKeys.glfw(code),LegacyKeys.scan(code),action,0);
        char c = Keyboard.getEventCharacter();
        if (pressed && !Character.isISOControl(c)) event(Kind.CHARACTER,c,0,0,0);
    }

    @Override public void onGuiClosed() {
        event(Kind.BLUR,0,0,0,0);
        relay.clear();
    }
}
