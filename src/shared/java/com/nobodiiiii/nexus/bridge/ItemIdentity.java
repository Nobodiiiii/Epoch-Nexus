package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.ModIdentity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/** Identity of one unit in the portable item format. Registry-specific payloads
 * retain their source version and any removed components. */
public record ItemIdentity(String id, String data) {
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    /** These registries share names across versions. Native readback still checks the full stack. */
    public static boolean sharedRegistryName(String id) {
        return id.startsWith("minecraft:") || id.startsWith(ModIdentity.ID + ":");
    }

    public ItemIdentity {
        Objects.requireNonNull(data);
        if (id == null || !ID.matcher(id).matches() || "minecraft:air".equals(id) || ModIdentity.STORED_ITEM.equals(id))
            throw new IllegalArgumentException("Invalid original item id");
        if (!data.isEmpty()) {
            try {
                var fields = SnbtFields.parse(data);
                if (fields.has("id") || fields.has("Count") || fields.has("count") || fields.has("Slot")
                        || fields.has(PortableItem.ICON) || fields.has(PortableItem.LIMIT))
                    throw new IllegalArgumentException("Non-identity field in item data");
                // A component codec can tag a plain stack with its version alone. With no
                // patch to interpret, a shared name has the same identity as on NBT loaders.
                if (fields.has(LegacyItemVariants.SOURCE_VERSION) && fields.keys().size() == 1 && sharedRegistryName(id)
                        && GameVersion.supports(fields.get(LegacyItemVariants.SOURCE_VERSION), GameVersion.Feature.ITEM_COMPONENTS))
                    fields.remove(LegacyItemVariants.SOURCE_VERSION);
                data = fields.empty() ? "" : fields.canonical();
            } catch (IOException bad) {
                throw new IllegalArgumentException("Invalid item data", bad);
            }
        }
    }

    public static ItemIdentity from(SnbtFields payload) throws IOException {
        var fields = payload.copy();
        String id = fields.get("id");
        fields.remove("id");
        return new ItemIdentity(id, fields.empty() ? "" : fields.toString());
    }

    /** Always a fresh compound. The caller can add a local quantity and location. */
    public SnbtFields payload() throws IOException {
        var fields = data.isEmpty() ? new SnbtFields() : SnbtFields.parse(data);
        fields.put("id", id);
        return fields;
    }

    /** Stable cache reference only. Equality always compares the full id and typed data. */
    public String reference() throws IOException { return reference(payload().toString()); }

    public static String reference(String payload) {
        try {
            byte[] bytes=payload.getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
