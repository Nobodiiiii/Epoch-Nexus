package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Split vanilla mob identities and their common persistent species fields. */
public final class ActorLifePayloads {
    private static final String OLDEST="1.7.10", NAMED="1.12.2", TRAILS="1.20.1";
    private static final String HORSE="minecraft:horse", DONKEY="minecraft:donkey", MULE="minecraft:mule";
    private static final String SKELETON="minecraft:skeleton", WITHER_SKELETON="minecraft:wither_skeleton";
    private static final String ZOMBIE="minecraft:zombie", ZOMBIE_VILLAGER="minecraft:zombie_villager";
    public static final UUID BABY_ZOMBIE_SPEED_UUID=UUID.fromString("b9766b59-9566-4402-bc1f-2ee2a276d836");
    private static final String OCELOT="minecraft:ocelot", CAT="minecraft:cat", WOLF="minecraft:wolf";
    private static final String[] HORSES={HORSE,DONKEY,MULE,"minecraft:zombie_horse","minecraft:skeleton_horse"};
    private static final String[] CATS={"tabby","black","red","siamese","british_shorthair","calico",
            "persian","ragdoll","white","jellie","all_black"};
    private static final Set<String> OWNED_PETS=new HashSet<>(Arrays.asList(CAT,OCELOT,WOLF,"minecraft:parrot"));
    private static final Set<String> FARM_ANIMALS=new HashSet<>(Arrays.asList(
            "minecraft:sheep","minecraft:pig","minecraft:cow","minecraft:mooshroom","minecraft:chicken",WOLF,CAT,OCELOT,
            "minecraft:rabbit","minecraft:llama","minecraft:parrot","minecraft:donkey","minecraft:mule",HORSE));

    private ActorLifePayloads() {}

    private static boolean legacy(String version) { return OLDEST.equals(version)||NAMED.equals(version); }
    private static int horseKind(String type) { return Arrays.asList(HORSES).indexOf(type); }

    static boolean splitSource(String registered,String version) {
        return (OLDEST.equals(version) && (horseKind(registered)>=0||SKELETON.equals(registered)||WITHER_SKELETON.equals(registered)
                ||ZOMBIE.equals(registered)||ZOMBIE_VILLAGER.equals(registered)))
                ||legacy(version)&&(CAT.equals(registered)||OCELOT.equals(registered));
    }

    public static String canonicalType(String registered,String source,SnbtFields tag) throws IOException {
        if (OLDEST.equals(source)) {
            int horse=horseKind(registered);
            if (horse>=0) return HORSES[number(tag,"Type",horse,0,4)];
            if (SKELETON.equals(registered)||WITHER_SKELETON.equals(registered))
                return number(tag,"SkeletonType",WITHER_SKELETON.equals(registered)?1:0,0,1)==0?SKELETON:WITHER_SKELETON;
            if (ZOMBIE.equals(registered)||ZOMBIE_VILLAGER.equals(registered))
                return flag(tag,"IsVillager",ZOMBIE_VILLAGER.equals(registered))?ZOMBIE_VILLAGER:ZOMBIE;
        }
        if (legacy(source)&&(CAT.equals(registered)||OCELOT.equals(registered)))
            return number(tag,"CatType",0,0,3)==0?OCELOT:CAT;
        return registered;
    }

    static String mergedType(String canonical,String target) {
        if (OLDEST.equals(target)) {
            if (horseKind(canonical)>=0) return "EntityHorse";
            if (WITHER_SKELETON.equals(canonical)) return "Skeleton";
            if (ZOMBIE_VILLAGER.equals(canonical)) return "Zombie";
            if (CAT.equals(canonical)) return "Ozelot";
        }
        return NAMED.equals(target)&&CAT.equals(canonical)?OCELOT:null;
    }

