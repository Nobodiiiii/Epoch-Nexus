package com.nobodiiiii.nexus;

import com.mojang.blaze3d.matrix.MatrixStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.util.text.TranslationTextComponent;

/** Bind the shared Java 8 panel to the pose stack and the native widget list. */
abstract class PanelScreen extends Screen {
    protected Minecraft mc;
    MatrixStack pose;
    final Widgets buttonList = new Widgets();
    final class Widgets {
        void clear() { buttons.clear(); children.clear(); }
        void add(LegacyButton button) { addButton(button); }
    }
    PanelScreen() { super(new TranslationTextComponent("epoch_nexus.gui.title")); }
    protected abstract void actionPerformed(LegacyButton button);
    public abstract void initGui();
    public abstract void updateScreen();
    public abstract boolean doesGuiPauseGame();
    @Override protected void init() { mc = minecraft; initGui(); }
    @Override public void tick() { updateScreen(); }
    @Override public boolean isPauseScreen() { return doesGuiPauseGame(); }
    @Override public void render(MatrixStack stack, int x, int y, float partial) {
        pose = stack;
        try { drawScreen(x,y,partial); }
        finally { pose = null; }
    }
    public void drawScreen(int x, int y, float partial) { super.render(pose,x,y,partial); }
    void drawDefaultBackground() { renderBackground(pose); }
    void drawRect(int x, int y, int right, int bottom, int color) { fill(pose,x,y,right,bottom,color); }
    void drawCenteredString(FontRenderer font, String value, int x, int y, int color) {
        drawCenteredString(pose,font,value,x,y,color);
    }
    protected void keyTyped(char key,int code) { if (code==1) onClose(); }
    @Override public boolean keyPressed(int key,int scan,int modifiers) {
        if (key!=org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE) return super.keyPressed(key,scan,modifiers);
        keyTyped((char)0,1);
        return true;
    }
    @Override public boolean mouseClicked(double x, double y, int button) {
        mouseClicked((int)x,(int)y,button);
        return true;
    }
    protected void mouseClicked(int x, int y, int button) { super.mouseClicked(x,y,button); }
}
