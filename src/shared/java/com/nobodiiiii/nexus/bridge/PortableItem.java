package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.ModIdentity;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Cross-version stack. The unit identity is independent of its live quantity,
 * inventory slot and display hint. Only a validated original can be sealed. */
public record PortableItem(ItemIdentity identity, int count, Integer slot, String icon, int limit) {
    public static final String ICON = "NexusItemView";
    public static final String LIMIT = "NexusItemLimit";
    public static final String PAYLOAD = "NexusUnavailableItem";
    public static final String PARTS = "NexusUnavailableItemParts";
    private static final String FORMAT = "NexusItemFormat", ORIGINAL = "NexusOriginalId";
    private static final Set<String> ENVELOPE = Set.of(FORMAT, ORIGINAL, PAYLOAD, PARTS, ICON, LIMIT);
    private static final Pattern KEY = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+-[a-f0-9]{64}");
    private static final Pattern BYTE = Pattern.compile("[-+]?[0-9]+[bB]");
    private static final Pattern LIMIT_VALUE = Pattern.compile("[1-9][0-9]*");

    public PortableItem {
        Objects.requireNonNull(identity);
        if (count < 1 || count > 127 || slot != null && (slot < -128 || slot > 127) || limit < 0)
            throw new IllegalArgumentException("Invalid portable stack");
        if (iconVersion(icon).isEmpty()) icon = "";
    }

    public static String iconVersion(String key) {
        if (key == null || key.length() > 80 || !KEY.matcher(key).matches()) return "";
        String version = key.substring(0,key.indexOf('-'));
        return GameVersion.runnable(version) ? version : "";
    }

    private static int byteField(SnbtFields fields, String name) throws IOException {
        String value = fields.raw(name);
        if (value == null || !BYTE.matcher(value).matches()) throw new IOException("Invalid item " + name);
        int result = fields.integer(name, 0);
        if (result < -128 || result > 127) throw new IOException("Out of range item " + name);
        return result;
    }

    private static int limit(SnbtFields fields) throws IOException {
        if (!fields.has(LIMIT)) return 0;
        if (!LIMIT_VALUE.matcher(fields.raw(LIMIT)).matches()) throw new IOException("Invalid item limit");
        return fields.integer(LIMIT,0);
    }

    /** Accept a portable compound or a local envelope translated to the portable tag layout.
     * Never trust a label, slot or cached count inside the envelope as the original. */
    public static PortableItem read(SnbtFields stack) throws IOException {
        int count = byteField(stack, "Count");
        Integer slot = stack.has("Slot") ? byteField(stack,"Slot") : null;
        var payload = stack.copy();
        payload.remove("Count");
        payload.remove("Slot");
        String icon = payload.get(ICON);
        int limit = limit(payload);
        payload.remove(ICON);
        payload.remove(LIMIT);
        if (ModIdentity.STORED_ITEM.equals(payload.get("id"))) {
            var tag = payload.compound("tag");
            if (payload.keys().size() != 2 || !ENVELOPE.containsAll(tag.keys()) || !"1".equals(tag.raw(FORMAT))
                    || tag.has(PAYLOAD) == tag.has(PARTS)) throw new IOException("Invalid sealed item");
            String source;
            if (tag.has(PAYLOAD)) source = string(tag.raw(PAYLOAD));
            else {
                var parts = SnbtFields.list(tag.raw(PARTS));
                if (parts.size() < 2) throw new IOException("Invalid sealed item fragments");
                var decoded = new ArrayList<String>(parts.size());
                for (var part : parts) decoded.add(string(part));
                source = NbtStringParts.join(decoded);
            }
            payload = SnbtFields.parse(source);
            if (tag.has(ORIGINAL) && !payload.get("id").equals(tag.get(ORIGINAL)))
                throw new IOException("Sealed item id mismatch");
            icon = tag.get(ICON);
            limit = limit(tag);
            if (limit > 127) throw new IOException("Invalid sealed item limit");
        }
        return new PortableItem(ItemIdentity.from(payload),count,slot,icon,limit);
    }

    private static String string(String raw) throws IOException {
        if (raw == null || !(raw.startsWith("\"") || raw.startsWith("'")))
            throw new IOException("Invalid sealed item string");
        var field = new SnbtFields();
        field.raw("value", raw);
        return field.get("value");
    }

    public PortableItem withView(String key, int maximum) {
        return new PortableItem(identity, count, slot, key, maximum);
    }

    /** A native handler can expose a bulk quantity independently of its per-stack limit. */
    public boolean acceptsLimit(int local) { return local > 0 && (limit == 0 || local == limit); }

    public static int sealedLimit(int saved) {
        return saved == 0 ? 64 : saved > 0 && saved <= 127 ? saved : 1;
    }

    private SnbtFields located(SnbtFields item) {
        item.raw("Count", count + "b");
        if (slot != null) item.raw("Slot", slot + "b");
        return item;
    }

    private void hints(SnbtFields tag) {
        if (!icon.isEmpty()) tag.put(ICON, icon);
        if (limit != 0 && limit != 64) tag.number(LIMIT, limit);
    }

    public SnbtFields original() throws IOException { return located(identity.payload()); }

    public SnbtFields encoded() throws IOException {
        var item = original();
        hints(item);
        return item;
    }

    /** The outer native quantity is the only mutable count after a split or merge. */
    public SnbtFields sealed() throws IOException {
        if (limit > 127) throw new IOException("Stack limit cannot be preserved by a sealed item");
        var tag = new SnbtFields();
        tag.number(FORMAT,1);
        tag.put(ORIGINAL,identity.id());
        String payload = identity.payload().toString();
        var parts = NbtStringParts.split(payload);
        if (parts.size() == 1) tag.put(PAYLOAD, parts.get(0));
        else {
            var list = new java.util.StringJoiner(",", "[", "]");
            for (String part : parts) list.add(SnbtFields.quote(part));
            tag.raw(PARTS, list.toString());
        }
        // Forge checks native tags before a hopper will top up a nonempty slot.
        // Keep the producer, pack and transient availability of its image off that tag.
        tag.put(ICON,ItemIdentity.reference(payload));
        if (limit != 0 && limit != 64) tag.number(LIMIT,limit);
        var stack = new SnbtFields();
        stack.put("id",ModIdentity.STORED_ITEM);
        stack.raw("tag",tag.toString());
        return located(stack);
    }
}