    static boolean requiredField(String type,String field) {
        int horse=horseKind(type);
        switch (field) {
            case "Type": case "Variant": case "ChestedHorse":
                return horse>=0;
            case "SkeletonType":
                return SKELETON.equals(type)||WITHER_SKELETON.equals(type);
            case "IsVillager":
                return ZOMBIE.equals(type)||ZOMBIE_VILLAGER.equals(type);
            case "IsBaby":
                return legacyZombieFamily(type)||"minecraft:drowned".equals(type);
            case "CatType": case "variant": case "Trusting":
                return CAT.equals(type)||OCELOT.equals(type);
            case "Age": case "InLove":
                return horse>=0||FARM_ANIMALS.contains(type);
            case "Sitting":
                return OWNED_PETS.contains(type);
            case "Tame": case "Tamed": case "Owner": case "OwnerUUID": case "OwnerMost": case "OwnerLeast":
            case "OwnerUUIDMost": case "OwnerUUIDLeast":
                return horse>=0||OWNED_PETS.contains(type);
            case "CollarColor":
                return CAT.equals(type)||WOLF.equals(type);
            case "Color": case "Sheared":
                return "minecraft:sheep".equals(type);
            case "Saddle":
                return "minecraft:pig".equals(type)||horse>=0;
            case "powered":
                return "minecraft:creeper".equals(type);
            case "Size":
                return "minecraft:slime".equals(type)||"minecraft:magma_cube".equals(type);
            default:
                return false;
        }
    }

    static boolean legacyZombieFamily(String type) {
        return ZOMBIE.equals(type)||ZOMBIE_VILLAGER.equals(type)||"minecraft:husk".equals(type)
                ||"minecraft:zombified_piglin".equals(type);
    }

    static boolean vanillaBabySpeed(String encoded) throws IOException {
        if (encoded==null) return false;
        SnbtFields modifier=SnbtFields.parse(encoded);
        return modifier.keys().size()==4 && "Baby speed boost".equals(modifier.get("Name"))
                && "0.5d".equalsIgnoreCase(modifier.raw("Amount")) && "1".equals(modifier.raw("Operation"))
                && modifier.has("UUID") && DragonFireballState.uuidArray(BABY_ZOMBIE_SPEED_UUID)
                .equals(modifier.raw("UUID").replaceAll("\\s+",""));
    }

    static void omitVerifiedBabySpeed(SnbtFields attribute) throws IOException {
        if (!attribute.has("Modifiers")) return;
        List<String> modifiers=SnbtFields.list(attribute.raw("Modifiers"));
        for (int i=0;i<modifiers.size();i++) {
            if (!vanillaBabySpeed(modifiers.get(i))) continue;
            modifiers.remove(i);
            attribute.raw("Modifiers",modifiers.isEmpty()?null:"["+String.join(",",modifiers)+"]");
            return;
        }
    }

    static void project(String type,String source,String target,SnbtFields tag) throws IOException {
        if (source.equals(target)) return;
        if (OLDEST.equals(target)&&Arrays.asList("minecraft:stray","minecraft:husk","minecraft:drowned",
                "minecraft:guardian","minecraft:elder_guardian").contains(type)
                ||NAMED.equals(target)&&"minecraft:drowned".equals(type))
            throw new IOException("Mob type is unavailable in " + target + ": " + type);
        int horse=horseKind(type);
        if (horse>=0) horse(tag,horse,source,target);
        if (SKELETON.equals(type)||WITHER_SKELETON.equals(type)) {
            if (OLDEST.equals(source)) tag.remove("SkeletonType");
            if (OLDEST.equals(target)) tag.raw("SkeletonType",WITHER_SKELETON.equals(type)?"1b":"0b");
        }
        if (ZOMBIE.equals(type)||ZOMBIE_VILLAGER.equals(type)) zombie(tag,type,source,target);
        if (CAT.equals(type)||OCELOT.equals(type)) cat(tag,type,source,target);
        if (horse>=0||OWNED_PETS.contains(type)&&(!OCELOT.equals(type)||legacy(source)||legacy(target)))
            owner(tag,horse>=0,target,OCELOT.equals(type)&&!legacy(target),
                    CAT.equals(type)&&(legacy(source)||legacy(target)));
        if (WOLF.equals(type)) wolf(tag,source,target);
        if (horse>=0||FARM_ANIMALS.contains(type)) {
            if (tag.has("Age")) tag.number("Age",number(tag,"Age",0,Integer.MIN_VALUE,Integer.MAX_VALUE));
            if (tag.has("InLove")) tag.number("InLove",number(tag,"InLove",0,0,Integer.MAX_VALUE));
        }
        if ("minecraft:sheep".equals(type)) {
            if (tag.has("Color")) tag.raw("Color",number(tag,"Color",0,0,15)+"b");
            normalizeFlag(tag,"Sheared");
        }
        if ("minecraft:pig".equals(type)) normalizeFlag(tag,"Saddle");
        if ("minecraft:creeper".equals(type)) normalizeFlag(tag,"powered");
        if (("minecraft:slime".equals(type)||"minecraft:magma_cube".equals(type))&&tag.has("Size"))
            tag.number("Size",number(tag,"Size",0,0,OLDEST.equals(target)?126:Integer.MAX_VALUE));
        leash(tag,target);
    }

