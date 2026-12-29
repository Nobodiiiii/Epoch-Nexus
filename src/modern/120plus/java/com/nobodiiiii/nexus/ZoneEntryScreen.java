package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AutoRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

/** Let vanilla finish receiving spawn packets before taking over the screen. */
final class ZoneEntryScreen extends NativeScreen {
    private ZoneEntryScreen() {
        super(Component.translatable("epoch_nexus.gui.entry_title",ZoneEntry.version()));
    }

    static void showIfWaiting(Minecraft client) {
        if (ZoneEntry.waiting(client.getSingleplayerServer()) && !AutoRuntime.managed()
                && client.level!=null && client.player!=null && client.screen==null)
            client.setScreen(new ZoneEntryScreen());
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { Nexus.leaveWorld(); }

    @Override protected void init() {
        addRenderableWidget(Button.builder(Component.translatable("epoch_nexus.gui.entry_exit"),button -> onClose())
            .bounds(width/2-100,height/2+32,200,20).build());
    }

    @Override public void tick() {
        if (!ZoneEntry.waiting(minecraft.getSingleplayerServer()) && minecraft.screen==this)
            minecraft.setScreen(null);
    }

    @Override void drawContent(GuiGraphics gui,int x,int y) {
        gui.drawCenteredString(font,title,width/2,height/2-36,0xffffff);
        String issue=ZoneEntry.issue();
        var text=issue.isEmpty() ? Component.translatable("epoch_nexus.gui.entry_hint")
            : issue.startsWith("epoch_nexus.") ? Component.translatable(issue) : Component.literal(issue);
        int line=height/2-12;
        for (var part:font.split(text,Math.max(1,width-32))) {
            if (line>height/2+12) break;
            gui.drawCenteredString(font,part,width/2,line,issue.isEmpty() ? 0xbfbfbf : 0xffbb66);
            line+=11;
        }
    }
}
