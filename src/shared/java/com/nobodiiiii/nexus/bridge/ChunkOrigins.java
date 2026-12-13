package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Read-only map metadata. Never loads terrain or takes the simulation's store lock. */
public final class ChunkOrigins {
    public static final String UNKNOWN = "unknown";
    public static final Map<String,Integer> COLORS;
    static {
        Map<String,Integer> colors = new LinkedHashMap<>();
        colors.put("1.7.10", 0xE69F00); colors.put("1.12.2", 0x56B4E9);
        colors.put("1.16.5", 0x009E73); colors.put("1.18.2", 0xCC79A7);
        colors.put("1.20.1", 0xD55E00); colors.put(UNKNOWN, 0x9CA3AF);
        COLORS = Collections.unmodifiableMap(colors);
    }
    public static final class Area {
        public final int x0, z0, x1, z1;
        public final String version;
        Area(int x0, int z0, int x1, int z1, String version) {
            this.x0=x0; this.z0=z0; this.x1=x1; this.z1=z1; this.version=version;
        }
    }
    public static final class View {
        public final List<Area> areas;
        public final int chunks;
        public final boolean limited;
        View(List<Area> areas, int chunks, boolean limited) { this.areas=areas;this.chunks=chunks;this.limited=limited; }
    }
    public static View read(Path bindingPath, int x0, int z0, int x1, int z1) throws IOException {
        WorldBinding binding = WorldBinding.read(bindingPath);
        Map<Integer,TreeMap<Integer,String>> rows = new TreeMap<>();
        int count=0; boolean limited=false;
        // A viewport is capped at 512x512 chunks; no unbounded disk walk when zoomed out.
        if ((long)x1-x0 > 511) { int center=(int)(((long)x0+x1)/2);x0=center-255;x1=center+256;limited=true; }
        if ((long)z1-z0 > 511) { int center=(int)(((long)z0+z1)/2);z0=center-255;z1=center+256;limited=true; }
        JsonObject args = new JsonObject();
        args.addProperty("x0", x0); args.addProperty("x1", x1);
        args.addProperty("z0", z0); args.addProperty("z1", z1);
        WorldService service = WorldService.open(Paths.get(binding.authority), binding.worldId);
        for (JsonElement value : service.call("origins", args).getAsJsonArray()) {
            if (count == 32768) { limited = true; break; }
            JsonArray row = value.getAsJsonArray();
            String version = row.get(2).getAsString();
            rows.computeIfAbsent(row.get(1).getAsInt(), k -> new TreeMap<>())
                    .put(row.get(0).getAsInt(), COLORS.containsKey(version) ? version : UNKNOWN);
            count++;
        }
        List<Area> areas=new ArrayList<>();
        // Merge horizontal runs, keeping region borders exact and the renderer bounded.
        for(Map.Entry<Integer,TreeMap<Integer,String>> row:rows.entrySet()) {
            int start=0,last=0;String version=null;
            for(Map.Entry<Integer,String> cell:row.getValue().entrySet()) {
                if(version!=null&&(!version.equals(cell.getValue())||cell.getKey()!=last+1)) {
                    areas.add(new Area(start,row.getKey(),last+1,row.getKey()+1,version));version=null;
                }
                if(version==null){start=cell.getKey();version=cell.getValue();}last=cell.getKey();
            }
            if(version!=null)areas.add(new Area(start,row.getKey(),last+1,row.getKey()+1,version));
        }
        if(areas.size()>4096){areas=new ArrayList<>(areas.subList(0,4096));limited=true;}
        return new View(Collections.unmodifiableList(areas),count,limited);
    }
}
