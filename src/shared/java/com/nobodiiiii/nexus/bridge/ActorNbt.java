package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import java.io.*;
import java.util.*;

/** Translates native entity fields before loading and checks what the target actually retained. */
public final class ActorNbt {
    public static final String CARRY="NexusActorFieldsV1";
    private static final String CLOUD_PARTICLE="@cloud_particle";
    private final String type, canonicalType, source, target;
    private final SnbtFields carry;
    private final SnbtFields input;
    private Map<String,String> sourceAttributes=Collections.emptyMap();
    private final String original;
    public final String item;
    public final String particle;
    public final String arrowAnchor;
    public final String dragonState;
    public final String fireballState;
    public final String throwableState;
    public final String experienceState;
    public final String chickenState;
    private static final Set<String> OPTIONAL=new HashSet<>(Arrays.asList(
            "Brain","CanUpdate","UpdateBlocked","forge:spawn_type","Spigot.ticksLived","Bukkit.updateLevel",
            "LeftHanded","FallFlying","ForcedAge","HurtByTimestamp","AttackTime","Leashed","PortalCooldown",
            "NoGravity","Silent","Glowing","HasVisualFire","TicksFrozen","Lifespan","PersistenceRequired",
            "CanPickUpLoot","CustomNameVisible","NoAI",
            "Bred","ForcedAgeTimer","DeathLootTableSeed","UUIDSaved","PersistentIDMSB","PersistentIDLSB"));

    // A living mob can omit species-specific flags or timers in another native serializer.
    // Archive those fields in ForgeData. Identity, simulation, ownership, inventory and attachment
    // fields must still pass the native verifier before the mob can participate in the world.
    private static final Set<String> REQUIRED_LIVING=new HashSet<>(Arrays.asList(
            "id","UUID","UUIDMost","UUIDLeast","Pos","Rotation","Motion","Dimension","Health","HealF",
            "AbsorptionAmount","DeathTime","HurtTime","Fire","Air","FallDistance","OnGround","Invulnerable",
            "Attributes","ActiveEffects","Passengers","Riding","Leash","Owner","OwnerUUID","Tamed","Tame",
            "Items","Inventory","Equipment","HandItems","ArmorItems","Item","SaddleItem","ArmorItem",
            "HandDropChances","ArmorDropChances","DropChances",
            "ForgeData","ForgeCaps"));

    public ActorNbt(WorldObjects.Actor actor,String target) throws IOException {
        this(actor,target,null);
    }

    public ActorNbt(WorldObjects.Actor actor,String target,ActorArrowAnchor.Terrain terrain) throws IOException {
        this(actor,target,terrain,null);
    }

    public ActorNbt(WorldObjects.Actor actor,String target,ActorArrowAnchor.Terrain terrain,
            ActorItemFields.StackTransform items) throws IOException {
        this(actor,target,terrain,items,null);
    }

