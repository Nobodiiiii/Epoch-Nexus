package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.ModIdentity;
import java.io.IOException;
import java.util.*;

/** Joint state/payload migrations. Unknown fields are never consumed by a known-field migration. */
public final class BlockPayloads {
    public static final String LEGACY_CHEST_NAME = "NexusLegacyChestName";
    private static final String SOURCE_VERSION = "NexusBlockPayloadVersion";
    private static final Set<String> WHOLE_BLOCK_TILES = new HashSet<>(Arrays.asList(
            "minecraft:sculk_catalyst", "minecraft:sculk_sensor", "minecraft:calibrated_sculk_sensor",
            "minecraft:sculk_shrieker", "minecraft:piston", "minecraft:jigsaw", "minecraft:structure_block"));
    private static final Set<String> PERSISTENT_TILES = new HashSet<>(Arrays.asList(
            "minecraft:bed", "minecraft:banner", "minecraft:skull", "minecraft:comparator", "minecraft:daylight_detector",
            "minecraft:enchanting_table", "minecraft:ender_chest", "minecraft:bell", "minecraft:end_portal",
            "minecraft:mob_spawner", "minecraft:beehive", "minecraft:command_block"));
    private BlockPayloads() {}
    private static final String[] COLORS={"white","orange","magenta","light_blue","yellow","lime","pink","gray","light_gray","cyan","purple","blue","brown","green","red","black"};
    private static final String[] SKULLS={"skeleton","wither_skeleton","zombie","player","creeper","dragon"};
    private static final String[] FLOWERS={"poppy","blue_orchid","allium","azure_bluet","red_tulip","orange_tulip","white_tulip","pink_tulip","oxeye_daisy"};
    private static final String[] SAPLINGS={"oak","spruce","birch","jungle","acacia","dark_oak"};
    public static final class Pair {
        public final String state,payload;
        public final boolean rejected;
        Pair(String s,String p){this(s,p,false);}
        private Pair(String s,String p,boolean rejected){state=s;payload=p;this.rejected=rejected;}
        static Pair reject(String s,String p){return new Pair(s,p,true);}
    }
    private static boolean legacy(String version){return "1.7.10".equals(version)||"1.12.2".equals(version);}

    /** Slot count for vanilla block entities with a root Items list managed by the adapters. */
    public static int containerSlots(String id) {
        switch (id) {
            case CampfirePayloads.ID: return CampfirePayloads.SLOTS;
            case "minecraft:furnace":
            case "minecraft:blast_furnace":
            case "minecraft:smoker": return 3;
            case "minecraft:brewing_stand":
            case "minecraft:hopper": return 5;
            case "minecraft:chiseled_bookshelf": return 6;
            case "minecraft:dispenser":
            case "minecraft:dropper": return 9;
            case "minecraft:chest":
            case "minecraft:trapped_chest":
            case ShulkerPayloads.ID:
            case "minecraft:barrel": return 27;
            default: return 0;
        }
    }

    public static int containerSlots(String id, String version) {
        return "1.7.10".equals(version)&&"minecraft:brewing_stand".equals(id)?4:containerSlots(id);
    }

    /** The standard byte Slot format can address 128 nonnegative slots. The native readback
     * also verifies the container's real capacity, including containers with no inventory interface. */
    public static int genericContainerSlots(String payload) throws IOException {
        SnbtFields tile=SnbtFields.parse(payload);
        if(!tile.has("Items"))return 0;
        if(tile.has("LootTable") || tile.has("LootTableSeed"))throw new IOException("Generic inventory has pending loot");
        BitSet occupied=new BitSet();
        for(String raw:SnbtFields.list(tile.raw("Items"))) {
            SnbtFields stack=SnbtFields.parse(raw);
            int slot=stack.integer("Slot",-1), count=stack.integer("Count",-1);
            if(!stack.has("Slot") || !stack.raw("Slot").matches("[0-9]+[bB]")
                    || slot<0 || slot>=128 || occupied.get(slot) || !stack.has("id") || stack.get("id").isEmpty()
                    || count<1 || count>127 || !stack.raw("Count").matches("[0-9]+[bB]"))
                throw new IOException("Invalid standard inventory stack or slot");
            occupied.set(slot);
        }
        return 128;
    }