    private static void horse(SnbtFields tag,int kind,String source,String target) throws IOException {
        if (OLDEST.equals(source)) {
            tag.remove("Type");
            // This legacy flag loads a plain, count-one saddle in the native EntityHorse reader.
            if (flag(tag,"Saddle",false)&&!tag.has("SaddleItem"))
                tag.raw("SaddleItem",NAMED.equals(target)?"{id:\"minecraft:saddle\",Count:1b,Damage:0s}"
                        :"{id:\"minecraft:saddle\",Count:1b}");
            tag.remove("Saddle");
            if (flag(tag,"HasReproduced",false)) throw new IOException("Horse reproduction flag requires its source version");
            tag.remove("HasReproduced");
        }
        if (OLDEST.equals(target)) tag.number("Type",kind);
        if (kind==0&&tag.has("Variant")) {
            int variant=number(tag,"Variant",0,0,0x406);
            if ((variant&255)>6) throw new IOException("Unrecognized horse coat");
            tag.number("Variant",variant);
        }
        if (kind!=0&&tag.has("Variant")) {
            if (number(tag,"Variant",0,0,Integer.MAX_VALUE)!=0) throw new IOException("Unrecognized split horse coat");
            if (!OLDEST.equals(target)) tag.remove("Variant");
        }
        boolean chested=flag(tag,"ChestedHorse",false), canChest=kind==1||kind==2;
        if (chested&&!canChest || tag.has("ArmorItem")&&kind!=0)
            throw new IOException("Horse storage does not match its identity");
        if (kind==0&&tag.has("ArmorItem")&&legacy(source)!=legacy(target)) horseArmor(tag,source,target);
        if (tag.has("ChestedHorse")&&!canChest&&!OLDEST.equals(target)) tag.remove("ChestedHorse");
        if (tag.has("Items")) {
            boolean[] used=new boolean[17];
            for (String raw:SnbtFields.list(tag.raw("Items"))) {
                SnbtFields stack=SnbtFields.parse(raw);
                int slot=number(stack,"Slot",-1,2,16);
                if (!chested||slot<2||used[slot]||!stack.has("id")||number(stack,"Count",0,1,127)<=0)
                    throw new IOException("Invalid horse inventory slot");
                used[slot]=true;
            }
            if (!chested) tag.remove("Items");
        }
    }

    private static void horseArmor(SnbtFields data,String source,String target) throws IOException {
        boolean numeric=OLDEST.equals(source);
        String equipment=numeric?"Equipment":"ArmorItems", chances=numeric?"DropChances":"ArmorDropChances";
        int chest=numeric?3:2, count=numeric?5:4;
        if (!data.has(equipment)) return;
        java.util.List<String> slots=SnbtFields.list(data.raw(equipment));
        if (slots.size()!=count) throw new IOException("Invalid horse equipment list");
        SnbtFields worn=SnbtFields.parse(slots.get(chest));
        SnbtFields armor=data.compound("ArmorItem");
        java.util.List<String> drops=SnbtFields.list(data.raw(chances));
        if (data.has(chances)&&drops.size()!=count) throw new IOException("Invalid horse equipment drop chances");
        if (legacy(target)) {
            if (worn.empty()) return;
            // Modern horses mirror their inventory armor into the chest equipment slot with zero drop chance.
            if (!worn.toString().equals(armor.toString())||drops.size()!=count||!drops.get(chest).matches("[-+]?0+(?:\\.0+)?[fF]"))
                throw new IOException("Unverified horse armor in the equipment slot");
            slots.set(chest,"{}");
        } else {
            if (!worn.empty()) throw new IOException("Legacy horse has independent chest equipment");
            slots.set(chest,armor.toString());
            if (data.has(chances)) {
                drops.set(chest,"0.0f");
                data.raw(chances,"["+String.join(",",drops)+"]");
            }
        }
        data.raw(equipment,"["+String.join(",",slots)+"]");
    }

