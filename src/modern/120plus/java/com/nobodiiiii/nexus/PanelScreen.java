package com.nobodiiiii.nexus;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

/** Keeps the game's focus, input routing and narration on the actual screen widgets. */
abstract class PanelScreen extends NativeScreen {
    private final NexusPanel panel;
    private final PanelSprites sprites = new PanelSprites();

    PanelScreen(Component title, NexusPanel panel) {
        super(title);
        this.panel = panel;
    }

    private final class Painter implements PanelCanvas {
        final GuiGraphics gui;
        Painter(GuiGraphics gui) { this.gui = gui; }

        public void fill(int x, int y, int r, int b, int color) { gui.fill(x,y,r,b,color); }
        public void text(String text, int x, int y, int width, int color) {
            if (width <= 0 || text.isEmpty()) return;
            if (font.width(text) > width)
                text = font.plainSubstrByWidth(text,Math.max(0,width - font.width("…"))) + "…";
            gui.drawCenteredString(font,text,x,y,color);
        }
        public void icon(String key,int x,int y,int size) { sprites.icon(gui,key,x,y,size); }
        public void map(int[] pixels,int x,int y,int size,int chunks) { sprites.map(gui,pixels,x,y,size,chunks); }
    }

    private final class MapCell extends Button {
        final int index;
        MapCell(int index, ZoneMenu.Slot s) {
            super(s.x(),s.y(),s.width(),s.height(),Component.literal(s.label()),b -> panel.click(index),DEFAULT_NARRATION);
            this.index = index;
            active = s.enabled();
        }

        // AbstractWidget.render updates hover narration. The terrain already covers this cell.
        @Override protected void renderWidget(GuiGraphics gui, int x, int y, float partial) {}
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void tick() { panel.update(this); }

    @Override protected void init() {
        panel.update(this);
        refresh(true);
    }

    private void refresh(boolean init) {
        if (!panel.refresh(width,height,init)) return;
        setFocused(null);
        clearWidgets();
        var slots = panel.menu.slots;
        for (int i = 0; i < slots.size(); i++) {
            var s = slots.get(i);
            if (s.kind() == ZoneMenu.Kind.MAP_CELL) {
                addRenderableWidget(new MapCell(i, s));
                continue;
            }
            int index = i;
            var label = Component.literal(s.label());
            if (s.kind() == ZoneMenu.Kind.SELECTED_TAB) label.withStyle(ChatFormatting.UNDERLINE);
            var button = Button.builder(label, b -> panel.click(index))
                .bounds(s.x(), s.y(), s.width(), s.height()).build();
            button.active = s.enabled();
            addRenderableWidget(button);
        }
    }

    @Override final void drawContent(GuiGraphics gui,int x,int y) {
        refresh(false);
        panel.draw(new Painter(gui),x,y,getFocused() instanceof MapCell c ? c.index : -1);
    }

    final boolean wheel(double x,double y,double amount) {
        return panel.wheel((int)x,(int)y,amount);
    }

    @Override public boolean mouseClicked(double x,double y,int button) {
        if (panel.map.press(panel.menu.grid,(int)x,(int)y,button)) return true;
        return super.mouseClicked(x,y,button);
    }

    @Override public boolean mouseDragged(double x,double y,int button,double dx,double dy) {
        return panel.drag((int)x,(int)y) || super.mouseDragged(x,y,button,dx,dy);
    }

    @Override public boolean mouseReleased(double x,double y,int button) {
        panel.map.release();
        return super.mouseReleased(x,y,button);
    }

    @Override public void onClose() { if (!panel.back()) super.onClose(); }

    @Override public void removed() {
        panel.map.close();
        sprites.close();
        super.removed();
    }
}
