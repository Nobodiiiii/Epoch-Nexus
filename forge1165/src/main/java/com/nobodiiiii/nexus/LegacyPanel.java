package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneTunerPlan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.resources.I18n;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.text.TextFormatting;

import net.minecraft.util.text.StringTextComponent;
import com.mojang.blaze3d.matrix.MatrixStack;
import java.util.List;

/** Forge 1.16 native controls and rendering for the common zone menu. */
final class LegacyPanel extends PanelScreen implements PanelCanvas {
    private final LegacyRuntime runtime;
    private final ZoneMenu panel;
    private final PanelSprites sprites = new PanelSprites();

    LegacyPanel(LegacyRuntime runtime, ZoneBounds draft, ZoneTunerPlan plan, boolean inventory) {
        this.runtime = runtime;
        panel = new ZoneMenu(inventory ? ZoneMenu.Page.PLAYERS : ZoneMenu.Page.GRID, draft, plan, I18n::get) {
            @Override boolean current() { return runtime.mc.screen == LegacyPanel.this; }
            @Override void close() { if (current()) runtime.mc.setScreen(null); }
            @Override List<String> items() { return LegacyItems.stored(LegacyBindings.clientPlayer(runtime.mc).inventory); }
            @Override ZoneCreation creation() { return runtime.input.creation(); }
            @Override ZonePanelService.Endpoint endpoint() {
                PlayerEntity player = LegacyBindings.clientPlayer(runtime.mc);
                return player == null || !runtime.input.eligible() ? null :
                    ZonePanelService.Endpoint.capture(runtime.home,player.getUUID());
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
        PlayerEntity player = LegacyBindings.clientPlayer(mc);
        if (player != null) panel.position((int)Math.floor(player.getX()) >> 4, (int)Math.floor(player.getZ()) >> 4, player.yRot);
        panel.tick(runtime.home, runtime.input.eligible() ? "" :
            runtime.published() || runtime.server == null ? "epoch_nexus.gui.singleplayer" : "epoch_nexus.gui.overworld");
    }

    private static final class Control extends LegacyButton {
        final String tooltip;

        Control(int id, ZoneMenu.Slot slot, FontRenderer font) {
            super(id, slot.x(), slot.y(), slot.width(), slot.height(), slot.label());
            // LegacyButton draws two equal halves of a 200 x 20 texture and never clips text.
            width = Math.min(200, width) & ~1;
            x += (slot.width() - width) / 2;
            active = slot.enabled();
            String displayString=slot.label();
            tooltip = font.width(displayString) > width - 6 ? displayString : null;
            if (tooltip != null)
                displayString = font.plainSubstrByWidth(tooltip, width - 6 - font.width("…")) + "…";
            if (slot.kind() == ZoneMenu.Kind.SELECTED_TAB) displayString = TextFormatting.UNDERLINE + displayString;
            setMessage(new StringTextComponent(displayString));
        }
    }

    // PanelScreen uses the same list for input and drawing. The map already draws each cell.
    private static final class MapCell extends LegacyButton {
        MapCell(int id, ZoneMenu.Slot slot) {
            super(id, slot.x(), slot.y(), slot.width(), slot.height(), slot.label());
            active = slot.enabled();
        }
        @Override public void render(MatrixStack stack, int mx, int my, float partial) {}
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

    @Override protected void actionPerformed(LegacyButton button) {
        if (button instanceof Control || button instanceof MapCell) panel.click(button.id);
    }

    @Override protected void keyTyped(char key, int code) {
        if (code != 1 || !panel.back()) super.keyTyped(key,code);
    }

    @Override protected void mouseClicked(int x, int y, int button) {
        if (!panel.map.press(panel.menu.grid,x,y,button)) super.mouseClicked(x,y,button);
    }

    @Override public boolean mouseReleased(double x,double y,int button) {
        panel.map.release();
        return super.mouseReleased(x,y,button);
    }
    @Override public boolean mouseDragged(double x,double y,int button,double dx,double dy) {
        return panel.drag((int)x,(int)y) || super.mouseDragged(x,y,button,dx,dy);
    }
    @Override public boolean mouseScrolled(double x,double y,double amount) {
        return panel.wheel((int)x,(int)y,(int)Math.round(120*amount)) || super.mouseScrolled(x,y,amount);
    }
    @Override public void removed() {
        panel.map.close();
        sprites.close();
        super.removed();
    }

    public void fill(int x, int y, int r, int b, int color) { drawRect(x,y,r,b,color); }
    public void text(String text, int x, int y, int width, int color) {
        if (width <= 0 || text.isEmpty()) return;
        FontRenderer font = LegacyActions.font(mc);
        if (font.width(text) > width)
            text = font.plainSubstrByWidth(text,Math.max(0,width - font.width("…"))) + "…";
        drawCenteredString(font,text,x,y,color);
    }
    public void icon(String key, int x, int y, int size) { sprites.icon(key,x,y,size); }
    public void map(int[] pixels, int x, int y, int size, int chunks) { sprites.map(pose,pixels,x,y,size,chunks); }

    @Override public void drawScreen(int x, int y, float partial) {
        drawDefaultBackground();
        refresh(false);
        panel.draw(this,x,y,-1);
        super.drawScreen(x,y,partial);
        for (net.minecraft.client.gui.widget.Widget button : buttons) {
            if (button instanceof Control && button.visible && button.isMouseOver(x,y)) {
                String tooltip = ((Control)button).tooltip;
                if (tooltip != null) renderTooltip(pose,new StringTextComponent(tooltip),x,y);
                break;
            }
        }
    }
}