    private static void zombie(SnbtFields tag,String type,String source,String target) throws IOException {
        boolean villager=ZOMBIE_VILLAGER.equals(type);
        if (OLDEST.equals(source)) tag.remove("IsVillager");
        if (OLDEST.equals(target)&&villager) tag.raw("IsVillager","1b");
        if (!villager&&OLDEST.equals(source)) discardDefault(tag,"ConversionTime",-1);
        if (!villager||legacy(source)==legacy(target)&&!OLDEST.equals(source)&&!OLDEST.equals(target)) return;
        if (legacy(target)) {
            if (tag.has("VillagerData")) {
                SnbtFields data=tag.compound("VillagerData");
                if (data.keys().size()!=3||!"minecraft:plains".equals(data.get("type"))
                        ||!"minecraft:farmer".equals(data.get("profession"))||number(data,"level",0,1,1)!=1)
                    throw new IOException("Zombie villager profession requires its source version");
                tag.remove("VillagerData");
            }
            discardDefault(tag,"Xp",0);
            discardEmpty(tag,"Offers"); discardEmpty(tag,"Gossips");
        }
        if (OLDEST.equals(target)||!legacy(target)) {
            discardDefault(tag,"Profession",0);
            if (tag.has("ProfessionName")&&!"minecraft:farmer".equals(tag.get("ProfessionName")))
                throw new IOException("Zombie villager profession requires its source version");
            tag.remove("ProfessionName");
        }
        if (!legacy(target)&&!tag.has("VillagerData"))
            tag.raw("VillagerData","{type:\"minecraft:plains\",profession:\"minecraft:farmer\",level:1}");
        if (OLDEST.equals(target)&&tag.has("ConversionPlayer"))
            throw new IOException("Zombie villager conversion owner requires its source version");
        if (tag.has("ConversionPlayer")&&legacy(source)!=legacy(target))
            throw new IOException("Zombie villager conversion owner requires native validation");
    }

    private static void cat(SnbtFields tag,String type,String source,String target) throws IOException {
        boolean cat=CAT.equals(type);
        if (!cat) {
            if (legacy(target)) {
                if (flag(tag,"Trusting",false)) throw new IOException("Trusting ocelot requires its source version");
                tag.remove("Trusting"); tag.number("CatType",0);
            } else if (legacy(source)) tag.remove("CatType");
            return;
        }
        int variant;
        if (TRAILS.equals(source)) {
            String key=tag.get("variant");
            if (!key.startsWith("minecraft:")) throw new IOException("Unknown cat coat");
            variant=Arrays.asList(CATS).indexOf(key.substring("minecraft:".length()));
        } else variant=number(tag,"CatType",-1,0,CATS.length-1);
        if (variant<0||legacy(target)&&(variant<1||variant>3)) throw new IOException("Cat coat is unavailable in " + target);
        tag.remove("CatType"); tag.remove("variant");
        if (TRAILS.equals(target)) tag.put("variant","minecraft:"+CATS[variant]);
        else tag.number("CatType",variant);
        if (legacy(target)) discardDefault(tag,"CollarColor",14);
    }

    private static void wolf(SnbtFields tag,String source,String target) throws IOException {
        // 1.7.10 converts dye damage to wool metadata; only 1.12.2 saves the inverse dye index.
        if (NAMED.equals(source)!=NAMED.equals(target) && tag.has("CollarColor"))
            tag.raw("CollarColor",(15-number(tag,"CollarColor",0,0,15))+"b");
        if (legacy(source)==legacy(target)) return;
        if (legacy(source)) {
            if (flag(tag,"Angry",false)) throw new IOException("Wolf anger requires its source version");
            tag.remove("Angry");
        } else {
            discardDefault(tag,"AngerTime",0);
            if (tag.has("AngryAt")) throw new IOException("Wolf anger target requires its source version");
        }
    }