    public ActorNbt(WorldObjects.Actor actor,String target,ActorArrowAnchor.Terrain terrain,
            ActorItemFields.StackTransform items,ActorVehicles.DisplayProject vehicleDisplay) throws IOException {
        source=actor.version;
        SnbtFields crossVersion = target.equals(source)?null:SnbtFields.parse(actor.payload);
        String canonical = crossVersion==null?WorldObjects.canonicalType(actor.type,source)
                :WorldObjects.canonicalType(actor,crossVersion);
        canonicalType=canonical;
        boolean throwable=SnowballPayload.supported(canonical);
        boolean experienceOrb=ExperienceOrbPayload.ID.equals(canonical);
        boolean chicken=EggPayload.CHICKEN.equals(canonical);
        boolean endermite=EndermitePayload.ID.equals(canonical);
        boolean droppedItem=DroppedItemPayload.ID.equals(canonical);
        type = DragonActorState.isDragon(canonical) || ActorCrystal.ID.equals(canonical)
                || DragonFireballState.ID.equals(canonical) || DamagingProjectilePayload.fireball(canonical)
                || throwable || experienceOrb || chicken || endermite || droppedItem ? canonical : actor.type;
        this.target=target;
        original=actor.payload;
        if (target.equals(source) && !DragonActorState.isDragon(type) && !ActorCrystal.ID.equals(type)
                && !DragonFireballState.ID.equals(type)
                && !DamagingProjectilePayload.fireball(type)
                && !throwable && !experienceOrb && !chicken && !endermite && !droppedItem && actor.pearlArrival==null
                && actor.pearlDeathOrigin==null
                && !original.contains(CARRY) && !original.contains(ActorArrowAnchor.MARKER)) {
            input=null; carry=new SnbtFields(); item=null; particle=null; dragonState=null; fireballState=null; throwableState=null; experienceState=null; chickenState=null;
            arrowAnchor=ActorArrowAnchor.retainModern(actor,actor.arrowAnchor);
            return;
        }
        input=crossVersion==null?SnbtFields.parse(actor.payload):crossVersion;
        if (!target.equals(source)) {
            EnderPearlPayload.verifyNestedTransfer(input,source);
            EndermitePayload.verifyNestedTransfer(input,source,target);
        }
        EnderPearlPayload.verifyArrival(input,actor);
        SnbtFields forge=input.compound("ForgeData");
        carry=forge.has(CARRY)?SnbtFields.parse(forge.get(CARRY)):new SnbtFields();
        forge.remove(CARRY);
        if ("minecraft:arrow".equals(type)) forge.remove(ActorArrowAnchor.MARKER);
        input.raw("ForgeData",forge.empty()?null:forge.toString());
        experienceState=experienceOrb ? ExperienceOrbPayload.project(actor,target,input,carry) : null;
        chickenState=chicken ? EggPayload.projectChicken(actor,target,input,carry) : null;
        if (endermite) EndermitePayload.project(source,target,input);
        if (droppedItem) DroppedItemPayload.project(source,target,input);
        if (throwable) {
            throwableState=EnderPearlPayload.ID.equals(type) ? EnderPearlPayload.project(actor,target,input,carry)
                    : SnowballPayload.project(actor,target,input,carry);
            item=SnowballPayload.displayItem(actor,target,input,carry);
        } else {
            throwableState=null;
            item="minecraft:potion".equals(type) && !target.equals(source)
                    ? ActorProjectiles.potionItem(actor,input) : droppedItem ? droppedStack(actor, input) : null;
        }
        SnbtFields cloudParticle=carry.compound(CLOUD_PARTICLE);
        SnbtFields projectile=carry.compound("@projectile");
        if (DragonActorState.isDragon(type)) {
            dragonState=DragonActorState.project(actor,target,input);
        } else dragonState=null;
        boolean ordinaryFireball=DamagingProjectilePayload.fireball(type);
        if (ordinaryFireball) DamagingProjectilePayload.project(type,source,target,input,carry,actor.fireballState);
        if (DragonFireballState.ID.equals(type) || ordinaryFireball) {
            fireballState=DragonFireballState.project(actor,target,input,carry);
        } else fireballState=null;
        String projectedAnchor=null;
        if (!target.equals(source)) {
            ActorVehicles.project(canonical,actor,target,input,carry,vehicleDisplay);
            ActorHangingPayloads.project(canonical,source,target,input);
            SnbtFields villager=ActorVillagers.applies(canonical)?input.copy():null;
            ActorItemFields.project(canonical,source,input,actor.portableItems,items);
            if(villager!=null)ActorVillagers.project(source,target,villager,input,carry);
            ActorLifePayloads.project(canonical,source,target,input);
            ActorEquipment.project(input,source,target);
            ActorEffects.project(input,carry,source,target);
            translate();
            ActorProjectiles.inactiveImpactState(type,source,target,input,projectile);
            projectedAnchor=ActorArrowAnchor.project(actor,target,input,terrain);
            particle=ActorProjectiles.translate(type,source,target,input,cloudParticle,actor.particle,projectedAnchor!=null);
        } else particle=null;
        if (ActorCrystal.ID.equals(type)) ActorCrystal.translate(actor,target,input,carry);
        String retainedAnchor=projectedAnchor!=null?projectedAnchor:ActorArrowAnchor.retainModern(actor,actor.arrowAnchor);
        arrowAnchor=ActorArrowAnchor.modern(target)?retainedAnchor:null;
        carry.raw(CLOUD_PARTICLE,cloudParticle.empty()?null:cloudParticle.toString());
        ActorProjectiles.shotState(type,source,target,input,projectile);
        carry.raw("@projectile",projectile.empty()?null:projectile.toString());
        SnbtFields restore=carry.compound(target);
        for (String key:restore.keys()) {
            if (nativeActorField(key)) continue;
            String saved=restore.raw(key);
            if (key.startsWith("@attr/")) {
                Map<String,SnbtFields> attrs=named(input.raw("Attributes"),"Name");
                String name=key.substring(6);
                String identity=PlayerCompatibility.canonicalAttribute(name);
                boolean present=attrs.keySet().stream().anyMatch(active->identity.equals(PlayerCompatibility.canonicalAttribute(active)));
                if(!present) attrs.put(name,SnbtFields.parse(saved));
                input.raw("Attributes",list(attrs.values()));
            } else if (!input.has(key)) input.raw(key,saved);
        }
        // A verified live value supersedes its archived predecessor. Retaining both
        // would restore the old value after the player later removes the live one.
        // A failed native projection still keeps the entire original actor record.
        carry.remove(target);
    }

