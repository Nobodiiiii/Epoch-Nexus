package com.nobodiiiii.nexus;

import java.util.Arrays;

/** Stable GLFW key identifiers on the wire, DirectInput key identifiers inside legacy Forge. */
final class LegacyKeys {
    private static final int[] FROM_LEGACY = new int[256];
    private static final int[] TO_LEGACY = new int[349];

    static {
        Arrays.fill(FROM_LEGACY, -1);
        row(2, "1234567890-=");
        row(16, "QWERTYUIOP[]");
        row(30, "ASDFGHJKL;'"); row(41, String.valueOf((char)96));
        row(43, "\\ZXCVBNM,./");
        pair(57,32);
        for (int i=0; i<10; i++) pair(59+i,290+i);
        pair(87,300); pair(88,301);
        for (int i=0; i<7; i++) pair(100+i,302+i);
        int[] keypad = {82,79,80,81,75,76,77,71,72,73,83,181,55,74,78,156,141};
        for (int i=0; i<keypad.length; i++) pair(keypad[i],320+i);
        int[] editing = {1,28,15,14,210,211,205,203,208,200,201,209,199,207};
        for (int i=0; i<editing.length; i++) pair(editing[i],256+i);
        int[] locks = {58,70,69,183,197};
        for (int i=0; i<locks.length; i++) pair(locks[i],280+i);
        int[] modifiers = {42,29,56,219,54,157,184,220,221};
        for (int i=0; i<modifiers.length; i++) pair(modifiers[i],340+i);
    }
    private static void row(int first, String row) {
        for (int i=0; i<row.length(); i++) pair(first+i,row.charAt(i));
    }
    private static void pair(int key, int glfw) { FROM_LEGACY[key] = glfw; TO_LEGACY[glfw] = key; }
    static int glfw(int key) { return key < 0 || key >= 256 ? -1 : FROM_LEGACY[key]; }
    static int scan(int key) { return key > 0 && key < 256 ? key < 128 ? key : (key & 127) | 256 : 0; }
    static int key(int glfw, int scan) {
        int code = glfw >= 0 && glfw < TO_LEGACY.length ? TO_LEGACY[glfw] : 0;
        if (code != 0) return code;
        return scan > 0 && scan < 128 ? scan : scan >= 256 && scan < 384 ? (scan & 127) | 128 : 0;
    }
    private LegacyKeys() {}
}
