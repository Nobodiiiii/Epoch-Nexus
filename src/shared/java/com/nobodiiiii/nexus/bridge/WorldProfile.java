package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;

/** Native world settings, independent of camera, player and launcher profile. Missing fields belong to a different capability set. */
public final class WorldProfile {
    public long seed;
    public Map<String,String> values = new TreeMap<>();
    public void set(String name, Number value) { values.put(name,value.toString()); }
    public void set(String name, boolean value) { values.put(name,value?"1":"0"); }
    public int integer(String name) { return Integer.parseInt(values.get(name)); }
    public long time(String name) { return Long.parseLong(values.get(name)); }
    public double number(String name) { return Double.parseDouble(values.get(name)); }
    public void validate() throws IOException {
        try {
            int difficulty=integer("Difficulty"), mode=integer("GameType");
            if (difficulty<0 || difficulty>3 || mode<0 || mode>3 || values.size()>32) throw new IllegalArgumentException();
            for (String value:values.values()) if (!Double.isFinite(Double.parseDouble(value))) throw new IllegalArgumentException();
            integer("SpawnX"); integer("SpawnY"); integer("SpawnZ");
            for (String name:Arrays.asList("hardcore","allowCommands","DifficultyLocked"))
                if (values.containsKey(name) && !Arrays.asList("0","1").contains(values.get(name))) throw new IllegalArgumentException();
        } catch (RuntimeException invalid) { throw new IOException("Invalid world settings",invalid); }
    }
}