    /** The original payload remains available when a stack or variant lacks a safe portable encoding. */
    public static void captureItems(WorldObjects.Actor actor, ActorItemFields.StackTransform items) {
        actor.portableItems=null;
        String type=WorldObjects.canonicalType(actor.type,actor.version);
        if (!actor.payload.contains("Equipment") && !actor.payload.contains("HandItems") && !actor.payload.contains("ArmorItems")
                && !actor.payload.contains("SaddleItem") && !actor.payload.contains("ArmorItem") && !actor.payload.contains("Offers")
                && !actor.payload.contains("ChestedHorse") && !ActorLifePayloads.splitSource(type,actor.version)
                && !ActorHangingPayloads.frame(type) && ActorVehicles.slots(type)==0) return;
        try {
            SnbtFields data=SnbtFields.parse(actor.payload);
            actor.type=WorldObjects.canonicalType(actor,data);
            actor.portableItems=ActorItemFields.capture(actor.type,data,items);
        } catch (IOException unrepresentable) {
            // Native source data is still authoritative for a same-version restore.
        }
    }

    private String droppedStack(WorldObjects.Actor actor, SnbtFields entity) throws IOException {
        if (actor.item != null || source.equals(target)) return actor.item;
        if (legacy(source) || !entity.has("Item"))
            throw new IOException("Dropped item lacks a portable source stack");
        return entity.raw("Item");
    }

    private boolean nativeActorField(String key) {
        return DragonActorState.isDragon(type) && DragonActorState.reserved(key)
                || (DragonFireballState.ID.equals(type) || DamagingProjectilePayload.fireball(type)) && DragonFireballState.reserved(key)
                || ExperienceOrbPayload.ID.equals(type) && ExperienceOrbPayload.reserved(key)
                || EggPayload.CHICKEN.equals(type) && EggPayload.reservedChickenField(key)
                || DroppedItemPayload.ID.equals(type) && DroppedItemPayload.reserved(key)
                || EndermitePayload.ID.equals(type) && EndermitePayload.reserved(key);
    }

    public String input() { return input==null?original:input.toString(); }

    /** Record the canonical option only after the adapter confirms native parser equivalence. */
    public void confirmCloudParticle(String projected, String saved) throws IOException {
        if (!carry.has(CLOUD_PARTICLE)) return;
        SnbtFields pending=carry.compound(CLOUD_PARTICLE);
        CloudParticles.confirmNative(pending,projected,saved,target);
        carry.raw(CLOUD_PARTICLE,pending.toString());
    }

    private void keep(String key,String raw) throws IOException {
        SnbtFields fields=carry.compound(source);
        fields.raw(key,raw);
        carry.raw(source,fields.toString());
    }

    public String remainder() throws IOException {
        if (carry.empty()) return null;
        String encoded=carry.toString();
        // ForgeData must remain writable even in the modified-UTF NBT format used by 1.7.
        new DataOutputStream(new ByteArrayOutputStream()).writeUTF(encoded);
        return encoded;
    }

    private static boolean legacy(String version) { return "1.7.10".equals(version) || "1.12.2".equals(version); }
    private static String list(Collection<?> values) {
        StringJoiner out=new StringJoiner(",","[","]");
        for(Object value:values) out.add(value.toString());
        return out.toString();
    }

    private static Map<String,SnbtFields> named(String value,String key) throws IOException {
        Map<String,SnbtFields> result=new LinkedHashMap<>();
        if(value!=null) for(String raw:SnbtFields.list(value)) {
            SnbtFields item=SnbtFields.parse(raw);
            if (!item.has(key) || result.put(item.get(key),item)!=null) throw new IOException("Invalid entity "+key);
        }
        return result;
    }

