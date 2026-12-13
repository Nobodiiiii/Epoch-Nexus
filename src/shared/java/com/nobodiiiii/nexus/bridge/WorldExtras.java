package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** World environment in a checkpoint. Native NBT remains typed SNBT. */
public final class WorldExtras {
    public Weather weather;
    public Map<String, String> gameRules = new TreeMap<String, String>();
    public String player;
    public DragonFightState dragonFight;
    public WorldFileData worldFiles;

    public static final class Weather {
        public boolean raining, thundering;
        public int rainTime, thunderTime, clearTime;
        public float rainLevel, thunderLevel;
        public void validate() throws IOException {
            if (rainTime < 0 || thunderTime < 0 || clearTime < 0 || !Float.isFinite(rainLevel)
                || !Float.isFinite(thunderLevel) || rainLevel < 0 || rainLevel > 1 || thunderLevel < 0 || thunderLevel > 1)
                throw new IOException("Invalid weather state");
        }
    }

    /** One sample per block in X/Z and four blocks in Y; retains legacy sub-quart boundaries. */
    public static final class Biomes {
        private static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
        public List<String> palette = new ArrayList<String>();
        public int[] runs;
        /** Validate compressed data without allocating a volume-sized reference array. */
        public void validate(int volume) throws IOException {
            if (palette == null || palette.isEmpty() || palette.size() > volume || runs == null
                    || runs.length > volume * 2 || (runs.length & 1) != 0) throw new IOException("Invalid biome palette/runs");
            for (String id : palette) if (id == null || !ID.matcher(id).matches()) throw new IOException("Invalid biome ID");
            int position = 0;
            for (int n = 0; n < runs.length; n += 2) {
                if (runs[n] < 0 || runs[n] >= palette.size() || runs[n + 1] < 1 || runs[n + 1] > volume - position)
                    throw new IOException("Invalid biome run");
                position += runs[n + 1];
            }
            if (position != volume) throw new IOException("Incomplete biome data");
        }
        public String[] expand(int volume) throws IOException {
            validate(volume);
            String[] out = new String[volume]; int position = 0;
            for (int n = 0; n < runs.length; n += 2) {
                Arrays.fill(out, position, position + runs[n + 1], palette.get(runs[n])); position += runs[n + 1];
            }
            return out;
        }
        public static Biomes of(String[] cells) {
            Biomes out = new Biomes(); Map<String, Integer> ids = new LinkedHashMap<String, Integer>();
            IntRuns runs = new IntRuns();
            for (String cell : cells) {
                Integer id = ids.get(cell);
                if (id == null) { id = ids.size(); ids.put(cell, id); out.palette.add(cell); }
                runs.append(id, 1);
            }
            out.runs = runs.toArray();
            return out;
        }
    }

    public void validate() throws IOException {
        if (weather == null || gameRules == null || gameRules.size() > 2048
                || player == null || player.length() > 4 * 1024 * 1024 || worldFiles == null)
            throw new IOException("Incomplete or oversized checkpoint environment");
        weather.validate();
        if (dragonFight != null) dragonFight.validate();
        worldFiles.validate();
        for (Map.Entry<String, String> entry : gameRules.entrySet())
            if (entry.getKey() == null || !entry.getKey().matches("[A-Za-z0-9_.:-]+") || entry.getValue() == null || entry.getValue().length() > 256)
                throw new IOException("Invalid game rule");
    }

    public static final class Carry {
        public int schema = 2;
        public Map<String, String> rules = new TreeMap<String, String>();
        public long clearUntil;
        public String playerOriginal, playerApplied;
        public String playerOffhand, playerEffectWitness;
        public long playerAppliedAt;
        private transient boolean playerEffectsCleared;
        public DragonFightState dragonFight;
        public WorldFileData.Carry worldFiles;
    }

    /** Biome projection evidence for one chunk. */
    public static final class BiomeResidual {
        public int x0, y0, z0, sizeY;
        public Biomes original, applied;

        public BiomeResidual(ChunkSnapshot source, Biomes original, Biomes applied) {
            x0 = source.minBlockX(); y0 = source.y0; z0 = source.minBlockZ(); sizeY = source.sizeY;
            this.original = original; this.applied = applied;
        }

