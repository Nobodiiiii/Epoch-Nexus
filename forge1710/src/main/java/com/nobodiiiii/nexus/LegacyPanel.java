package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneTunerPlan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.EnumChatFormatting;
import org.lwjgl.input.Mouse;

import java.util.List;

/** Forge 1.7.10 native controls and rendering for the common zone menu. */
final class LegacyPanel extends GuiScreen implements PanelCanvas {
    private final LegacyRuntime runtime;
    private final ZoneMenu panel;
    private final PanelSprites sprites = new PanelSprites();

    LegacyPanel(LegacyRuntime runtime, ZoneBounds draft, ZoneTunerPlan plan, boolean inventory) {
        this.runtime = runtime;
        panel = new ZoneMenu(inventory ? ZoneMenu.Page.PLAYERS : ZoneMenu.Page.GRID, draft, plan, I18n::format) {
            @Override boolean current() { return runtime.mc.currentScreen == LegacyPanel.this; }
            @Override void close() { if (current()) runtime.mc.displayGuiScreen(null); }
            @Override List<String> items() { return LegacyItems.stored(LegacyBindings.clientPlayer(runtime.mc).inventory); }
            @Override ZoneCreation creation() { return runtime.input.creation(); }
            @Override ZonePanelService.Endpoint endpoint() {
                EntityPlayer player = LegacyBindings.clientPlayer(runtime.mc);
                return player == null || !runtime.input.eligible() ? null :
                    ZonePanelService.Endpoint.capture(runtime.home,player.getUniqueID());
            }
            @Override void switchTo(InventoryTarget target) { runtime.input.select(target); }
        };
    }

    LegacyPanel stored() {
        panel.select(ZoneMenu.Page.STORED);
        return this;
    }

    @Override public boolean doesGuiPauseGame() { return false; }

    @Override public void initGui() {
        updateScreen();
        refresh(true);
    }

    @Override public void updateScreen() {
        EntityPlayer player = LegacyBindings.clientPlayer(mc);
        if (player != null) panel.position((int)Math.floor(player.posX) >> 4, (int)Math.floor(player.posZ) >> 4, player.rotationYaw);
        panel.tick(runtime.home, runtime.input.eligible() ? "" :
            runtime.published() || runtime.server == null ? "epoch_nexus.gui.singleplayer" : "epoch_nexus.gui.overworld");
    }

    private static final class Control extends GuiButton {
        final String tooltip;

        Control(int id, ZoneMenu.Slot slot, FontRenderer font) {
            super(id, slot.x(), slot.y(), slot.width(), slot.height(), slot.label());
            // GuiButton draws two equal halves of a 200 x 20 texture and never clips text.
            width = Math.min(200, width) & ~1;
            xPosition += (slot.width() - width) / 2;
            enabled = slot.enabled();
            tooltip = font.getStringWidth(displayString) > width - 6 ? displayString : null;
            if (tooltip != null)
                displayString = font.trimStringToWidth(tooltip, width - 6 - font.getStringWidth("…")) + "…";
            if (slot.kind() == ZoneMenu.Kind.SELECTED_TAB) displayString = EnumChatFormatting.UNDERLINE + displayString;
        }
    }

    // GuiScreen uses the same list for input and drawing. The map already draws each cell.
    private static final class MapCell extends GuiButton {
        MapCell(int id, ZoneMenu.Slot slot) {
            super(id, slot.x(), slot.y(), slot.width(), slot.height(), slot.label());
            enabled = slot.enabled();
        }
        @Override public void drawButton(Minecraft client, int mx, int my) {}
    }

    private void refresh(boolean init) {
        if (!panel.refresh(width,height,init)) return;
        buttonList.clear();
        List<ZoneMenu.Slot> slots = panel.menu.slots;
        FontRenderer font = LegacyActions.font(mc);
        for (int i = 0; i < slots.size(); i++) {
            ZoneMenu.Slot slot = slots.get(i);
            buttonList.add(slot.kind() == ZoneMenu.Kind.MAP_CELL ? new MapCell(i, slot) : new Control(i, slot, font));
        }
    }

    @Override protected void actionPerformed(GuiButton button) {
        if (button instanceof Control || button instanceof MapCell) panel.click(button.id);
    }

    @Override protected void keyTyped(char key, int code) {
        if (code != 1 || !panel.back()) super.keyTyped(key,code);
    }

    @Override protected void mouseClicked(int x, int y, int button) {
        if (!panel.map.press(panel.menu.grid,x,y,button)) super.mouseClicked(x,y,button);
    }

    @Override protected void mouseMovedOrUp(int x, int y, int button) {
        panel.map.release();
        super.mouseMovedOrUp(x,y,button);
    }

    @Override protected void mouseClickMove(int x, int y, int button, long elapsed) {
        if (!panel.drag(x,y)) super.mouseClickMove(x,y,button,elapsed);
    }

    @Override public void handleMouseInput() {
        int delta = Mouse.getEventDWheel();
        if (delta != 0 && panel.wheel(Mouse.getEventX()*width/mc.displayWidth,
            height - Mouse.getEventY()*height/mc.displayHeight - 1, delta)) return;
        super.handleMouseInput();
    }

    @Override public void onGuiClosed() {
        panel.map.close();
        sprites.close();
        super.onGuiClosed();
    }

    public void fill(int x, int y, int r, int b, int color) { drawRect(x,y,r,b,color); }
    public void text(String text, int x, int y, int width, int color) {
        if (width <= 0 || text.isEmpty()) return;
        FontRenderer font = LegacyActions.font(mc);
        if (font.getStringWidth(text) > width)
            text = font.trimStringToWidth(text,Math.max(0,width - font.getStringWidth("…"))) + "…";
        drawCenteredString(font,text,x,y,color);
    }
    public void icon(String key, int x, int y, int size) { sprites.icon(key,x,y,size); }
    public void map(int[] pixels, int x, int y, int size, int chunks) { sprites.map(pixels,x,y,size,chunks); }

    @Override public void drawScreen(int x, int y, float partial) {
        drawDefaultBackground();
        refresh(false);
        panel.draw(this,x,y,-1);
        super.drawScreen(x,y,partial);
        for (Object value : buttonList) {
            GuiButton button=(GuiButton)value;
            if (button instanceof Control && button.visible && button.func_146115_a()) {
                String tooltip = ((Control)button).tooltip;
                if (tooltip != null) drawHoveringText(java.util.Collections.singletonList(tooltip),x,y,LegacyActions.font(mc));
                break;
            }
        }
    }
}
