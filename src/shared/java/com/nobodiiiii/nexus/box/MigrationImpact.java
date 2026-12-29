package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.MigrationRules.State;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.TreeMap;

/** Normalized preview fingerprints. No native payload, block entity contents or
 * scheduled work crosses the boundary. Projections, part UUIDs and clocks are
 * deliberately absent so a fresh request for the same selection can match. */
public final class MigrationImpact {
    private final MessageDigest digest;
    private final byte[] scratch = new byte[8192];
    private String result;

    public MigrationImpact() {
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    public void number(long value) {
        for (int i=0; i<8; i++) scratch[i] = (byte)(value >>> (8*i));
        digest.update(scratch,0,8);
    }

    public void field(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        number(bytes.length);
        digest.update(bytes);
    }

    void state(State state) {
        if (state == null) { number(-1); return; }
        field(state.block());
        number(state.meta());
        number(state.properties().size());
        for (var entry : state.properties().entrySet()) {
            field(entry.getKey());
            field(entry.getValue());
        }
    }

    void page(MigrationGrid.Page page,int[] words) {
        number(page.address());
        byte[] mask = page.selection();
        number(mask.length);
        digest.update(mask);
        number(words.length);
        int n = 0;
        for (var word : words) {
            int id = TerrainPages.paletteIndex(word);
            scratch[n++] = (byte)id;
            scratch[n++] = (byte)(id >>> 8);
        }
        digest.update(scratch,0,n);
    }

    public String finish() {
        if (result == null) result = HexFormat.of().formatHex(digest.digest());
        return result;
    }

    static String selection(ZoneBounds area) {
        var parts = new String[area.parts().size()];
        int i = 0;
        for (var part : area.parts()) {
            var description = part.writeGeometry();
            description.remove("partId");
            parts[i++] = description.toString();
        }
        Arrays.sort(parts);
        var impact = new MigrationImpact();
        for (var part : parts) impact.field(part);
        return impact.finish();
    }

    /** Uses a small local palette of public states for discarded layers. */
    public static final class Discard {
        private final MigrationImpact impact = new MigrationImpact();
        private final TreeMap<String,Integer> states = new TreeMap<>();
        private int blocks,entities,blockTicks,fluidTicks;

        public void block(long position,String publicState,boolean hasEntity) {
            blocks++;
            if (hasEntity) entities++;
            var id = states.get(publicState);
            if (id == null) {
                id = states.size();
                states.put(publicState,id);
                impact.number(-1);
                impact.field(publicState);
            }
            impact.number(position);
            impact.number(2L*id + (hasEntity ? 1 : 0));
        }

        public void tick(boolean fluid) { if (fluid) fluidTicks++; else blockTicks++; }

        public Loss result() { return new Loss(blocks,entities,blockTicks,fluidTicks,impact.finish()); }
    }

    public record Loss(int blocks,int blockEntities,int blockTicks,int fluidTicks,String hash) {
        public static final Loss EMPTY = new Discard().result();
        public Loss {
            if (blocks < 0 || blockEntities < 0 || blockEntities > blocks || blockTicks < 0
                    || fluidTicks < 0 || !hash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("无效清空统计");
        }
    }
}
