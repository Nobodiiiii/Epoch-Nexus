package com.nobodiiiii.nexus;

import com.google.common.cache.Cache;
import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraftforge.common.ForgeChunkManager;

import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Only Nexus-created guest columns can become empty carriers. Keep object identity
 * on the native thread. Storage probes inspect the Anvil index and raw NBT only. */
final class LegacyCarriers {
    static final String MARKER = "NexusTerrainCarrier";
    private static final Field DORMANT = NativeField.find("Forge dormant chunk cache",ForgeChunkManager.class,"dormantChunkCache");
    private static final Set<String> LEVEL = new HashSet<>(Arrays.asList("xPos","zPos","LastUpdate",
        "HeightMap","TerrainPopulated","LightPopulated","InhabitedTime","Sections","Biomes",
        "Entities","TileEntities","TileTicks",LegacyAnvil.EXTRA_TAG));
    private static final Set<String> SECTION = new HashSet<>(Arrays.asList("Y","Blocks","Data","Add","SkyLight","BlockLight"));
    final LegacyAnvil anvil;
    private volatile Cache<?,?> dormant;
    private static final class Carrier {
        byte[] biomes;
        boolean retired;

        void cache(int slot,int value) {
            if (biomes==null) {
                biomes=new byte[256];
                Arrays.fill(biomes,(byte)-1);
            }
            biomes[slot]=(byte)value;
        }
        boolean matches(byte[] values) {
            return biomes==null ? uniform(values,256,-1) : Arrays.equals(values,biomes);
        }
    }
    private final Map<Chunk,Carrier> carriers = new WeakHashMap<>();
    private final Set<Chunk> generated = Collections.newSetFromMap(new WeakHashMap<>());

    LegacyCarriers(AnvilChunkLoader loader) { anvil=new LegacyAnvil(loader); }

    static long key(int x,int z) { return (x & 0xffffffffL) | ((long)z << 32); }

    boolean cached(long key) {
        Cache<?,?> cache=dormant;
        return cache!=null && cache.asMap().containsKey(key);
    }

    boolean available(int x,int z,boolean guest) throws IOException {
        long pos=key(x,z);
        if (anvil.busy(x,z) || cached(pos)) return false;
        if (!anvil.present(x,z)) return !anvil.busy(x,z) && !cached(pos);
        if (!guest) return false;
        try (DataInputStream in=anvil.open(x,z)) {
            if (in==null) throw new IOException("旧版区块索引存在但无法读取 "+x+","+z);
            NBTTagCompound data=CompressedStreamTools.read(in);
            return data.getBoolean(MARKER) && pristine(data,x,z) && !anvil.busy(x,z) && !cached(pos);
        }
    }

    private static boolean emptyList(NBTTagCompound tag,String key) {
        return tag.getTag(key) instanceof NBTTagList && ((NBTTagList)tag.getTag(key)).tagCount()==0;
    }

    private static boolean uniform(byte[] bytes,int size,int value) {
        if (bytes.length!=size) return false;
        for (byte b:bytes) if (b!=value) return false;
        return true;
    }

    /** Additional root metadata belongs to Forge's original load/save event. Native
     * level payloads and Nexus receipts cannot be transferred to another object. */
    private static boolean pristine(NBTTagCompound data,int x,int z) {
        if (data.hasKey("EpochNexusBoundary") || !data.hasKey("Level",10)) return false;
        NBTTagCompound level=data.getCompoundTag("Level");
        if (!LEVEL.containsAll(LegacyBlocks.keys(level)) || !level.hasKey("xPos",3) || !level.hasKey("zPos",3)
                || level.getInteger("xPos")!=x || level.getInteger("zPos")!=z
                || !emptyList(level,"Entities") || !emptyList(level,"TileEntities")
                || level.hasKey("TileTicks") && !emptyList(level,"TileTicks")
                || level.hasKey("ForgeCaps") && (!level.hasKey("ForgeCaps",10) || !LegacyBlocks.keys(level.getCompoundTag("ForgeCaps")).isEmpty())
                || level.getByteArray("Biomes").length!=256 || !level.hasKey("Sections",9)) return false;
        NBTTagList sections=(NBTTagList)level.getTag("Sections");
        for (int i=0;i<sections.tagCount();i++) {
            NBTTagCompound page=sections.getCompoundTagAt(i);
            if (!SECTION.containsAll(LegacyBlocks.keys(page)) || !uniform(page.getByteArray("Blocks"),4096,0)
                    || !uniform(page.getByteArray("Data"),2048,0)
                    || page.hasKey("Add") && !uniform(page.getByteArray("Add"),2048,0)) return false;
        }
        return true;
    }

    boolean carrier(Chunk chunk) { return carriers.containsKey(chunk); }
    void created(Chunk chunk) { carriers.put(chunk,new Carrier()); }
    void loaded(Chunk chunk) {
        Carrier carrier=new Carrier();
        carrier.biomes=chunk.getBiomeArray().clone();
        carriers.put(chunk,carrier);
    }

    void cache(Chunk chunk,int index,int value) {
        Carrier carrier=carriers.get(chunk);
        if (carrier!=null) carrier.cache(index,value);
    }

    // Forge may clear the live entity maps in storeChunkNBT. A failed entity or
    // capability serializer must never make a carrier appear empty.
    void beforeSave(Chunk chunk,NBTTagCompound level) {
        Carrier carrier=carriers.get(chunk);
        if (carrier!=null) {
            if (!LegacyAnvil.empty(chunk,level)) carriers.remove(chunk);
            else carrier.retired=false;
        }
    }

    void saving(Chunk chunk,NBTTagCompound data) {
        data.removeTag(MARKER);
        Carrier carrier=carriers.get(chunk);
        if (carrier==null) return;
        NBTTagCompound level=data.getCompoundTag("Level");
        if (!LegacyAnvil.empty(chunk,level) || !pristine(data,LegacyAnvil.x(chunk),LegacyAnvil.z(chunk)) || !carrier.matches(level.getByteArray("Biomes"))) {
            carriers.remove(chunk);
            return;
        }
        data.setBoolean(MARKER,true);
        carrier.retired=!LegacyAnvil.loaded(chunk);
    }

    boolean removed(Chunk chunk) {
        Carrier carrier=carriers.get(chunk);
        if (carrier==null || !carrier.retired || DORMANT==null || !carrier.matches(chunk.getBiomeArray())) return false;
        // A nonserializable attachment can outlive unload. Do not evict or claim a
        // dormant object. Its own cache expiry makes the persisted column eligible.
        try {
            dormant=(Cache<?,?>)((Map<?,?>)DORMANT.get(null)).get(LegacyAnvil.world(chunk));
        } catch (IllegalAccessException | ClassCastException error) {
            NativeField.warn("Forge dormant chunk cache",error);
            return false;
        }
        return true;
    }

    boolean candidate(Chunk chunk,NBTTagCompound data) {
        return pristine(data,LegacyAnvil.x(chunk),LegacyAnvil.z(chunk)) && LegacyAnvil.empty(chunk,data.getCompoundTag("Level"));
    }

    void generated(Chunk chunk) { generated.add(chunk); }
    boolean fresh(Chunk chunk) { return generated.remove(chunk); }
}
