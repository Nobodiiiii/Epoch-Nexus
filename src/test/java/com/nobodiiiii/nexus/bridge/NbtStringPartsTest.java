package com.nobodiiiii.nexus.bridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.UTFDataFormatException;
import java.util.List;

public final class NbtStringPartsTest {
    private static String repeat(char value, int count) {
        StringBuilder result = new StringBuilder(count);
        for (int index = 0; index < count; index++) result.append(value);
        return result.toString();
    }

    private static List<String> roundTrip(String value, boolean split) throws Exception {
        List<String> parts = NbtStringParts.split(value);
        if (split != (parts.size() > 1)) throw new AssertionError("Unexpected modified UTF boundary");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        for (String part : parts) out.writeUTF(part);
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        StringBuilder read = new StringBuilder();
        for (int i=0; i<parts.size(); i++) read.append(in.readUTF());
        if (!value.contentEquals(read) || !value.equals(NbtStringParts.join(parts)))
            throw new AssertionError("Modified UTF round-trip changed the string");
        return parts;
    }

    public static void main(String[] args) throws Exception {
        roundTrip("", false);
        roundTrip(repeat('a', 65535), false);
        roundTrip(repeat('界', 21845), false);
        String nul = repeat('\0', 32768);
        try {
            new DataOutputStream(new ByteArrayOutputStream()).writeUTF(nul);
            throw new AssertionError("The unsplit payload should exceed native string capacity");
        } catch (UTFDataFormatException expected) {
            roundTrip(nul, true);
        }
        String prefix = repeat('x', 65532);
        String supplementary = "\ud83c\udf32";
        List<String> parts = roundTrip(prefix + supplementary + repeat('界', 45000), true);
        if (!prefix.equals(parts.get(0)) || !parts.get(1).startsWith(supplementary))
            throw new AssertionError("Split a valid surrogate pair");
    }
}