    private static void modifierUuid(SnbtFields mod,boolean old) throws IOException {
        if (old && mod.has("UUID")) {
            String value=mod.raw("UUID");
            if (!value.startsWith("[I;") || !value.endsWith("]")) throw new IOException("Invalid modifier UUID");
            String[] ints=value.substring(3,value.length()-1).split(",");
            if (ints.length!=4) throw new IOException("Invalid modifier UUID");
            long high=((long)Integer.parseInt(ints[0].trim())<<32) | (Integer.parseInt(ints[1].trim())&0xffffffffL);
            long low=((long)Integer.parseInt(ints[2].trim())<<32) | (Integer.parseInt(ints[3].trim())&0xffffffffL);
            mod.raw("UUIDMost",high+"L"); mod.raw("UUIDLeast",low+"L"); mod.remove("UUID");
        } else if (!old && mod.has("UUIDMost") && mod.has("UUIDLeast")) {
            long high=Long.parseLong(mod.raw("UUIDMost").replaceFirst("[lL]$",""));
            long low=Long.parseLong(mod.raw("UUIDLeast").replaceFirst("[lL]$",""));
            mod.raw("UUID","[I;"+(int)(high>>32)+","+(int)high+","+(int)(low>>32)+","+(int)low+"]");
            mod.remove("UUIDMost");mod.remove("UUIDLeast");
        }
    }

    private String targetAttributeName(String name) {
        return legacy(target)?PlayerCompatibility.legacyAttribute(name):PlayerCompatibility.canonicalAttribute(name);
    }

    private void translate() throws IOException {
        // Native dimension membership and UUID are assigned by the adapter at registration.
        input.remove("Dimension");
        if(input.has("Attributes")) {
            sourceAttributes=new HashMap<>();
            List<SnbtFields> attrs=new ArrayList<>();
            for(String rawAttribute:SnbtFields.list(input.raw("Attributes"))) {
                SnbtFields attr=SnbtFields.parse(rawAttribute);
                if(!attr.has("Name")) throw new IOException("Invalid entity attribute name");
                String name=targetAttributeName(attr.get("Name"));
                if(sourceAttributes.put(name,rawAttribute)!=null)
                    throw new IOException("Multiple entity attributes map to "+name);
                attr.put("Name",name);
                if(attr.has("Modifiers")) {
                    List<SnbtFields> mods=new ArrayList<>();
                    for(String raw:SnbtFields.list(attr.raw("Modifiers"))) {
                        SnbtFields mod=SnbtFields.parse(raw);modifierUuid(mod,legacy(target));mods.add(mod);
                    }
                    attr.raw("Modifiers",list(mods));
                }
                attrs.add(attr);
            }
            input.raw("Attributes",list(attrs));
        }
        if ("1.7.10".equals(source) && input.has("HealF")) {
            input.raw("Health",input.raw("HealF")); input.remove("HealF");
        } else if ("1.7.10".equals(target) && input.has("Health") && input.has("Attributes")) {
            String health=input.raw("Health").replaceFirst("[fF]$","");
            input.raw("HealF",health+"f");input.raw("Health",((int)Math.ceil(Float.parseFloat(health)))+"s");
        }
        if (input.has("CanUpdate") && "1.12.2".equals(target)) {
            input.raw("UpdateBlocked",input.integer("CanUpdate",1)==0?"1b":"0b");input.remove("CanUpdate");
        } else if(input.has("UpdateBlocked") && !legacy(target)) {
            input.raw("CanUpdate",input.integer("UpdateBlocked",0)==0?"1b":"0b");input.remove("UpdateBlocked");
        }
        if(input.has("CustomName") && !ActorVehicles.commandCart(canonicalType) && legacy(source)!=legacy(target)) {
            String name=input.get("CustomName");
            if(name.isEmpty()) input.remove("CustomName");
            else if(legacy(source)) {
                JsonObject component=new JsonObject();component.addProperty("text",name);input.put("CustomName",component.toString());
            } else {
                String literal=ItemMetadata.plain(name);
                if(literal==null)throw new IOException("Formatted entity name requires a component-capable version");
                input.put("CustomName",literal);
            }
            if(input.has("CustomName") && NbtStringParts.split(input.get("CustomName")).size()!=1)
                throw new IOException("Entity name exceeds the native NBT string limit");
        }
    }

    /** Remove only verified differences from the expected tag. The adapter still checks every remaining native field. */
    public String expected(String expected,String observed) throws IOException {
        return expected(expected,observed,null);
    }