    private static void owner(SnbtFields tag,boolean horse,String target,boolean wildOcelot,boolean legacyCat) throws IOException {
        UUID owner=null;
        String legacyName=null;
        if (tag.has("OwnerUUID")&&!tag.get("OwnerUUID").isEmpty()) owner=NbtUuid.read(tag,"OwnerUUID");
        if (tag.has("Owner")&&!tag.get("Owner").isEmpty()) {
            try { owner=agree(owner,NbtUuid.read(tag,"Owner")); }
            catch (IOException invalid) {
                String value=tag.get("Owner");
                if (!value.matches("[A-Za-z0-9_]{1,16}")) throw invalid;
                legacyName=value;
            }
        }
        for (String prefix:Arrays.asList("Owner","OwnerUUID")) {
            String most=prefix+"Most",least=prefix+"Least";
            if (tag.has(most)||tag.has(least)) owner=agree(owner,NbtUuid.readPair(tag,most,least));
            tag.remove(most); tag.remove(least);
        }
        if (owner==null&&(legacyName!=null||legacyCat)) throw new IOException("Mob owner has no authoritative UUID");
        if (!horse) {
            boolean tame=flag(tag,"Tame",owner!=null), tamed=flag(tag,"Tamed",owner!=null);
            if (tame!=(owner!=null)||tamed!=(owner!=null)) throw new IOException("Conflicting tame state and owner");
            tag.remove("Tame"); tag.remove("Tamed");
        } else normalizeFlag(tag,"Tame");
        tag.remove("Owner"); tag.remove("OwnerUUID");
        if (wildOcelot) {
            if (owner!=null||flag(tag,"Sitting",false)) throw new IOException("Old ocelot carries a tame state");
            tag.remove("Sitting");
        } else if (legacy(target)) {
            if (owner!=null || !horse || OLDEST.equals(target)) tag.put("OwnerUUID",owner==null?"":owner.toString());
        } else if (owner!=null) tag.raw("Owner",NbtUuid.intArray(owner));
        normalizeFlag(tag,"Sitting");
    }

    private static UUID agree(UUID first,UUID second) throws IOException {
        if (first!=null&&!first.equals(second)) throw new IOException("Conflicting mob owner UUIDs");
        return second;
    }

    private static void leash(SnbtFields tag,String target) throws IOException {
        if (!tag.has("Leash")&&!tag.has("Leashed")) return;
        boolean active=flag(tag,"Leashed",tag.has("Leash"));
        if (active!=tag.has("Leash")) throw new IOException("Leash flag and anchor disagree");
        if (active) {
            SnbtFields anchor=tag.compound("Leash");
            if (!anchor.keys().equals(new HashSet<>(Arrays.asList("X","Y","Z"))))
                throw new IOException("Leash entity anchor cannot be verified");
            anchor.number("X",number(anchor,"X",0,-30_000_000,30_000_000));
            anchor.number("Y",number(anchor,"Y",0,legacy(target)||"1.16.5".equals(target)?0:-64,
                    legacy(target)||"1.16.5".equals(target)?255:319));
            anchor.number("Z",number(anchor,"Z",0,-30_000_000,30_000_000));
            tag.raw("Leash",anchor.toString());
        }
        if (legacy(target)) tag.raw("Leashed",active?"1b":"0b"); else tag.remove("Leashed");
    }

    private static void discardDefault(SnbtFields tag,String field,int value) throws IOException {
        if (!tag.has(field)) return;
        if (number(tag,field,value,Integer.MIN_VALUE,Integer.MAX_VALUE)!=value)
            throw new IOException("Nondefault mob field requires its source version: " + field);
        tag.remove(field);
    }

    private static void discardEmpty(SnbtFields tag,String field) throws IOException {
        if (!tag.has(field)) return;
        String raw=tag.raw(field);
        if (!("[]".equals(raw)||"{}".equals(raw))) throw new IOException("Mob data requires its source version: " + field);
        tag.remove(field);
    }

    private static int number(SnbtFields tag,String key,int fallback,int min,int max) throws IOException {
        if (!tag.has(key)) return fallback;
        if (!tag.raw(key).matches("[-+]?[0-9]+[bBsS]?")) throw new IOException("Invalid mob field " + key);
        int value=tag.integer(key,fallback);
        if (value<min||value>max) throw new IOException("Unrepresentable mob field " + key);
        return value;
    }

    private static boolean flag(SnbtFields tag,String key,boolean fallback) throws IOException {
        if (!tag.has(key)) return fallback;
        if ("true".equals(tag.raw(key))) return true;
        if ("false".equals(tag.raw(key))) return false;
        return number(tag,key,0,0,1)==1;
    }

    private static void normalizeFlag(SnbtFields tag,String key) throws IOException {
        if (tag.has(key)) tag.raw(key,flag(tag,key,false)?"1b":"0b");
    }
}
