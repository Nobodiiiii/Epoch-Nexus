package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Explicit vanilla gameplay fields; identity, inventory and world coordinates are separate. */
public final class PlayerCompatibility {
    public static boolean extension(String field) {
        return field.indexOf(':')>=0 || field.equals("ForgeCaps") || field.equals("ForgeData") || field.equals("NeoForgeData") ||
                field.equals("PlayerPersisted") || field.equals("Persisted");
    }
    private PlayerCompatibility() {}
    public static final String[] LEGACY_EFFECTS={"","speed","slowness","haste","mining_fatigue","strength","instant_health","instant_damage","jump_boost","nausea","regeneration","resistance","fire_resistance","water_breathing","invisibility","blindness","night_vision","hunger","weakness","poison","wither","health_boost","absorption","saturation"};
    public static final List<String> FIELDS = Collections.unmodifiableList(Arrays.asList(
        "Health","AbsorptionAmount","Air","Fire","FallDistance","OnGround","Motion",
        "foodLevel","foodTickTimer","foodExhaustionLevel","foodSaturationLevel",
        "XpLevel","XpP","XpTotal","XpSeed","Score","abilities","EnderItems",
        "ActiveEffects","Attributes","SpawnX","SpawnY","SpawnZ","SpawnForced",
        "SpawnDimension","SpawnAngle","HurtTime","DeathTime","LastDeathLocation","PortalCooldown","playerGameType"));
    private static final List<String> SPAWN = Arrays.asList("SpawnX","SpawnY","SpawnZ","SpawnForced","SpawnDimension","SpawnAngle");
    private static final List<String> EFFECT_EXTENSIONS = Arrays.asList("FactorCalculationData","HiddenEffect","ShowIcon","ShowParticles");
    private static final List<String> MODE_ABILITIES = Arrays.asList("flying","mayfly","invulnerable","instabuild","mayBuild");
    private static final Set<String> WITNESSED = new HashSet<>(Arrays.asList("ActiveEffects","Attributes","playerGameType","abilities"));

    /** Replaces portable fields in a copy of the current native player tag. */
    public static void overlay(Predicate<String> present, Consumer<String> copy, Consumer<String> remove) {
        for (String key:FIELDS) {
            if (present.test(key)) copy.accept(key);
            else remove.accept(key);
        }
    }

    public static String projectPlayer(String text, boolean spectator, boolean dimensionalRespawn) throws IOException {
        SnbtFields player=SnbtFields.parse(text);
        int mode=player.integer("playerGameType",0);
        if(mode<0 || mode>3)throw new IOException("Invalid player game mode");
        if(!spectator && mode==3) {
            player.number("playerGameType",1);
            SnbtFields abilities=player.compound("abilities");
            for(String key:MODE_ABILITIES)abilities.raw(key,"1b");
            player.raw("abilities",abilities.toString());
        }
        if(player.has("SpawnDimension")) {
            String dimension=player.get("SpawnDimension");
            if(!dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))throw new IOException("Invalid respawn dimension");
            if(dimensionalRespawn ? !java.util.Set.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end").contains(dimension) : !"minecraft:overworld".equals(dimension))
                for(String key:SPAWN)player.remove(key);
        }
        return player.toString();
    }
    private static final String[][] ATTRIBUTES = {
        {"max_health","maxHealth"},{"follow_range","followRange"},{"knockback_resistance","knockbackResistance"},
        {"movement_speed","movementSpeed"},{"attack_damage","attackDamage"},{"attack_speed","attackSpeed"},
        {"armor_toughness","armorToughness"},{"flying_speed","flyingSpeed"},{"armor","armor"},{"luck","luck"}
    };
    public static String canonicalAttribute(String name) {
        if(name.equals("zombie.spawnReinforcements"))return "minecraft:zombie.spawn_reinforcements";
        if(name.equals("horse.jumpStrength"))return "minecraft:horse.jump_strength";
        if(name.equals("forge:block_reach"))return "forge:reach_distance";
        if(name.equals("forge.swimSpeed"))return "forge:swim_speed";
        if(name.equals("generic.reachDistance"))return "forge:reach_distance";
        for(String[] pair:ATTRIBUTES) if(name.equals("generic."+pair[1])) return "minecraft:generic."+pair[0];
        return name;
    }
    public static String legacyAttribute(String name) {
        name=canonicalAttribute(name);
        if(name.equals("minecraft:zombie.spawn_reinforcements"))return "zombie.spawnReinforcements";
        if(name.equals("minecraft:horse.jump_strength"))return "horse.jumpStrength";
        if(name.equals("forge:swim_speed"))return "forge.swimSpeed";
        if(name.equals("forge:reach_distance"))return "generic.reachDistance";
        for(String[] pair:ATTRIBUTES) if(name.equals("minecraft:generic."+pair[0])) return "generic."+pair[1];
        return name;
    }
    /** Restore only fields the target could not store, never effects that expired in play. */
    public static <T> void restoreMissing(Map<String,T> current, Map<String,T> original, Map<String,T> applied) {
        boolean sameSpawn=true;
        for(String key:Arrays.asList("SpawnX","SpawnY","SpawnZ","SpawnForced","SpawnDimension"))
            if(!Objects.equals(current.get(key),applied.get(key)))sameSpawn=false;
        for(String key:FIELDS) if(!WITNESSED.contains(key)&&original.containsKey(key)&&!applied.containsKey(key)&&!current.containsKey(key)
            &&(!key.startsWith("Spawn")||sameSpawn))current.put(key,original.get(key));
    }

