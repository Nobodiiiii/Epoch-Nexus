package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import java.lang.reflect.Field;

/** Observe the original game mode's progress, including native hardness and tool changes. */
final class LegacyMining {
    private final Field active, stage;

    LegacyMining(Class<?> type) {
        active = NativeField.find("native digging",type,"isDestroyingBlock","field_73088_d");
        stage = NativeField.find("native cracks",type,"durabilityRemainingOnBlock","lastSentState","field_73094_o");
        if (active == null || stage == null) throw new IllegalStateException("Missing native mining cursor");
    }

    int stage(Object mode) {
        try { return active.getBoolean(mode) ? stage.getInt(mode) : -1; }
        catch (IllegalAccessException failed) { throw new IllegalStateException(failed); }
    }
}
