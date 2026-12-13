package com.nobodiiiii.nexus;

import net.minecraft.world.item.Item;

final class ZoneTuner extends Item {
    enum Mode { CHUNK, AREA }
    final Mode mode;

    ZoneTuner(Properties properties, Mode mode) {
        super(properties);
        this.mode = mode;
    }
}
