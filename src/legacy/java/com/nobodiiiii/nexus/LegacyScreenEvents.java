package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Event;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

/**
 * A client-thread view of one authenticated game event. The normal GuiScreen entrypoints, including
 * their Forge and mod overrides, read these values. No native input queue or OS device is written.
 */
public final class LegacyScreenEvents {
    private static final ThreadLocal<LegacyScreenEvents> ACTIVE = new ThreadLocal<>();
    private final GuiScreen screen;
    private final Minecraft mc;
    private final boolean[] down = new boolean[256];
    private int x, y, dx, dy, buttons, modifiers;
    private Event event;
    private int key, button = -1;
    private char typed;

    LegacyScreenEvents(Minecraft mc, GuiScreen screen) {
        this.screen = screen;
        this.mc = mc;
        x = mc.displayWidth / 2;
        y = mc.displayHeight / 2;
        ACTIVE.set(this);
    }

    void detach() { if (ACTIVE.get() == this) ACTIVE.remove(); }

    private static LegacyScreenEvents view() {
        LegacyScreenEvents current = ACTIVE.get();
        return current != null && current.mc.currentScreen == current.screen ? current : null;
    }

    public static boolean routed() { return view() != null; }
    public static int getX() { LegacyScreenEvents v = view(); return v == null ? Mouse.getX() : v.x; }
    public static int getY() { LegacyScreenEvents v = view(); return v == null ? Mouse.getY() : v.y; }
    public static int getEventX() { LegacyScreenEvents v = view(); return v == null ? Mouse.getEventX() : v.x; }
    public static int getEventY() { LegacyScreenEvents v = view(); return v == null ? Mouse.getEventY() : v.y; }
    public static int getEventDX() { LegacyScreenEvents v = view(); return v == null ? Mouse.getEventDX() : v.dx; }
    public static int getEventDY() { LegacyScreenEvents v = view(); return v == null ? Mouse.getEventDY() : v.dy; }
    public static int getEventButton() { LegacyScreenEvents v = view(); return v == null ? Mouse.getEventButton() : v.button; }
    public static boolean getEventButtonState() {
        LegacyScreenEvents v = view();
        return v == null ? Mouse.getEventButtonState() : v.button >= 0 && (v.buttons & (1 << v.button)) != 0;
    }
    public static boolean isButtonDown(int i) {
        LegacyScreenEvents v = view();
        return v == null ? Mouse.isButtonDown(i) : i >= 0 && i < 8 && (v.buttons & 1 << i) != 0;
    }
    public static int getEventDWheel() {
        LegacyScreenEvents v = view();
        return v == null ? Mouse.getEventDWheel() : v.event == null ? 0 : (int)Math.round(v.event.scroll()*120);
    }
    public static int getEventKey() { LegacyScreenEvents v = view(); return v == null ? Keyboard.getEventKey() : v.key; }
    public static char getEventCharacter() { LegacyScreenEvents v = view(); return v == null ? Keyboard.getEventCharacter() : v.typed; }
    public static boolean getEventKeyState() {
        LegacyScreenEvents v = view();
        return v == null ? Keyboard.getEventKeyState() : v.event != null && (v.event.action() != 0 || v.typed != 0);
    }
    public static boolean isRepeatEvent() {
        LegacyScreenEvents v = view();
        return v == null ? Keyboard.isRepeatEvent() : v.event != null && v.event.action() == 2;
    }
    public static boolean isKeyDown(int code) {
        LegacyScreenEvents v = view();
        int held=v==null ? ZoneHeldUse.modifiers() : v.modifiers;
        if (held<0) return Keyboard.isKeyDown(code);
        switch (code) {
            case Keyboard.KEY_LSHIFT: case Keyboard.KEY_RSHIFT: return (held & 1) != 0;
            case Keyboard.KEY_LCONTROL: case Keyboard.KEY_RCONTROL: return (held & 2) != 0;
            case Keyboard.KEY_LMENU: case Keyboard.KEY_RMENU: return (held & 4) != 0;
            default: return v==null ? Keyboard.isKeyDown(code) : code>=0 && code<v.down.length && v.down[code];
        }
    }

    /** The key can come up between opening the native screen and advertising it. */
    static void releaseUse(Minecraft mc,int code) {
        LegacyScreenEvents previous=ACTIVE.get();
        LegacyScreenEvents current=view();
        if (current==null) current=new LegacyScreenEvents(mc,mc.currentScreen);
        try {
            if (code<0 && code>=-100) {
                current.button=code+100;
                current.buttons&=~(1<<current.button);
                current.screen.handleMouseInput();
            } else if (code>0) {
                current.key=code;
                if (code<current.down.length) current.down[code]=false;
                current.screen.handleKeyboardInput();
            }
        } catch (Exception failed) {
            if (failed instanceof java.io.IOException) throw new java.io.UncheckedIOException((java.io.IOException)failed);
            if (failed instanceof RuntimeException) throw (RuntimeException)failed;
            throw new RuntimeException(failed);
        } finally {
            current.button=-1;
            current.key=0;
            if (current!=previous && ACTIVE.get()==current) {
                if (previous==null) current.detach();
                else ACTIVE.set(previous);
            }
        }
    }

    void dispatch(Event input) throws Exception {
        if (view() != this) return;
        int nx = (int)ZoneInteractionRules.scale(input.x(),mc.displayWidth);
        int ny = mc.displayHeight - 1 - (int)ZoneInteractionRules.scale(input.y(),mc.displayHeight);
        dx = nx-x; dy = ny-y;
        x = nx; y = ny;
        modifiers = input.modifiers();
        event = input;
        try {
            switch (input.kind()) {
                case USE_RELEASE:
                    ZoneHeldUse.releaseScreen();
                    break;
                case MOVE:
                case SCROLL:
                    screen.handleMouseInput();
                    break;
                case BUTTON:
                    if (input.code() < 0 || input.code() >= 8) return;
                    button = input.code();
                    if (input.action() != 0) buttons |= 1 << button;
                    else if ((buttons & (1 << button)) == 0) return;
                    else buttons &= ~(1 << button);
                    if (!LegacyNexus.InventoryEvents.cursorClick(screen)) screen.handleMouseInput();
                    break;
                case KEY:
                case CLOSE:
                    key = LegacyKeys.key(input.code(),input.scan());
                    if (key != 0) {
                        down[key] = input.action() != 0;
                        screen.handleKeyboardInput();
                    }
                    if (input.kind() == Kind.CLOSE && view() == this && key != mc.gameSettings.keyBindInventory.getKeyCode())
                        LegacyBindings.clientPlayer(mc).closeScreen();
                    break;
                case CHARACTER:
                    if (!Character.isValidCodePoint(input.code()) || Character.isISOControl(input.code())) break;
                    for (char c : Character.toChars(input.code())) {
                        if (view() != this) break;
                        typed = c;
                        screen.handleKeyboardInput();
                    }
                    break;
                case BLUR:
                    java.util.Arrays.fill(down,false);
                    for (button=0; button<8 && view() == this; button++) if ((buttons & (1 << button)) != 0) {
                        buttons &= ~(1 << button);
                        if (!LegacyNexus.InventoryEvents.cursorClick(screen)) screen.handleMouseInput();
                    }
                    buttons = modifiers = 0;
                    break;
                default: break;
            }
        } finally {
            button = -1;
            key = typed = 0;
            event = null;
        }
    }
}
