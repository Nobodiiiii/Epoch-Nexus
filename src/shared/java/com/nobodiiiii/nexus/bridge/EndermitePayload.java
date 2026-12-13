package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/** Preserves the stock Endermite lifetime and the old Enderman targeting predicate. */
public final class EndermitePayload {
    public static final String ID="minecraft:endermite";
    private static final String LIFETIME="Lifetime";
    private static final String PERSISTENCE="PersistenceRequired";
    private static final String PLAYER_SPAWNED="PlayerSpawned";
    private static final List<String> LEGACY=Arrays.asList("1.12.2","1.16.5");
    private static final List<String> MODERN=Arrays.asList("1.18.2","1.20.1");

    private EndermitePayload() {}

    static boolean reserved(String key) {
        return LIFETIME.equals(key) || PERSISTENCE.equals(key) || PLAYER_SPAWNED.equals(key);
    }

    static void project(String source,String target,SnbtFields tag) throws IOException {
        if (!supported(source) || !supported(target)) throw new IOException("Endermite has no native entity in this version");
        boolean legacySource=LEGACY.contains(source), legacyTarget=LEGACY.contains(target);
        int lifetime=lifetime(tag);
        boolean persistent=Boolean.TRUE.equals(flag(tag,PERSISTENCE));
        Boolean spawned=playerSpawned(legacySource,tag);
        if (legacySource && !legacyTarget && !Boolean.TRUE.equals(spawned))
            throw new IOException("Endermite excluded from old Enderman targeting requires a predicate-capable version");

        tag.number(LIFETIME,lifetime);
        tag.raw(PERSISTENCE,persistent ? "1b" : "0b");
        tag.raw(PLAYER_SPAWNED,legacyTarget ? Boolean.FALSE.equals(spawned) ? "0b" : "1b" : null);
    }

    static void verifyNestedTransfer(SnbtFields root,String source,String target) throws IOException {
        Deque<SnbtFields> pending=new ArrayDeque<>();
        addAttachments(root,pending);
        while (!pending.isEmpty()) {
            SnbtFields member=pending.removeLast();
            if (ID.equals(WorldObjects.canonicalType(member.get("id"),source))) {
                boolean legacy=LEGACY.contains(source);
                if (!supported(source) || !supported(target) || legacy!=LEGACY.contains(target))
                    throw new IOException("Attached Endermite requires its own native targeting conversion");
                lifetime(member);
                flag(member,PERSISTENCE);
                playerSpawned(legacy,member);
            }
            addAttachments(member,pending);
        }
    }

    private static void addAttachments(SnbtFields tag,Deque<SnbtFields> pending) throws IOException {
        if (tag.has("Riding")) pending.add(tag.compound("Riding"));
        if (tag.has("Passengers")) for (String passenger:SnbtFields.list(tag.raw("Passengers"))) pending.add(SnbtFields.parse(passenger));
    }

    private static boolean supported(String version) { return LEGACY.contains(version) || MODERN.contains(version); }

    private static int lifetime(SnbtFields tag) throws IOException {
        if (!tag.has(LIFETIME)) return 0;
        String raw=tag.raw(LIFETIME);
        if (!raw.matches("[-+]?(?:0|[1-9][0-9]*)")) throw new IOException("Invalid native Endermite INT Lifetime");
        try { return Integer.parseInt(raw); }
        catch (NumberFormatException invalid) { throw new IOException("Native Endermite Lifetime exceeds INT range",invalid); }
    }

    private static Boolean flag(SnbtFields tag,String key) throws IOException {
        if (!tag.has(key)) return null;
        String raw=tag.raw(key);
        if (!raw.matches("[01][bB]")) throw new IOException("Invalid native Endermite BYTE "+key);
        return raw.charAt(0)=='1';
    }

    private static Boolean playerSpawned(boolean legacy,SnbtFields tag) throws IOException {
        if (legacy) return Boolean.TRUE.equals(flag(tag,PLAYER_SPAWNED));
        if (tag.has(PLAYER_SPAWNED)) throw new IOException("Modern Endermite has no native PlayerSpawned field");
        return null;
    }
}
