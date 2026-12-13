package com.nobodiiiii.nexus.bridge;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UTFDataFormatException;

/** Shared cases for native binary serialization of unknown block entities and cloned items. */
public final class UnknownNbtFixture {
    public static final String ID = "epoch_nexus:unknown_block";
    public static final String STATE = "{Name:\"minecraft:chest\"}";
    public static final String VERSION = "1.20.1";
    public static final String INSTANCE = "vanilla-fixture";
    public static final String SHORT = "{id:\"minecraft:chest\"}";
    public static final String LARGE = largeBook();
    public static final String[] PAYLOADS = {"", SHORT, LARGE};

    private UnknownNbtFixture() {}

    private static String largeBook() {
        StringBuilder payload = new StringBuilder("{id:\"minecraft:chest\",Items:[{Slot:0b,"
                + "id:\"minecraft:written_book\",Count:1b,tag:{title:\"汉字\",author:\"Nexus\",pages:[");
        for (int page = 0; page < 8; page++) {
            if (page != 0) payload.append(',');
            payload.append("'{\"text\":\"Page ").append(page).append(' ');
            for (int i = 0; i < 800; i++) payload.append("汉字𠮷🙂");
            payload.append("\"}'");
        }
        return payload.append("]}}]}").toString();
    }

    public static boolean fitsString(String value) throws IOException {
        try (DataOutputStream output = new DataOutputStream(new ByteArrayOutputStream())) {
            output.writeUTF(value);
            return true;
        } catch (UTFDataFormatException tooLong) {
            return false;
        }
    }

    public static void check(boolean correct, String stage) {
        if (!correct) throw new AssertionError(stage);
    }

    public static void checkFields(String payload, String state, String originalNbt, String version, String instance) {
        check(STATE.equals(state), "OriginalState changed");
        check(payload.equals(originalNbt), "OriginalNbt changed");
        check(VERSION.equals(version), "SourceVersion changed");
        check(INSTANCE.equals(instance), "SourceInstance changed");
    }
}
