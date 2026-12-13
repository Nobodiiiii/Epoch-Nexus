package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Translates the five legacy equipment positions and their parallel drop chances. */
public final class ActorEquipment {
    private static final String EQUIPMENT = "Equipment", HANDS = "HandItems", ARMOR = "ArmorItems";
    private static final String DROP = "DropChances", HAND_DROP = "HandDropChances", ARMOR_DROP = "ArmorDropChances";
    private static final String DEFAULT_DROP = "0.085f";
    public static final List<String> ITEM_KEYS = Collections.unmodifiableList(Arrays.asList(EQUIPMENT, HANDS, ARMOR));

    private ActorEquipment() {}

    @FunctionalInterface
    public interface StackMapper { String map(String raw) throws IOException; }

    public static void mapItems(SnbtFields data, StackMapper mapper) throws IOException {
        for (String key : ITEM_KEYS) {
            if (!data.has(key)) continue;
            List<String> items = slots(data, key, key.equals(EQUIPMENT) ? 5 : key.equals(HANDS) ? 2 : 4, false);
            for (int slot = 0; slot < items.size(); slot++) {
                String raw = items.get(slot);
                if (!emptyStack(raw)) items.set(slot, mapper.map(raw));
            }
            data.raw(key, list(items));
        }
    }

    public static void project(SnbtFields data, String source, String target) throws IOException {
        boolean fromOld = "1.7.10".equals(source), toOld = "1.7.10".equals(target);
        if (fromOld == toOld) return;
        projectSlots(data, fromOld, EQUIPMENT, HANDS, ARMOR, false);
        projectSlots(data, fromOld, DROP, HAND_DROP, ARMOR_DROP, true);
    }

    private static void projectSlots(SnbtFields data, boolean fromOld, String combined, String hands, String armor,
                                     boolean drops) throws IOException {
        if (!data.has(combined) && !data.has(hands) && !data.has(armor)) return;
        if (fromOld) {
            if (data.has(hands) || data.has(armor)) throw new IOException("Conflicting legacy equipment encodings");
            List<String> old = slots(data, combined, 5, drops);
            data.raw(hands, list(Arrays.asList(old.get(0), drops ? DEFAULT_DROP : "{}")));
            data.raw(armor, list(old.subList(1, 5)));
            data.remove(combined);
        } else {
            if (data.has(combined)) throw new IOException("Conflicting modern equipment encodings");
            List<String> held = slots(data, hands, 2, drops);
            List<String> worn = slots(data, armor, 4, drops);
            boolean emptyOffhand = drops ? drop(held.get(1)) == drop(DEFAULT_DROP) : emptyStack(held.get(1));
            if (!emptyOffhand) throw new IOException("Legacy entity has no native offhand or offhand drop chance");
            List<String> old = new ArrayList<>(5);
            old.add(held.get(0));
            old.addAll(worn);
            data.raw(combined, list(old));
            data.remove(hands);
            data.remove(armor);
        }
    }

    private static List<String> slots(SnbtFields fields, String key, int count, boolean drops) throws IOException {
        List<String> slots = SnbtFields.list(fields.raw(key));
        if (slots.size() != count) throw new IOException("Invalid equipment slot count in " + key);
        for (int index = 0; index < slots.size(); index++) {
            String raw = slots.get(index);
            if (drops) drop(raw);
            else if (emptyStack(raw)) slots.set(index, "{}");
        }
        return slots;
    }

    private static boolean emptyStack(String raw) throws IOException {
        SnbtFields stack = SnbtFields.parse(raw);
        if (stack.empty()) return true;
        if (stack.keys().size() != 2 || !stack.has("id") || !stack.has("Count")) return false;
        return "minecraft:air".equals(stack.get("id")) && stack.integer("Count", -1) == 0;
    }

    private static float drop(String raw) throws IOException {
        if (!raw.matches("[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?[fF]"))
            throw new IOException("Invalid native equipment drop chance");
        float value = Float.parseFloat(raw.substring(0, raw.length() - 1));
        if (!Float.isFinite(value)) throw new IOException("Nonfinite equipment drop chance");
        return value;
    }

    private static String list(List<String> entries) { return "[" + String.join(",", entries) + "]"; }
}