    public static String restorePlayer(String text, WorldExtras.Carry carry, long tick, boolean effectsCleared) throws IOException {
        return restorePlayer(text, carry, tick, effectsCleared, null);
    }

    public static String restorePlayer(String text, WorldExtras.Carry carry, long tick, boolean effectsCleared,
                                       String deathLocation) throws IOException {
        if((carry==null || carry.playerOriginal==null) && deathLocation==null)return text;
        SnbtFields current=SnbtFields.parse(text);
        if(deathLocation!=null)current.raw("LastDeathLocation",deathLocation);
        if(carry==null || carry.playerOriginal==null)return current.toString();
        SnbtFields original=SnbtFields.parse(carry.playerOriginal);
        SnbtFields projected=SnbtFields.parse(carry.playerApplied);
        Map<String,String> missing=new HashMap<>(), before=new HashMap<>(), witness=new HashMap<>();
        for(String key:FIELDS) {
            if(current.has(key))missing.put(key,current.raw(key));
            if(original.has(key))before.put(key,original.raw(key));
            if(projected.has(key))witness.put(key,projected.raw(key));
        }
        restoreMissing(missing,before,witness);
        missing.forEach(current::raw);
        if(original.integer("playerGameType",-1)==3 && projected.integer("playerGameType",-1)==1
                && current.integer("playerGameType",-1)==1) {
            current.number("playerGameType",3);
            SnbtFields abilities=current.compound("abilities"), previous=original.compound("abilities");
            for(String key:MODE_ABILITIES)abilities.raw(key,previous.raw(key));
            current.raw("abilities",abilities.toString());
        }
        restoreAttributes(current,original,projected);
        if(!effectsCleared && deathLocation==null && carry.playerEffectWitness!=null)
            restoreEffects(current,original,projected,Math.max(0,tick-carry.playerAppliedAt));
        return current.toString();
    }

    @FunctionalInterface
    public interface EffectReader<T> { T read(String effect) throws Exception; }

    public static <T> List<T> projectEffects(String effects, boolean infinite, EffectReader<T> reader) throws IOException {
        List<T> accepted=new ArrayList<>();
        for(SnbtFields effect:entries(effects,"Id").values()) {
            int duration=effect.integer("Duration",0);
            if(duration < -1)throw new IOException("Invalid effect duration");
            if(duration==-1 && !infinite)effect.number("Duration",Integer.MAX_VALUE);
            T nativeEffect=readEffect(reader,effect);
            // Retry without extensions that this native loader cannot preserve.
            for(String key:EFFECT_EXTENSIONS) {
                if(nativeEffect!=null)break;
                if(effect.has(key)) {
                    effect.remove(key);
                    nativeEffect=readEffect(reader,effect);
                }
            }
            if(nativeEffect!=null)accepted.add(nativeEffect);
        }
        return accepted;
    }

    private static <T> T readEffect(EffectReader<T> reader, SnbtFields effect) {
        try { return reader.read(effect.toString()); }
        catch(Exception unavailable) { return null; }
    }