    public String expected(String expected,String observed,String liveBabySpeed) throws IOException {
        SnbtFields want=SnbtFields.parse(expected),got=SnbtFields.parse(observed);
        ActorProjectiles.alignExpected(type,want,got);
        if(!source.equals(target))ActorEffects.alignExpected(want,got,target);
        // Legacy saves serialize the stock modifier. Modern Zombie.setBaby installs the same modifier as transient.
        boolean verifiesBabySpeed=legacy(source) && !legacy(target) && ActorLifePayloads.legacyZombieFamily(canonicalType)
                && "1b".equalsIgnoreCase(want.raw("IsBaby")) && "1b".equalsIgnoreCase(got.raw("IsBaby"))
                && ActorLifePayloads.vanillaBabySpeed(liveBabySpeed);
        for(String key:new ArrayList<>(want.keys())) {
            if (key.equals("Attributes")) {
                Map<String,SnbtFields> actual=named(got.raw(key),"Name");
                List<String> ordered=new ArrayList<>();
                Map<String,SnbtFields> required=named(want.raw(key),"Name");
                for(Map.Entry<String,SnbtFields> item:actual.entrySet()) {
                    SnbtFields attr=required.remove(item.getKey());
                    // Additional native defaults are allowed. Keep list indices aligned for the native verifier.
                    if (attr==null) { ordered.add("{}"); continue; }
                    if (verifiesBabySpeed && "minecraft:generic.movement_speed".equals(item.getKey()))
                        ActorLifePayloads.omitVerifiedBabySpeed(attr);
                    if (attr.has("Modifiers") && item.getValue().has("Modifiers")) {
                        List<String> need=SnbtFields.list(attr.raw("Modifiers")), present=SnbtFields.list(item.getValue().raw("Modifiers"));
                        Map<String,String> byId=new HashMap<>();
                        for(String raw:need) byId.put(modifierKey(raw),raw);
                        List<String> sorted=new ArrayList<>();
                        for(String raw:present) {String match=byId.remove(modifierKey(raw));sorted.add(match==null?"{}":match);}
                        if (!byId.isEmpty()) throw new IOException("Missing native attribute modifier");
                        attr.raw("Modifiers",list(sorted));
                    }
                    ordered.add(attr.toString());
                }
                for(String name:required.keySet()) {
                    if (source.equals(target)) throw new IOException("Missing native attribute "+name);
                    String original=sourceAttributes.get(name);
                    if(original==null) throw new IOException("Cannot retain attribute "+name);
                    keep("@attr/"+SnbtFields.parse(original).get("Name"),original);
                }
                want.raw(key,got.has(key)?list(ordered):null);
            } else if ("Rotation".equals(key) && got.has(key)) {
                List<String> before=SnbtFields.list(want.raw(key)),after=SnbtFields.list(got.raw(key));
                if (before.size()==2 && after.size()==2 && sameAngle(before.get(0),after.get(0))
                        && sameAngle(before.get(1),after.get(1))) want.remove(key);
            } else if ("IsBaby".equals(key) && !source.equals(target) && legacy(target)
                    && ActorLifePayloads.legacyZombieFamily(canonicalType) && !got.has(key)
                    && "0b".equalsIgnoreCase(want.raw(key))) {
                // Legacy Zombie writes IsBaby only when it is true.
                want.remove(key);
            } else if (!got.has(key) && !source.equals(target) && !nativeActorField(key)
                    && !ActorVillagers.requiredField(canonicalType,key) && !ActorLifePayloads.requiredField(canonicalType,key)
                    && !ActorHangingPayloads.requiredField(canonicalType,key)
                    && (OPTIONAL.contains(key) ||
                    want.has("Health") && !REQUIRED_LIVING.contains(key) && key.indexOf(':')<0)) {
                keep(key,want.raw(key));want.remove(key);
            } else if (!DroppedItemPayload.ID.equals(type) && "PickupDelay".equals(key) && !got.has(key) && want.integer(key,0)==0) {
                want.remove(key);
            } else if ("CustomName".equals(key) && !got.has(key) && want.get(key).isEmpty()) want.remove(key);
        }
        return want.toString();
    }

    private static String modifierKey(String raw) throws IOException {
        SnbtFields mod=SnbtFields.parse(raw);
        modifierUuid(mod,false);
        if(!mod.has("UUID")) throw new IOException("Missing modifier UUID");
        return mod.raw("UUID").replace(" ","");
    }

    private static boolean sameAngle(String first,String second) {
        float a=Float.parseFloat(first), b=Float.parseFloat(second);
        return Float.isFinite(a) && Float.isFinite(b) && Math.abs(Math.IEEEremainder((double)a-b,360))<0.0001;
    }
}