    /** Cached native terrain does not prove the current registry and device state constraints. */
    public static boolean cachedBlockEntityRequiresValidation(String tileId, boolean hasItems, String originalState, String version) {
        if ("RecordPlayer".equals(tileId) || "Beacon".equals(tileId)) return true;
        boolean modern=CampfirePayloads.supported(version);
        if (CampfirePayloads.ID.equals(tileId)) return modern && hasItems;
        String id=tileId;
        boolean unknown = tileId != null && ModIdentity.UNKNOWN_BLOCK.equals(tileId);
        if (unknown && !originalState.isEmpty()) {
            try {
                id=CampfirePayloads.containerId(SnbtFields.parse(originalState).get("Name"));
            } catch (IOException malformed) {
                return false;
            }
            if (CampfirePayloads.ID.equals(id)) return modern;
        }
        return JukeboxPayloads.ID.equals(id) || BeaconPayloads.ID.equals(id) || !"1.7.10".equals(version)&&ShulkerPayloads.isBox(id)
                || modern && ("minecraft:lectern".equals(id) || ConduitPayloads.ID.equals(id))
                || EndGatewayPayloads.supported(version) && EndGatewayPayloads.ID.equals(id)
                || ArchaeologyPayloads.supported(version) && (ArchaeologyPayloads.isTile(tileId)
                        || unknown && ArchaeologyPayloads.isBlockItem(id))
                || GameVersion.supports(version, GameVersion.Feature.CHISELED_BOOKSHELVES) && "minecraft:chiseled_bookshelf".equals(id)
                || unknown && PERSISTENT_TILES.contains(persistentTileForState(id));
    }

    private static String persistentTileForState(String name) {
        if (name.endsWith("_wall_banner") || name.endsWith("_banner")) return "minecraft:banner";
        if (name.endsWith("_bed")) return "minecraft:bed";
        for (int kind = 0; kind < SKULLS.length; kind++) {
            String prefix = "minecraft:" + SKULLS[kind];
            String suffix = kind < 2 ? "skull" : "head";
            if (name.equals(prefix + "_" + suffix) || name.equals(prefix + "_wall_" + suffix)) return "minecraft:skull";
        }
        if (name.equals("minecraft:spawner")) return "minecraft:mob_spawner";
        if (name.equals("minecraft:bee_nest")) return "minecraft:beehive";
        if (name.equals("minecraft:moving_piston") || name.equals("minecraft:piston_extension")) return "minecraft:piston";
        if (name.equals("minecraft:daylight_detector_inverted")) return "minecraft:daylight_detector";
        if (name.equals("minecraft:repeating_command_block") || name.equals("minecraft:chain_command_block"))
            return "minecraft:command_block";
        return name;
    }

    /** Carry format evidence for payloads that leave their original section in a placeholder. */
    public static String placeholderPayload(ChunkSnapshot source, int index) {
        String payload=source.originalPayload(index);
        String version=source.versionAt(index);
        if(payload.isEmpty()||GameVersion.supports(version, GameVersion.Feature.ITEM_COMPONENTS)||!CookingPayloads.knownVersion(version)
                ||source.appearanceSources.containsKey(Integer.toString(index)))return payload;
        try {
            SnbtFields tag=SnbtFields.parse(payload);
            String id=tag.get("id");
            if((PERSISTENT_TILES.contains(id)||WHOLE_BLOCK_TILES.contains(id))&&!tag.has(SOURCE_VERSION)) {
                tag.put(SOURCE_VERSION,version);
                return tag.toString();
            }
            String block=SnbtFields.parse(BlockSemantics.normalize(source.originalState(index))).get("Name");
            String name=ShulkerPayloads.isBox(block)?ShulkerPayloads.ID:CampfirePayloads.containerId(block);
            if(containerSlots(name)==0)return payload;
            boolean cooking=CookingPayloads.device(name);
            boolean campfire=CampfirePayloads.ID.equals(name)&&CampfirePayloads.supported(version);
            if(!cooking&&!campfire&&!(legacy(version)&&payload.contains("CustomName")))return payload;
            if(!(id.equals(name)||name.equals("minecraft:trapped_chest")&&id.equals("minecraft:chest")))return payload;
            boolean changed=false;
            if(cooking&&!tag.has(CookingPayloads.SOURCE)) {
                tag.put(CookingPayloads.SOURCE,version);
                changed=true;
            }
            if(campfire&&!tag.has(CampfirePayloads.SOURCE)) {
                tag.put(CampfirePayloads.SOURCE,version);
                changed=true;
            }
            if(legacy(version)&&!tag.has(LEGACY_CHEST_NAME)&&tag.has("CustomName")&&quoted(tag.raw("CustomName"))) {
                tag.raw(LEGACY_CHEST_NAME,tag.raw("CustomName"));
                tag.remove("CustomName");
                changed=true;
            }
            return changed?tag.toString():payload;
        } catch(IOException malformed) {
            return payload;
        }
    }