    private static Map<String,SnbtFields> entries(String list, String key) throws IOException {
        Map<String,SnbtFields> result=new LinkedHashMap<>();
        if(list!=null)for(String value:SnbtFields.list(list)) {
            SnbtFields entry=SnbtFields.parse(value);
            String id=entry.get(key);
            if(id.isEmpty() || result.put(id,entry)!=null)throw new IOException("Invalid player list entry: "+key);
        }
        return result;
    }

    private static void writeEntries(SnbtFields player, String key, Map<String,SnbtFields> values) {
        if(values.isEmpty())return;
        StringJoiner result=new StringJoiner(",","[","]");
        for(SnbtFields value:values.values())result.add(value.toString());
        player.raw(key,result.toString());
    }

    private static boolean same(SnbtFields left, SnbtFields right) {
        if(left==null || right==null)return left==right;
        if(!left.keys().equals(right.keys()))return false;
        for(String key:left.keys())if(!Objects.equals(left.raw(key),right.raw(key)))return false;
        return true;
    }

    private static void restoreAttributes(SnbtFields current, SnbtFields original, SnbtFields projected) throws IOException {
        Map<String,SnbtFields> now=entries(current.raw("Attributes"),"Name");
        Map<String,SnbtFields> before=entries(original.raw("Attributes"),"Name");
        Map<String,SnbtFields> witness=entries(projected.raw("Attributes"),"Name");
        for(Map.Entry<String,SnbtFields> entry:before.entrySet()) {
            String name=entry.getKey();
            SnbtFields applied=witness.get(name), old=entry.getValue();
            if(!sameAttribute(old,applied) && sameAttribute(now.get(name),applied))now.put(name,old);
        }
        writeEntries(current,"Attributes",now);
    }

    private static boolean sameAttribute(SnbtFields left, SnbtFields right) throws IOException {
        if(left==null || right==null)return left==right;
        Set<Map<String,String>> leftModifiers=modifiers(left), rightModifiers=modifiers(right);
        SnbtFields base=left.copy(), witness=right.copy();
        base.remove("Modifiers");witness.remove("Modifiers");
        return same(base,witness) && leftModifiers.equals(rightModifiers);
    }

    private static Set<Map<String,String>> modifiers(SnbtFields attribute) throws IOException {
        Set<Map<String,String>> result=new HashSet<>();
        if(attribute.has("Modifiers"))for(String value:SnbtFields.list(attribute.raw("Modifiers"))) {
            SnbtFields modifier=SnbtFields.parse(value);
            Map<String,String> fields=new HashMap<>();
            for(String key:modifier.keys())fields.put(key,modifier.raw(key));
            result.add(fields);
        }
        return result;
    }

    private static void restoreEffects(SnbtFields current, SnbtFields original, SnbtFields projected, long elapsed) throws IOException {
        Map<String,SnbtFields> now=entries(current.raw("ActiveEffects"),"Id");
        Map<String,SnbtFields> before=entries(original.raw("ActiveEffects"),"Id");
        Map<String,SnbtFields> witness=entries(projected.raw("ActiveEffects"),"Id");
        for(Map.Entry<String,SnbtFields> entry:before.entrySet()) {
            String id=entry.getKey();
            SnbtFields active=now.get(id), applied=witness.get(id), old=entry.getValue();
            if(active==null && applied==null) {
                now.put(id,old);
                continue;
            }
            if(active==null || applied==null || !continuous(active,applied,elapsed))continue;
            for(String key:EFFECT_EXTENSIONS)
                if(old.has(key) && !Objects.equals(old.raw(key),applied.raw(key)))active.raw(key,old.raw(key));
            if(old.integer("Duration",0)==-1 && applied.integer("Duration",0)!=-1)active.number("Duration",-1);
        }
        writeEntries(current,"ActiveEffects",now);
    }

    private static boolean continuous(SnbtFields active, SnbtFields applied, long elapsed) throws IOException {
        SnbtFields current=active.copy(), baseline=applied.copy();
        // The factor interpolator is live native state even while the effect is unchanged.
        for(String key:Arrays.asList("Duration","FactorCalculationData","HiddenEffect")) {
            current.remove(key);
            baseline.remove(key);
        }
        int first=applied.integer("Duration",0), remaining=active.integer("Duration",0);
        return same(current,baseline) && (first==-1 ? remaining==-1 :
                remaining>0 && Math.abs((long)first-remaining-elapsed)<=1);
    }
}
