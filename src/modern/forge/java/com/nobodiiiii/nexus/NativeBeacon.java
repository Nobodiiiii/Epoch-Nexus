package com.nobodiiiii.nexus;

import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.bridge.BeaconPayloads;
import java.io.IOException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.registries.ForgeRegistries;

/** Restore beacon selections while letting vanilla calculate the base and beam in its world. */
final class NativeBeacon {
    private NativeBeacon() {}

    static void capture(CompoundTag payload) throws IOException {
        String primary = captureSelection(payload, "Primary");
        String secondary = captureSelection(payload, "Secondary");
        payload.putString("Primary", primary);
        payload.putString("Secondary", secondary);
    }

    static void read(BeaconBlockEntity beacon, CompoundTag payload) throws IOException {
        if (payload.contains("Levels") && (!payload.contains("Levels", Tag.TAG_INT)
                || payload.getInt("Levels") < -1 || payload.getInt("Levels") > 4))
            throw new IOException("Invalid saved beacon base tier");
        if (payload.contains("CustomName") && !payload.contains("CustomName", Tag.TAG_STRING)
                || payload.contains("Lock") && !payload.contains("Lock", Tag.TAG_STRING))
            throw new IOException("Invalid beacon name or lock");

        CompoundTag expected = payload.copy();
        expected.putInt("Primary", selection(payload, "Primary"));
        expected.putInt("Secondary", selection(payload, "Secondary"));
        expected.remove("Levels");
        if (expected.getString("Lock").isEmpty()) expected.remove("Lock");

        beacon.load(expected);
        // Native load only writes the field when CustomName is present.
        if (!expected.contains("CustomName")) beacon.setCustomName(null);
        CompoundTag observed = beacon.saveWithFullMetadata();
        if (expected.contains("CustomName") != observed.contains("CustomName")
                || expected.contains("Lock") != observed.contains("Lock"))
            throw new IOException("Native beacon changed its name or lock");
        if (expected.contains("CustomName")) {
            if (!JsonParser.parseString(expected.getString("CustomName"))
                    .equals(JsonParser.parseString(observed.getString("CustomName"))))
                throw new IOException("Native beacon changed its display component");
            expected.remove("CustomName");
        }
        if (!Nexus.preservesNbt(expected, observed))
            throw new IOException("Native beacon changed its selections or payload");
    }

    private static int selection(CompoundTag payload, String key) throws IOException {
        if (!payload.contains(key)) return -1;
        if (!payload.contains(key, Tag.TAG_STRING)) throw new IOException("Invalid portable beacon effect");
        String name = payload.getString(key);
        if (name.isEmpty()) return -1;
        ResourceLocation keyId = ResourceLocation.tryParse(name);
        MobEffect selected = keyId == null ? null : ForgeRegistries.MOB_EFFECTS.getValue(keyId);
        if (selectable(selected) && name.equals(keyId.toString()) && BeaconPayloads.effectId(name) > 0) {
            int nativeId = MobEffect.getId(selected);
            if (MobEffect.byId(nativeId) == selected) return nativeId;
        }
        throw new IOException("Effect cannot be selected in a native beacon: " + name);
    }

    private static String captureSelection(CompoundTag payload, String key) throws IOException {
        if (!payload.contains(key, Tag.TAG_INT)) throw new IOException("Invalid native beacon effect ID");
        int id = payload.getInt(key);
        if (id == -1) return "";
        MobEffect selected = MobEffect.byId(id);
        ResourceLocation name = selected == null ? null : ForgeRegistries.MOB_EFFECTS.getKey(selected);
        if (name != null && selectable(selected) && BeaconPayloads.effectId(name.toString()) > 0) return name.toString();
        throw new IOException("Unknown native beacon effect ID " + id);
    }

    private static boolean selectable(MobEffect selected) {
        if (selected == null) return false;
        for (MobEffect[] tier : BeaconBlockEntity.BEACON_EFFECTS)
            for (MobEffect effect : tier)
                if (selected == effect) return true;
        return false;
    }
}
