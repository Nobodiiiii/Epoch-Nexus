package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.StringJoiner;

/** Portable item stacks tied to the native actor fields captured in the same revision. */
public final class ActorItemFields {
    @FunctionalInterface
    public interface StackTransform {
        String apply(String stack, boolean allowUnavailable) throws Exception;
    }

    private ActorItemFields() {}

    static String capture(String type, SnbtFields data, StackTransform capture) throws IOException {
        SnbtFields fields = select(type, data);
        if (fields.empty()) return null;
        SnbtFields portable = fields.copy();
        if (!map(type, portable, capture)) return null;
        SnbtFields sidecar = new SnbtFields();
        sidecar.put("witness", fingerprint(fields));
        sidecar.raw("fields", portable.toString());
        return sidecar.toString();
    }

    static void project(String type, String source, SnbtFields data, String captured, StackTransform project)
            throws IOException {
        SnbtFields fields = select(type, data);
        if (fields.empty()) return;
        SnbtFields evidence = captured == null ? new SnbtFields() : SnbtFields.parse(captured);
        boolean witnessed = captured != null && evidence.get("witness").equals(fingerprint(fields));
        if (witnessed) {
            SnbtFields portable = evidence.compound("fields");
            if (!fields.keys().equals(portable.keys())) throw new IOException("Incomplete portable entity equipment");
            fields = portable;
        }
        boolean legacy = "1.7.10".equals(source) || "1.12.2".equals(source);
        if (map(type, fields, (stack, allowUnavailable) -> {
            if (project == null || legacy && !witnessed) throw new IOException("Entity items require native source capture");
            return project.apply(stack, allowUnavailable);
        })) for (String field : fields.keys()) data.raw(field, fields.raw(field));
    }

    private static SnbtFields select(String type, SnbtFields data) {
        SnbtFields fields = new SnbtFields();
        for (String field : ActorEquipment.ITEM_KEYS) fields.raw(field, data.raw(field));
        if (ActorHangingPayloads.frame(type)) fields.raw("Item", data.raw("Item"));
        if (ActorVehicles.slots(type) > 0) fields.raw("Items", data.raw("Items"));
        if (horse(type)) for (String field : Arrays.asList("SaddleItem", "ArmorItem", "Items"))
            fields.raw(field, data.raw(field));
        if (ActorVillagers.applies(type)) fields.raw("Offers", data.raw("Offers"));
        return fields;
    }

    private static boolean horse(String type) {
        return Arrays.asList("minecraft:horse", "minecraft:donkey", "minecraft:mule",
                "minecraft:zombie_horse", "minecraft:skeleton_horse").contains(type);
    }

    private static boolean map(String type, SnbtFields fields, StackTransform transform) throws IOException {
        boolean[] hasStack = {false};
        StackTransform counted = (stack, allowUnavailable) -> {
            hasStack[0] = true;
            return transform.apply(stack, allowUnavailable);
        };
        ActorEquipment.mapItems(fields, stack -> stack(stack, counted, false));
        if (horse(type)) {
            for (String field : Arrays.asList("SaddleItem", "ArmorItem")) if (fields.has(field))
                fields.raw(field, stack(fields.raw(field), counted, false));
        }
        if (fields.has("Items")) {
            StringJoiner out = new StringJoiner(",", "[", "]");
            boolean vehicle = ActorVehicles.slots(type) > 0;
            Set<Integer> seen = new HashSet<>();
            for (String raw : SnbtFields.list(fields.raw("Items"))) {
                if (vehicle) ActorVehicles.checkSlot(type, raw, seen);
                out.add(stack(raw, counted, true));
            }
            fields.raw("Items", out.toString());
        }
        if (fields.has("Item")) fields.raw("Item", stack(fields.raw("Item"), counted, true));
        if (ActorVillagers.applies(type)) ActorVillagers.mapOffers(fields, stack -> stack(stack, counted, false));
        return hasStack[0];
    }

    private static String stack(String raw, StackTransform transform, boolean allowUnavailable) throws IOException {
        SnbtFields data = SnbtFields.parse(raw);
        if (data.empty() || "minecraft:air".equals(data.get("id")) && data.integer("Count", 0) == 0) return raw;
        if (!data.has("id") || !data.has("Count") || data.integer("Count", 0) <= 0)
            throw new IOException("Invalid native entity stack");
        try {
            return transform.apply(raw, allowUnavailable);
        } catch (Exception unrepresentable) {
            throw new IOException("Entity stack failed native projection", unrepresentable);
        }
    }

    private static String fingerprint(SnbtFields fields) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(fields.toString().getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
