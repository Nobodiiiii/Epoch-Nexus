package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Event;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screen.Screen;
import static org.lwjgl.glfw.GLFW.*;

/** The native screen consumes only the current lease's ordered input events. */
final class LegacyScreenEvents {
    private final Minecraft mc;
    private final Screen screen;
    private double lastX, lastY;
    private int buttons;
    private static int modifiers = -1;
    private static LegacyScreenEvents current;

    static void draw(Screen screen, com.mojang.blaze3d.matrix.MatrixStack poses, int x, int y, float partial) {
        LegacyScreenEvents owner = current;
        if (owner != null && owner.screen == screen) {
            x = (int)owner.lastX;
            y = (int)owner.lastY;
        }
        net.minecraftforge.client.ForgeHooksClient.drawScreen(screen,poses,x,y,partial);
    }

    LegacyScreenEvents(Minecraft mc, Screen screen) { this.mc = mc; this.screen = screen; }
    static boolean modifier(boolean original, int bit) {
        return modifiers < 0 ? original && !LegacyHooks.blocksInput() : (modifiers & bit) != 0;
    }
    static void releaseUse(Minecraft mc,net.minecraft.client.util.InputMappings.Input key) {
        if (mc.screen==null) return;
        int code=key.getValue();
        if (key.getType()==net.minecraft.client.util.InputMappings.Type.MOUSE) {
            double x=mc.mouseHandler.xpos()*mc.screen.width/mc.getWindow().getScreenWidth();
            double y=mc.mouseHandler.ypos()*mc.screen.height/mc.getWindow().getScreenHeight();
            mc.screen.mouseReleased(x,y,code);
        } else {
            boolean scan=key.getType()==net.minecraft.client.util.InputMappings.Type.SCANCODE;
            mc.screen.keyReleased(scan ? GLFW_KEY_UNKNOWN : code,scan ? code : glfwGetKeyScancode(code),
                LegacyRemoteScreen.modifiers());
        }
    }
    void detach() {
        if (current == this) current = null;
        if (mc.screen == screen) for (int i = 0; i <= GLFW_MOUSE_BUTTON_LAST; i++)
            if ((buttons & 1 << i) != 0 && !LegacyInventoryTab.release(screen,i)) screen.mouseReleased(lastX,lastY,i);
        buttons = 0;
    }
    void dispatch(Event event) {
        if (mc.screen != screen) return;
        double x = ZoneInteractionRules.scale(event.x(),screen.width), y = ZoneInteractionRules.scale(event.y(),screen.height);
        int key = event.code();
        current = this;
        modifiers = event.modifiers();
        try {
            switch (event.kind()) {
                case MOVE:
                    screen.mouseMoved(x,y);
                    for (int i = 0; i <= GLFW_MOUSE_BUTTON_LAST; i++) if ((buttons & 1 << i) != 0)
                        screen.mouseDragged(x,y,i,x-lastX,y-lastY);
                    break;
                case BUTTON:
                    if (key < 0 || key > GLFW_MOUSE_BUTTON_LAST) break;
                    if (event.action() == GLFW_PRESS) {
                        buttons |= 1 << key;
                        screen.mouseClicked(x,y,key);
                    } else if ((buttons & 1 << key) != 0) {
                        buttons &= ~(1 << key);
                        if (!LegacyInventoryTab.release(screen,key)) screen.mouseReleased(x,y,key);
                    }
                    break;
                case SCROLL: screen.mouseScrolled(x,y,event.scroll()); break;
                case KEY:
                    if (event.action() == GLFW_RELEASE) screen.keyReleased(key,event.scan(),modifiers);
                    else screen.keyPressed(key,event.scan(),modifiers);
                    break;
                case CLOSE:
                    if (!screen.keyPressed(key,event.scan(),modifiers)) screen.onClose();
                    break;
                case CHARACTER:
                    if (Character.isValidCodePoint(key) && !Character.isISOControl(key))
                        for (char c : Character.toChars(key)) screen.charTyped(c,modifiers);
                    break;
                case BLUR: detach(); break;
                case USE_RELEASE: ZoneHeldUse.releaseScreen(); break;
            }
        } finally { modifiers = -1; lastX = x; lastY = y; }
    }
}
