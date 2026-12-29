package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneScreenWire;

/** Pure code conversion, no native input or window. */
public final class LegacyKeysAudit {
    public static void main(String[] args) {
        int mapped = 0;
        for (int key = 1; key < 256; key++) {
            int code = LegacyKeys.glfw(key), scan = LegacyKeys.scan(key);
            if (LegacyKeys.key(-1,scan) != key) throw new AssertionError("Scan roundtrip " + key);
            if (code < 0) continue;
            if (LegacyKeys.key(code,0) != key) throw new AssertionError("Key roundtrip " + key);
            mapped++;
        }
        if (mapped < 100 || LegacyKeys.glfw(18) != 'E' || LegacyKeys.glfw(1) != 256 ||
            LegacyKeys.scan(157) != 285 || LegacyKeys.key(262,0) != 205 || LegacyKeys.glfw(45) != 'X')
            throw new AssertionError("Key identity");
        var cursor = new ZoneScreenWire.Cursor();
        var event = new ZoneScreenWire.Event(5,2,3,ZoneScreenWire.Kind.KEY,.25,.75,0,'E',18,1,0);
        if (!cursor.accept(event,5,2) || cursor.accept(event,5,2) || cursor.accept(event,6,2))
            throw new AssertionError("Duplicated or stale screen edge");
        System.out.println("PASS " + mapped + " classic and GLFW key identities, scan codes and screen epochs");
    }
}