    public static String placeholderVersion(ChunkSnapshot source, int index) {
        String payload=source.originalPayload(index);
        if(payload.contains(SOURCE_VERSION)) try {
            String version=SnbtFields.parse(payload).get(SOURCE_VERSION);
            if(CookingPayloads.knownVersion(version))return version;
        } catch(IOException malformed) {
            // Leave malformed source data with its original payload.
        }
        return source.versionAt(index);
    }

    private static int color(String name,String suffix){for(int i=0;i<COLORS.length;i++)if(name.equals("minecraft:"+COLORS[i]+suffix))return i;return -1;}
    private static boolean only(SnbtFields tag,String... keys){Set<String> allowed=new HashSet<String>(Arrays.asList(keys));return allowed.containsAll(tag.keys());}
    private static SnbtFields entity(String id){SnbtFields out=new SnbtFields();out.put("id",id);return out;}
    static String plant(String item,int meta){
        if((item.equals("minecraft:sapling")||item.equals("6"))&&meta>=0&&meta<6)return SAPLINGS[meta]+"_sapling";
        if((item.equals("minecraft:red_flower")||item.equals("38"))&&meta>=0&&meta<FLOWERS.length)return FLOWERS[meta];
        if((item.equals("minecraft:yellow_flower")||item.equals("37"))&&meta==0)return "dandelion";
        if((item.equals("minecraft:tallgrass")||item.equals("31"))&&meta==2)return "fern";
        String[] from={"cactus","brown_mushroom","red_mushroom","deadbush"};int[] ids={81,39,40,32};
        for(int n=0;n<from.length;n++)if((item.equals("minecraft:"+from[n])||item.equals(Integer.toString(ids[n])))&&meta==0)return n==3?"dead_bush":from[n];
        return null;
    }
    private static SnbtFields pot(String name,String target) {
        SnbtFields out=entity("minecraft:flower_pot");String plant=name.equals("minecraft:flower_pot")?"":name.substring("minecraft:potted_".length());
        String item="minecraft:air";int id=0,meta=0;boolean found=plant.isEmpty();
        for(int n=0;n<6;n++)if(plant.equals(SAPLINGS[n]+"_sapling")){item="minecraft:sapling";id=6;meta=n;found=true;}
        for(int n=0;n<FLOWERS.length;n++)if(plant.equals(FLOWERS[n])){item="minecraft:red_flower";id=38;meta=n;found=true;}
        String[] plants={"dandelion","fern","cactus","brown_mushroom","red_mushroom","dead_bush"};String[] names={"yellow_flower","tallgrass","cactus","brown_mushroom","red_mushroom","deadbush"};int[] ids={37,31,81,39,40,32};
        for(int n=0;n<plants.length;n++)if(plant.equals(plants[n])){item="minecraft:"+names[n];id=ids[n];meta=n==1?2:0;found=true;}
        if(!found)return null;
        if(target.equals("1.7.10"))out.number("Item",id);else out.put("Item",item);out.number("Data",meta);return out;
    }
    private static String rawLegacy(String name,int meta,String version){SnbtFields out=new SnbtFields();out.put("Name",name);out.put("NexusLegacyVersion",version);out.number("NexusLegacyMeta",meta);return out.toString();}
    public static Pair convert(String state,String payload,String target) throws IOException {
        return convert(state,payload,null,target);
    }
    private static Pair convert(String state,String payload,String source,String target) throws IOException {
        SnbtFields s=SnbtFields.parse(BlockSemantics.normalize(state));String name=s.get("Name");SnbtFields p=s.compound("Properties");
        if(!s.has("NexusLegacyVersion"))name=ShulkerPayloads.canonicalId(name);
        SnbtFields n=payload==null?null:SnbtFields.parse(payload);String id=n==null?"":n.get("id");boolean old=legacy(target);
        boolean canonical=target.equals("canonical");
        // Registry-bound block entity components stay opaque outside their native version.
        if (n != null && (n.has("NexusNativeVersion") || GameVersion.supports(source, GameVersion.Feature.ITEM_COMPONENTS)
                || GameVersion.supports(target, GameVersion.Feature.ITEM_COMPONENTS))) {
            if (canonical || target.equals(n.get("NexusNativeVersion")) && (source == null || target.equals(source)))
                return new Pair(state, payload);
            return Pair.reject(state, payload);
        }
        if(n!=null&&n.has(SOURCE_VERSION)&&(PERSISTENT_TILES.contains(id)||WHOLE_BLOCK_TILES.contains(id))) {
            if(canonical)return new Pair(state,payload);
            String origin=n.get(SOURCE_VERSION);
            if(!CookingPayloads.knownVersion(origin)||(CookingPayloads.knownVersion(source)&&!source.equals(origin)))
                return Pair.reject(state,payload);
            source=origin;
            n.remove(SOURCE_VERSION);
        }
        if(!canonical&&WHOLE_BLOCK_TILES.contains(id)&&!target.equals(source))return Pair.reject(state,payload);
        if(n!=null&&name.equals("minecraft:note_block")&&id.equals("minecraft:noteblock")&&p.has("instrument")) {
            if(!only(n,"id","x","y","z","note","powered"))return Pair.reject(state,payload);
            int note=n.integer("note",-1),powered=n.integer("powered",0);if(note<0||note>24||powered<0||powered>1)return Pair.reject(state,payload);
            p.put("note",Integer.toString(note));p.put("powered",Boolean.toString(powered==1));n=null;
        }
        // Normalize legacy data only where its fields positively identify that encoding.
        if(n!=null&&id.equals("minecraft:bed")&&n.has("color")&&color(name,"_bed")>=0) {
            int c=n.integer("color",-1);if(c<0||c>15)return Pair.reject(state,payload);name="minecraft:"+COLORS[c]+"_bed";n.remove("color");
        }
        if(n!=null&&id.equals("minecraft:banner")&&n.has("Base")&&(source==null||legacy(source))
                &&(color(name,"_banner")>=0||color(name,"_wall_banner")>=0)) {
            int c=n.integer("Base",-1);if(c<0||c>15)return Pair.reject(state,payload);
            name="minecraft:"+COLORS[15-c]+(name.endsWith("_wall_banner")?"_wall_banner":"_banner");n.remove("Base");
            if(!flipPatterns(n))return Pair.reject(state,payload);
        }
        if(n!=null&&id.equals("minecraft:flower_pot")&&(name.equals("minecraft:flower_pot")||name.startsWith("minecraft:potted_"))) {
            if(!only(n,"id","x","y","z","Item","Data"))return Pair.reject(state,payload);
            String item=n.get("Item");if(item.matches("[0-9]+[bBsS]"))item=item.substring(0,item.length()-1);
            String plant=plant(item,n.integer("Data",0));
            if(item.isEmpty()||item.equals("0")||item.equals("minecraft:air"))name="minecraft:flower_pot";
            else if(plant!=null)name="minecraft:potted_"+plant;else return Pair.reject(state,payload);
            p=new SnbtFields();n=null;s.remove("NexusLegacyVersion");s.remove("NexusLegacyMeta");
        }
        if(n!=null&&id.equals("minecraft:skull")&&s.has("NexusLegacyVersion")&&name.equals("minecraft:skull")) {
            if(!legacy(s.get("NexusLegacyVersion")))return Pair.reject(state,payload);
            int kind=n.integer("SkullType",-1),meta=s.integer("NexusLegacyMeta",-1);
            if(kind<0||kind>=SKULLS.length||meta<1||meta>5)return Pair.reject(state,payload);
            name="minecraft:"+SKULLS[kind]+(meta==1?"_":"_wall_")+(kind<2?"skull":"head");
            p=new SnbtFields();
            if(meta==1){int rot=n.integer("Rot",0);if(rot<0||rot>15)return Pair.reject(state,payload);p.put("rotation",Integer.toString(rot));}
            else p.put("facing",new String[]{"","","north","south","west","east"}[meta]);
            n.remove("SkullType");n.remove("Rot");s.remove("NexusLegacyVersion");s.remove("NexusLegacyMeta");
        }
        if(n!=null&&!canonical&&PERSISTENT_TILES.contains(id)&&!"minecraft:mob_spawner".equals(id)) {
            if(id.equals("minecraft:beehive")||id.equals("minecraft:command_block")) {
                int commandPower=-1;
                boolean command=id.equals("minecraft:command_block");
                boolean sourceNumeric=command&&"1.7.10".equals(source)&&!target.equals(source);
                boolean targetNumeric=command&&"1.7.10".equals(target)&&!target.equals(source);
                if(sourceNumeric) {
                    commandPower=legacyCommandPower(s,p);
                    if(commandPower<0||commandPower>1||n.has("powered"))return Pair.reject(state,payload);
                    s.remove("NexusLegacyVersion");s.remove("NexusLegacyMeta");
                    p=new SnbtFields();p.put("facing","down");p.put("conditional","false");
                } else if(targetNumeric) {
                    if(!name.equals("minecraft:command_block")||!"down".equals(p.get("facing"))
                            ||!"false".equals(p.get("conditional"))||!only(p,"facing","conditional"))
                        return Pair.reject(state,payload);
                    String power=n.raw("powered");
                    if(power!=null&&!power.matches("[01][bB]"))return Pair.reject(state,payload);
                    commandPower=n.integer("powered",0);
                    n.remove("powered");
                }
                n=Phase2FunctionalPayloads.project(id,n,source,target);
                if(n==null)return Pair.reject(state,payload);
                if(sourceNumeric)n.raw("powered",commandPower+"b");
                if(targetNumeric)return new Pair(rawLegacy("minecraft:command_block",commandPower,target),n.toString());
            } else if(!Phase2DecorativePayloads.project(id,n,source,target))return Pair.reject(state,payload);
        } else if(n!=null&&canonical) {
            Phase2DecorativePayloads.markLegacyName(n,source);
        }
        if(old) {
            if(name.equals("minecraft:note_block")&&n==null) {
                List<String> instruments=Arrays.asList("harp","basedrum","snare","hat","bass");
                if(target.equals("1.12.2"))instruments=Arrays.asList("harp","basedrum","snare","hat","bass","flute","bell","guitar","chime","xylophone");
                int note=p.integer("note",-1);if(note<0||note>24||!instruments.contains(p.get("instrument"))||!Arrays.asList("true","false").contains(p.get("powered"))||!only(p,"note","instrument","powered"))return Pair.reject(state,payload);
                n=entity("minecraft:noteblock");n.raw("note",note+"b");n.raw("powered",p.get("powered").equals("true")?"1b":"0b");
                return new Pair(rawLegacy("minecraft:noteblock",0,target),n.toString());
            }
            if(name.equals("minecraft:flower_pot")||name.startsWith("minecraft:potted_")) {
                if(n!=null)return Pair.reject(state,payload);SnbtFields pot=pot(name,target);if(pot==null)return Pair.reject(state,payload);
                return new Pair(rawLegacy("minecraft:flower_pot",0,target),pot.toString());
            }
            int bed=color(name,"_bed");
            if(bed>=0) {
                if(target.equals("1.7.10")) {
                    if(bed!=14||n!=null&&!only(n,"id","x","y","z"))return Pair.reject(state,payload);n=null;
                } else {if(n==null)n=entity("minecraft:bed");n.number("color",bed);name="minecraft:red_bed";}
            }
            int banner=color(name,"_banner"),wall=color(name,"_wall_banner");
            if(banner>=0||wall>=0) {
                if(target.equals("1.7.10"))return Pair.reject(state,payload);
                if(n==null)n=entity("minecraft:banner");n.number("Base",15-(banner>=0?banner:wall));if(!flipPatterns(n))return Pair.reject(state,payload);
                name="minecraft:white"+(wall>=0?"_wall_banner":"_banner");
            }
            for(int kind=0;kind<SKULLS.length;kind++) {
                String prefix="minecraft:"+SKULLS[kind];boolean floor=name.equals(prefix+"_"+(kind<2?"skull":"head"));boolean wallSkull=name.equals(prefix+"_wall_"+(kind<2?"skull":"head"));
                if(!floor&&!wallSkull)continue;if(target.equals("1.7.10")&&kind==5)return Pair.reject(state,payload);
                if(n==null)n=entity("minecraft:skull");int meta=1;
                if(wallSkull){meta=Arrays.asList("","","north","south","west","east").indexOf(p.get("facing"));if(meta<2)return Pair.reject(state,payload);}
                int rotation=floor?p.integer("rotation",0):0;if(rotation<0||rotation>15)return Pair.reject(state,payload);
                if(kind==5&&"false".equals(p.get("powered")))p.remove("powered");
                if(!only(p,floor?new String[]{"rotation"}:new String[]{"facing"}))return Pair.reject(state,payload);
                n.raw("SkullType",kind+"b");n.raw("Rot",rotation+"b");return new Pair(rawLegacy("minecraft:skull",meta,target),n.toString());
            }
        }
        if(n!=null&&n.get("id").equals("minecraft:sign")&&(name.equals("minecraft:oak_sign")||name.equals("minecraft:oak_wall_sign")||BlockSemantics.wood(name,"_sign")||BlockSemantics.wood(name,"_wall_sign"))) {
            SnbtFields projected=SignPayloads.project(n,target);if(projected==null)return Pair.reject(state,payload);n=projected;
        }
        if(n!=null&&!canonical&&n.get("id").equals("minecraft:mob_spawner")&&name.equals("minecraft:spawner")) {
            SnbtFields projected=SpawnerPayloads.project(n,source,target);if(projected==null)return Pair.reject(state,payload);n=projected;
        }
        String containerId=CampfirePayloads.containerId(name);
        boolean bookDevice=name.equals("minecraft:lectern")||name.equals("minecraft:chiseled_bookshelf");
        String archaeology=ArchaeologyPayloads.tileIdForBlock(name);
        if(!archaeology.isEmpty()&&!target.equals("canonical")) {
            if(!ArchaeologyPayloads.supported(target)||n!=null&&!archaeology.equals(id))return Pair.reject(state,payload);
        } else if(!target.equals("canonical")&&EndGatewayPayloads.ID.equals(name)) {
            if(!EndGatewayPayloads.supported(target)||!EndGatewayPayloads.ID.equals(id))return Pair.reject(state,payload);
        } else if(n!=null&&!target.equals("canonical")&&JukeboxPayloads.ID.equals(name)) {
            if(!id.equals(name)||!JukeboxPayloads.project(n,target))return Pair.reject(state,payload);
        } else if(!target.equals("canonical")&&ShulkerPayloads.isBox(name)) {
            if("1.7.10".equals(target)||"1.12.2".equals(target)&&ShulkerPayloads.ID.equals(name))return Pair.reject(state,payload);
            if(n!=null) {
                if(!ShulkerPayloads.ID.equals(id)||!projectContainerName(n,source,old))return Pair.reject(state,payload);
                if(n.has("Lock")&&quoted(n.raw("Lock"))&&n.get("Lock").isEmpty())n.remove("Lock");
            }
        } else if(n!=null&&!target.equals("canonical")&&BeaconPayloads.ID.equals(name)) {
            if(!id.equals(name)||!BeaconPayloads.project(n))return Pair.reject(state,payload);
            if(n.has("Lock")&&quoted(n.raw("Lock"))&&n.get("Lock").isEmpty())n.remove("Lock");
        } else if(n!=null&&CampfirePayloads.supported(target)&&ConduitPayloads.ID.equals(name)) {
            if(!id.equals(name)||!ConduitPayloads.project(n))return Pair.reject(state,payload);
        } else if(n!=null&&!target.equals("canonical")&&bookDevice) {
            if(!id.equals(name))return Pair.reject(state,payload);
        } else if(n!=null&&!target.equals("canonical")&&containerSlots(containerId)>0&&containerSlots(id)>0) {
            boolean trapped=name.equals("minecraft:trapped_chest");
            boolean legacyTrapped=trapped&&id.equals("minecraft:chest")
                    &&(source==null||legacy(source)||n.has(LEGACY_CHEST_NAME));
            if(!id.equals(containerId)&&!legacyTrapped)return Pair.reject(state,payload);
            if(CampfirePayloads.ID.equals(id)) {
                if(!CampfirePayloads.projectSource(n,source,target))return Pair.reject(state,payload);
            } else {
                if(CookingPayloads.device(id)&&!CookingPayloads.project(id,n,source,target))return Pair.reject(state,payload);
                if(n.has("Lock")&&quoted(n.raw("Lock"))&&n.get("Lock").isEmpty())n.remove("Lock");
                if(!projectContainerName(n,source,old))return Pair.reject(state,payload);
                String targetId=trapped&&old?"minecraft:chest":name;
                if(!id.equals(targetId))n.put("id",targetId);
            }
        }
        s.put("Name",name);if(p.empty())s.remove("Properties");else s.raw("Properties",p.toString());
        return new Pair(s.toString(),n==null?null:n.toString());
    }

