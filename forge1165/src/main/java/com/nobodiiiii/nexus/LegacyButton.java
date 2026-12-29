package com.nobodiiiii.nexus;

import net.minecraft.client.gui.widget.button.Button;
import net.minecraft.util.text.StringTextComponent;

class LegacyButton extends Button {
    final int id;
    LegacyButton(int id,int x,int y,String text) { this(id,x,y,200,20,text); }
    LegacyButton(int id, int x, int y, int width, int height, String text) {
        super(x,y,width,height,new StringTextComponent(text),button -> {
            LegacyRuntime current = LegacyRuntime.current;
            LegacyButton pressed = (LegacyButton)button;
            if (current.mc.screen instanceof PanelScreen)
                ((PanelScreen)current.mc.screen).actionPerformed(pressed);
            else current.input.inventoryButton(current.mc.screen,pressed);
        });
        this.id = id;
    }
}
