package com.nobodiiiii.nexus;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.*;
import java.util.jar.*;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;

/**
 * Optional offline audit of a replacement renderer supplied as a GDIFF archive.
 * Inspect only the resulting class in memory. Do not run the installer or ship its binary.
 */
final class LegacyRendererPatch {
    private static final int LIMIT = 4 << 20;

    private static byte[] entry(JarFile jar, String path) throws IOException {
        JarEntry e = jar.getJarEntry(path);
        if (e == null || e.getSize() < 1 || e.getSize() > LIMIT) throw new IOException("Missing or oversized "+path);
        byte[] data = new byte[(int)e.getSize()];
        try (DataInputStream in = new DataInputStream(jar.getInputStream(e))) { in.readFully(data); }
        return data;
    }

    private static int length(DataInputStream in, int kind) throws IOException {
        if (kind == 0) return in.readUnsignedByte();
        return kind == 1 ? in.readUnsignedShort() : in.readInt();
    }

    private static byte[] apply(byte[] base, byte[] patch) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(patch));
        if (in.readInt() != 0xd1ffd1ff || in.readUnsignedByte()!=4) throw new IOException("Invalid GDIFF 4 stream");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int op; (op = in.read()) > 0;) {
            if (op < 249) {
                int count = op < 247 ? op : length(in,op-246);
                if (count < 1 || count > in.available() || count > LIMIT-out.size()) throw new IOException("Invalid literal");
                byte[] bytes = new byte[count];
                in.readFully(bytes);
                out.write(bytes);
            } else {
                long at = op == 255 ? in.readLong() : op < 252 ? in.readUnsignedShort() : in.readInt();
                int count = length(in,op == 255 ? 2 : (op-249)%3);
                if (at < 0 || count < 1 || at > base.length-count || count > LIMIT-out.size()) throw new IOException("Invalid copy");
                out.write(base,(int)at,count);
            }
        }
        return out.toByteArray();
    }

    static byte[] read(String client, String patch, String tsrg, String type) throws Exception {
        String owner = null, original = null;
        Map<String,String> mappings = new HashMap<>();
        for (String row : Files.readAllLines(Paths.get(tsrg))) {
            String[] fields = row.trim().split(" +");
            if (!row.startsWith("\t")) {
                owner = fields[0];
                mappings.put(owner,fields[1]);
                if (fields[1].equals(type.replace('.','/'))) original = owner+".class";
            } else if (fields.length==2) mappings.put(owner+"."+fields[0],fields[1]);
            else if (fields.length==3) mappings.put(owner+"."+fields[0]+fields[1],fields[2]);
        }
        if (original == null) throw new IOException("Missing renderer mapping");
        byte[] code;
        try (JarFile base = new JarFile(client); JarFile delta = new JarFile(patch)) {
            code = apply(entry(base,original),entry(delta,"patch/"+original+".xdelta"));
            String expected = new String(entry(delta,"patch/"+original+".md5"),StandardCharsets.US_ASCII).trim();
            StringBuilder result = new StringBuilder();
            // Match the patch format's output check. This does not authenticate any downloaded file.
            for (byte b : MessageDigest.getInstance("MD5").digest(code))
                result.append(String.format(Locale.ROOT,"%02x",b & 255));
            if (!expected.equalsIgnoreCase(result.toString())) throw new IOException("Renderer is for another Minecraft build");
        }
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(code).accept(new RemappingClassAdapter(writer,new SimpleRemapper(mappings)),ClassReader.EXPAND_FRAMES);
        return writer.toByteArray();
    }
}