    private static int legacyCommandPower(SnbtFields state,SnbtFields properties) throws IOException {
        // The generic legacy state table labels the 1.7 redstone latch as a facing.
        if("1.7.10".equals(state.get("NexusLegacyVersion")))return state.integer("NexusLegacyMeta",-1);
        if(!"false".equals(properties.get("conditional"))||!only(properties,"facing","conditional"))return -1;
        if("down".equals(properties.get("facing")))return 0;
        return "up".equals(properties.get("facing"))?1:-1;
    }
    private static boolean flipPatterns(SnbtFields n)throws IOException {
        if(!n.has("Patterns"))return true;List<String> result=new ArrayList<String>();
        for(String item:SnbtFields.list(n.raw("Patterns"))){SnbtFields pattern=SnbtFields.parse(item);int c=pattern.integer("Color",-1);if(c<0||c>15)return false;pattern.number("Color",15-c);result.add(pattern.toString());}
        n.raw("Patterns","["+String.join(",",result)+"]");return true;
    }

    private static boolean projectContainerName(SnbtFields tag,String source,boolean old) throws IOException {
        boolean explicitLegacy=tag.has(LEGACY_CHEST_NAME);
        if(explicitLegacy && tag.has("CustomName")) return false;
        if(explicitLegacy || legacy(source) && tag.has("CustomName")) {
            String key=explicitLegacy?LEGACY_CHEST_NAME:"CustomName";
            if(!quoted(tag.raw(key))) return false;
            String literal=tag.get(key);
            tag.remove(key);
            tag.put("CustomName",old?literal:SignPayloads.legacyLiteral(literal));
        } else if(old && tag.has("CustomName")) {
            if(!quoted(tag.raw("CustomName"))) return false;
            String literal=plainContainerName(tag.get("CustomName"));
            if(literal==null || literal.isEmpty()) return false;
            tag.put("CustomName",literal);
        }
        // A literal legacy string can fit on disk before JSON quoting and exceed the native limit afterwards.
        return !tag.has("CustomName") || NbtStringParts.split(tag.get("CustomName")).size()==1;
    }

