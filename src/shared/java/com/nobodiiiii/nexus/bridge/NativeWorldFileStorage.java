package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Enumerates world-global maps from both the native cache and the data directory. */
public final class NativeWorldFileStorage {
    private static final Pattern MAP=Pattern.compile("map_(0|[1-9][0-9]{0,9})");

    public interface Access<M,B> {
        Path folder();
        Collection<String> cachedNames();
        int highWater();
        int maxId();
        M map(String name);
        String mapTag(M map) throws Exception;
        M prepareMap(String name,String body) throws Exception;
        void putMap(String name,M map);
        void maskMap(String name);
        void reserve(int highWater) throws Exception;
        String scoreboard() throws Exception;
        B prepareScoreboard(String body) throws Exception;
        void putScoreboard(B board);
    }

    @FunctionalInterface
    public interface Prepared { void apply() throws Exception; }

    private NativeWorldFileStorage() {}

    @SuppressWarnings("unchecked")
    public static <T> Map<String,T> existingMap(Object owner,Class<?> nativeClass,String name,String srg) {
        for (String fieldName:Arrays.asList(name,srg)) try {
            Field field=nativeClass.getDeclaredField(fieldName);
            field.setAccessible(true);
            return (Map<String,T>)field.get(owner);
        } catch (NoSuchFieldException unavailable) {
            // Forge uses SRG names outside the test runtime.
        } catch (IllegalAccessException invalid) {
            throw new IllegalStateException("Can't read native world data field "+fieldName,invalid);
        }
        throw new IllegalStateException("Missing native world data field "+name);
    }

    public static Collection<String> loadedMaps(Map<String,?> cache,Class<?> type) {
        Collection<String> names=new ArrayList<>();
        for (Map.Entry<String,?> entry:cache.entrySet())
            if (type.isInstance(entry.getValue())) names.add(entry.getKey());
        return names;
    }

    public static <M,B> WorldFileData.Native capture(Access<M,B> access) throws Exception {
        WorldFileData.Native files=new WorldFileData.Native();
        SortedSet<Integer> ids=ids(access);
        files.mapHighWater=highWater(access,ids);
        for (int id:ids) {
            String name="map_"+id;
            M map=access.map(name);
            if (map!=null) files.maps.put(id,access.mapTag(map));
        }
        files.scoreboard=access.scoreboard();
        return files;
    }

    public static <M,B> Prepared prepare(Access<M,B> access,WorldFileData.Native files) throws Exception {
        SortedSet<Integer> local=ids(access);
        int counter=Math.max(highWater(access,local),files.mapHighWater);
        if (counter>=access.maxId())
            throw new IOException("Native map counter is exhausted; another map would wrap into an existing ID");
        Map<String,M> maps=new LinkedHashMap<>();
        for (Map.Entry<Integer,String> entry:files.maps.entrySet()) {
            int id=entry.getKey();
            if (id<0 || id>counter) throw new IOException("Map ID outside the reserved native counter");
            String key="map_"+id;
            maps.put(key,access.prepareMap(key,entry.getValue()));
            local.remove(id);
        }
        B board=access.prepareScoreboard(files.scoreboard);
        // The shared carry and native plan must compare against the counter the game actually uses.
        files.mapHighWater=counter;
        return ()->{
            access.reserve(counter);
            for (int id:local) access.maskMap("map_"+id);
            maps.forEach(access::putMap);
            access.putScoreboard(board);
        };
    }

    private static int highWater(Access<?,?> access,SortedSet<Integer> ids) throws IOException {
        int counter=access.highWater();
        if (counter < -1 || counter>access.maxId()) throw new IOException("Invalid or wrapped native map counter");
        return ids.isEmpty()?counter:Math.max(counter,ids.last());
    }

    private static SortedSet<Integer> ids(Access<?,?> access) throws IOException {
        SortedSet<Integer> ids=new TreeSet<>();
        for (String name:access.cachedNames()) add(name,access.maxId(),ids);
        Path folder=access.folder();
        if (Files.isDirectory(folder)) try (DirectoryStream<Path> files=Files.newDirectoryStream(folder,"map_*.dat")) {
            for (Path file:files) if (Files.isRegularFile(file)) {
                String name=file.getFileName().toString();
                add(name.substring(0,name.length()-4),access.maxId(),ids);
            }
        }
        return ids;
    }

    private static void add(String name,int maximum,Set<Integer> ids) {
        Matcher match=MAP.matcher(name);
        if (!match.matches()) return;
        long id=Long.parseLong(match.group(1));
        if (id<=maximum) ids.add((int)id);
    }
}
