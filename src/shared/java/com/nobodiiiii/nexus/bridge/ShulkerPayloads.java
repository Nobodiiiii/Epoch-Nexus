package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/** Vanilla box identity and the name shared by a box item and its placement payload. */
public final class ShulkerPayloads {
    public static final String ID = "minecraft:shulker_box";
    public static final int SLOTS = 27;
    private static final String[] COLORS = {"white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
            "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"};
    private static final Set<String> BOXES = new HashSet<>();
    static {
        BOXES.add(ID);
        for (String color : COLORS) BOXES.add("minecraft:" + color + "_shulker_box");
    }

    private ShulkerPayloads() {}

    public static String canonicalId(String id) {
        return "minecraft:silver_shulker_box".equals(id) ? "minecraft:light_gray_shulker_box" : id;
    }

    public static boolean isBox(String id) {
        return BOXES.contains(canonicalId(id));
    }

    /** Capture a real item tag before its outer native item name is canonicalized. */
    public static String captureItem(String raw, String source) throws IOException {
        if (!raw.contains("BlockEntityTag") || !raw.contains("CustomName")) return raw;
        SnbtFields item = SnbtFields.parse(raw), box = item.compound("BlockEntityTag");
        if (!box.has("CustomName")) return raw;
        String inner = string(box, "CustomName");
        String outer = outerName(item);
        boolean legacy = "1.12.2".equals(source);
        if (outer != null && (legacy ? inner.equals(outer) : sameComponent(inner, outer))) {
            // The item name is the one vanilla applies last. Keep only that live copy.
            box.remove("CustomName");
        } else if (legacy) {
            box.put("CustomName", SignPayloads.legacyLiteral(inner));
        } else return raw;
        item.raw("BlockEntityTag", box.empty() ? null : box.toString());
        return item.toString();
    }

    public static String canonicalItem(String raw) throws IOException {
        return captureItem(raw, "canonical");
    }

    /** Project the inner name before the existing item codec projects the outer display component. */
    public static String projectItem(String raw, String target) throws IOException {
        if (!raw.contains("BlockEntityTag") || !raw.contains("CustomName")) return raw;
        try {
            SnbtFields item = SnbtFields.parse(raw), box = item.compound("BlockEntityTag");
            if (!box.has("CustomName")) return raw;
            String inner = string(box, "CustomName"), outer = outerName(item);
            if (outer != null) {
                if (!sameComponent(inner, outer)) throw new IllegalArgumentException("Conflicting item and shulker names");
                box.remove("CustomName");
            } else if ("1.12.2".equals(target)) {
                String literal = ItemMetadata.plain(inner);
                if (literal == null || literal.isEmpty() || NbtStringParts.split(literal).size() != 1)
                    throw new IllegalArgumentException("Shulker name is unavailable in 1.12.2");
                box.put("CustomName", literal);
            } else return raw;
            item.raw("BlockEntityTag", box.empty() ? null : box.toString());
            return item.toString();
        } catch (IOException malformed) {
            throw new IllegalArgumentException("Invalid shulker item name", malformed);
        }
    }

    private static String outerName(SnbtFields item) throws IOException {
        SnbtFields display = item.compound("display");
        return display.has("Name") ? string(display, "Name") : null;
    }

    private static String string(SnbtFields tag, String field) throws IOException {
        String raw = tag.raw(field);
        if (raw == null || !(raw.startsWith("\"") || raw.startsWith("'"))) throw new IOException("Invalid shulker name");
        return tag.get(field);
    }

    private static boolean sameComponent(String a, String b) {
        if (a.equals(b)) return true;
        String outerLiteral = ItemMetadata.plain(b);
        if (outerLiteral != null && outerLiteral.equals(ItemMetadata.plain(a))) return true;
        try {
            JsonParser parser = new JsonParser();
            JsonElement left = parser.parse(a), right = parser.parse(b);
            return left.equals(right);
        } catch (RuntimeException malformed) {
            return false;
        }
    }
}
