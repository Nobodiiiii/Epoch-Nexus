package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.world.level.block.state.BlockState;
import java.util.UUID;

final class ZoneTunerPlatform extends ZoneTunerScreen {
    ZoneTunerPlatform(ZoneBounds bounds, boolean chunk, UUID existing, ChunkKey clicked) {
        super(bounds, chunk, existing, clicked);
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double amount) {
        return wheel(x,y,amount) || super.mouseScrolled(x,y,horizontal,amount);
    }

    static boolean replaceable(BlockState state) { return state.canBeReplaced(); }
}