    private static boolean quoted(String raw) {
        return raw.startsWith("\"") || raw.startsWith("'");
    }

    private static String plainContainerName(String component) {
        try {
            JsonElement parsed=new JsonParser().parse(component);
            if(parsed.isJsonPrimitive() && parsed.getAsJsonPrimitive().isString() && component.trim().startsWith("\""))
                return parsed.getAsString();
            if(parsed.isJsonObject()) {
                JsonObject object=parsed.getAsJsonObject();
                JsonElement text=object.get("text");
                if(object.entrySet().size()==1 && text!=null && text.isJsonPrimitive() && text.getAsJsonPrimitive().isString())
                    return text.getAsString();
            }
        } catch (RuntimeException invalidComponent) {
            return null;
        }
        return null;
    }

    private static Pair projectPair(String state, String payload, String source, String target) throws IOException {
        Pair pair;
        try {
            pair = convert(state, payload, source, target);
        } catch (IOException | IllegalArgumentException malformed) {
            String name = persistentTileForState(SnbtFields.parse(state).get("Name"));
            if (!PERSISTENT_TILES.contains(name) && !WHOLE_BLOCK_TILES.contains(name)) throw malformed;
            pair = Pair.reject(state, payload);
        }
        if (pair.rejected && !target.equals("canonical")) {
            SnbtFields blocked = SnbtFields.parse(state);
            blocked.put("NexusLegacyVersion", "nexus-unrepresentable-v1");
            blocked.put("NexusMigrationFailure", "payload_not_equivalent");
            return new Pair(blocked.toString(), payload);
        }
        return pair;
    }