        // One bit per canonical biome sample records an intentional edit, including repainting the fallback biome.
        public long[] biomeEdits;
        public void editQuart(int qx, int qy, int qz) {
            int y = qy - (y0 >> 2), x = (qx << 2) - x0, z = (qz << 2) - z0;
            if (y < 0 || y >= sizeY/4 || x >= 16 || z >= 16 || x+4 <= 0 || z+4 <= 0) return;
            if (biomeEdits == null) biomeEdits = new long[sizeY];
            for (int dz=Math.max(0,z); dz<Math.min(16,z+4); dz++)
                for (int dx=Math.max(0,x); dx<Math.min(16,x+4); dx++) {
                    int i = (y*16+dz)*16+dx;
                    biomeEdits[i>>>6] |= 1L << (i&63);
                }
        }
        private boolean edited(int index) {
            return biomeEdits != null && (biomeEdits[index>>>6] & (1L << (index&63))) != 0;
        }
        void includeEditedSections(BitSet sections, int first, int end) {
            if (biomeEdits == null) return;
            for (int word=0; word<biomeEdits.length; word++) if (biomeEdits[word]!=0) {
                int section = (y0 + 4*((word*64)/256)) >> 4;
                if (section>=first && section<end) sections.set(section-first);
            }
        }
        public String[] restore(ChunkSnapshot chunk, String[] current) throws IOException {
            if (chunk.minBlockX() != x0 || chunk.minBlockZ() != z0 || (y0 - chunk.y0) % 4 != 0)
                throw new IOException("Biome residual bounds mismatch");
            if (original == null || applied == null) throw new IOException("Incomplete biome residual");
            if (chunk.y0 != y0 || chunk.sizeY != sizeY) {
                int low=Math.max(y0,chunk.y0), high=Math.min(y0+sizeY,chunk.y0+chunk.sizeY);
                if (high<=low) return current.clone();
                int stride=256, src=(low-y0)/4*stride, dst=(low-chunk.y0)/4*stride, count=(high-low)/4*stride;
                String[] before=original.expand(sizeY/4*stride), projected=applied.expand(sizeY/4*stride);
                String[] result=current.clone();
                for(int i=0;i<count;i++) if(!edited(src+i) && current[dst+i].equals(projected[src+i])) result[dst+i]=before[src+i];
                return result;
            }
            original.validate(current.length); applied.validate(current.length);
            String[] out = current.clone();
            int before = 0, after = 0, beforeEnd = original.runs[1], afterEnd = applied.runs[1];
            for (int index = 0; index < current.length;) {
                int end = Math.min(beforeEnd, afterEnd);
                String source = original.palette.get(original.runs[before]), expected = applied.palette.get(applied.runs[after]);
                for (; index < end; index++) if (!edited(index) && current[index].equals(expected)) out[index] = source;
                if (index < current.length) {
                    if (beforeEnd == index) { before += 2; beforeEnd += original.runs[before + 1]; }
                    if (afterEnd == index) { after += 2; afterEnd += applied.runs[after + 1]; }
                }
            }
            return out;
        }
    }

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Map<Path,Carry> CARRIES = new LinkedHashMap<Path,Carry>(4, .75f, true) {
        protected boolean removeEldestEntry(Map.Entry<Path,Carry> entry) { return size() > 4; }
    };
    public static Map<String,Object> diagnostics(Carry carry) throws IOException {
        Map<String,Object> out=new LinkedHashMap<String,Object>();
        out.put("snapshotSchema",3);
        out.put("inactiveGameRules",new ArrayList<String>(carry.rules.keySet()));out.put("playerGameplayState",true);
        return out;
    }
    public static synchronized Carry readCarry(Path file) throws IOException {
        file = file.toAbsolutePath().normalize();
        if (CARRIES.containsKey(file)) return CARRIES.get(file);
        if (!Files.exists(file)) { CARRIES.put(file, null); return null; }
        try (Reader reader = new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8)) {
            Carry carry = GSON.fromJson(reader, Carry.class);
            if (carry == null || carry.schema != 2 || carry.rules == null || carry.rules.size() > 2048)
                throw new IOException("Invalid environment carry");
            for(Map.Entry<String,String> entry:carry.rules.entrySet())if(entry.getKey()==null||entry.getValue()==null||entry.getKey().length()>256||entry.getValue().length()>256)throw new IOException("Invalid carried rule");
            if((carry.playerOriginal==null)!=(carry.playerApplied==null)||carry.playerOriginal!=null&&(carry.playerOriginal.length()>4*1024*1024||carry.playerApplied.length()>4*1024*1024))throw new IOException("Invalid carried player");
            if(carry.playerOffhand!=null && carry.playerOffhand.length()>4*1024*1024 ||
                    carry.playerEffectWitness!=null && !UUID.fromString(carry.playerEffectWitness).toString().equals(carry.playerEffectWitness))
                throw new IOException("Invalid carried player witness");
            if (carry.dragonFight != null) carry.dragonFight.validate();
            CARRIES.put(file, carry); return carry;
        } catch (RuntimeException error) { throw new IOException("Malformed environment carry", error); }
    }
    public static synchronized void writeCarry(Path file, Carry carry) throws IOException {
        if (carry.dragonFight != null) carry.dragonFight.validate();
        file = file.toAbsolutePath().normalize();
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path temp = Files.createTempFile(file.toAbsolutePath().getParent(), "environment-", ".tmp");
        try {
            try (Writer writer = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(temp)), StandardCharsets.UTF_8)) { GSON.toJson(carry, writer); }
            SaveFiles.replace(temp, file, false);
            CARRIES.put(file, carry);
        } finally { Files.deleteIfExists(temp); }
    }
    public static synchronized void forgetCarry(Path file) { CARRIES.remove(file.toAbsolutePath().normalize()); }

    public static boolean playerEffectsCleared(Path file, Carry carry) throws IOException {
        if(carry==null || carry.playerEffectWitness==null)return false;
        if(carry.playerEffectsCleared)return true;
        Path marker=file.resolveSibling("player-effects-cleared");
        return Files.isRegularFile(marker) && Files.size(marker)==36 &&
                carry.playerEffectWitness.equals(new String(Files.readAllBytes(marker),StandardCharsets.US_ASCII));
    }

    /** Record milk or death even when no effect from the archive exists in the native player. */
    public static void clearPlayerEffects(Path file) throws IOException {
        Carry carry=readCarry(file);
        if(carry==null || carry.playerEffectWitness==null || playerEffectsCleared(file,carry))return;
        carry.playerEffectsCleared=true;
        Path temp=Files.createTempFile(file.getParent(),"effects-",".tmp");
        try {
            Files.write(temp,carry.playerEffectWitness.getBytes(StandardCharsets.US_ASCII));
            SaveFiles.replace(temp,file.resolveSibling("player-effects-cleared"),false);
        } finally { Files.deleteIfExists(temp); }
    }

    private static final class PlayerDeathLocation {
        String witness, dimension;
        int x, y, z;

        String tag() throws IOException {
            if (dimension == null || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
                throw new IOException("Invalid player death dimension");
            return "{dimension:\"" + dimension + "\",pos:[I;" + x + "," + y + "," + z + "]}";
        }
    }

    public static String playerDeathLocation(Path file, Carry carry) throws IOException {
        Path marker = file.resolveSibling("player-last-death.json");
        if (!Files.exists(marker)) return null;
        try (Reader reader = Files.newBufferedReader(marker, StandardCharsets.UTF_8)) {
            PlayerDeathLocation mark = GSON.fromJson(reader, PlayerDeathLocation.class);
            return mark != null && Objects.equals(mark.witness, deathWitness(carry)) ? mark.tag() : null;
        } catch (RuntimeException invalid) { throw new IOException("Invalid player death location", invalid); }
    }

    private static String deathWitness(Carry carry) {
        return carry == null ? null : carry.playerEffectWitness;
    }

    public static void recordPlayerDeath(Path file, String dimension, int x, int y, int z) throws IOException {
        PlayerDeathLocation mark = new PlayerDeathLocation();
        mark.witness = deathWitness(readCarry(file));
        mark.dimension = dimension;
        mark.x = x; mark.y = y; mark.z = z;
        mark.tag();
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "player-last-death-", ".tmp");
        try {
            try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) { GSON.toJson(mark, writer); }
            SaveFiles.replace(temp, file.resolveSibling("player-last-death.json"), false);
        } finally { Files.deleteIfExists(temp); }
    }

    public static void validateRule(String key, String value, String nativeValue) throws IOException {
        if ("true".equals(nativeValue) || "false".equals(nativeValue)) {
            if (!"true".equals(value) && !"false".equals(value)) throw new IOException("Invalid boolean rule " + key);
        } else try { Integer.parseInt(value); } catch (NumberFormatException error) { throw new IOException("Invalid integer rule " + key, error); }
    }
}