    private static final class Projection {
        final List<String> palette = new ArrayList<String>();
        final Map<String, Integer> ids = new HashMap<String, Integer>();
        final IntRuns runs = new IntRuns();
        final Map<String, String> entities = new LinkedHashMap<String, String>();

        void append(Pair pair, int index, int count) {
            Integer id = ids.get(pair.state);
            if (id == null) { id = palette.size(); ids.put(pair.state, id); palette.add(pair.state); }
            runs.append(id, count);
            // Some legacy migrations create an entity even without a source payload.
            if (pair.payload != null)
                for (int end = index + count; index < end; index++) entities.put(Integer.toString(index), pair.payload);
        }
    }

    /** Convert ordinary intervals once; only payload positions require per-cell conversion. */
    public static void canonicalize(ChunkSnapshot snapshot) throws IOException {
        Projection blocks = projectBlocks(snapshot, "canonical");
        snapshot.palette = blocks.palette; snapshot.blockEntities = blocks.entities; snapshot.runs = blocks.runs.toArray();
    }

    private static Projection projectBlocks(ChunkSnapshot snapshot,String target)throws IOException {
        BitSet payloadPositions = new BitSet();
        for (Map.Entry<String, String> entry : snapshot.blockEntities.entrySet()) {
            int index = Integer.parseInt(entry.getKey());
            if (index >= 0 && index < snapshot.volume() && Integer.toString(index).equals(entry.getKey()) && entry.getValue() != null)
                payloadPositions.set(index);
        }
        Projection out = new Projection();
        Map<String, Pair> emptyCache = new HashMap<String, Pair>();
        int index = 0, payloadIndex = payloadPositions.nextSetBit(0);
        for (int r = 0; r < snapshot.runs.length; r += 2) {
            String state = snapshot.palette.get(snapshot.runs[r]);
            int end = index + snapshot.runs[r + 1];
            while (index < end) {
                if (payloadIndex == index) {
                    String key=Integer.toString(index);
                    // A recaptured placeholder can carry data from an earlier version than this section.
                    String source=snapshot.appearanceSources.containsKey(key)?null:snapshot.versionAt(index);
                    out.append(projectPair(state, snapshot.blockEntities.get(key), source, target), index, 1);
                    index++;
                    payloadIndex = payloadPositions.nextSetBit(index);
                } else {
                    int next = payloadIndex < 0 ? end : Math.min(end, payloadIndex);
                    Pair pair = emptyCache.get(state);
                    if (pair == null) { pair = projectPair(state, null, null, target); emptyCache.put(state, pair); }
                    out.append(pair, index, next - index);
                    index = next;
                }
            }
        }
        return out;
    }

    public static ChunkSnapshot project(ChunkSnapshot source,String target)throws IOException {
        Projection blocks = projectBlocks(source, target);
        ChunkSnapshot result = source.withBlocks(blocks.palette, blocks.runs.toArray(), blocks.entities);
        if (result.preservation == null)
            result.preservation = new BlockPreservation(source.palette, source.runs, source.blockEntities);
        return result;
    }
}
