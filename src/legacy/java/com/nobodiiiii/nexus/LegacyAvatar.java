package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.potion.PotionEffect;

import java.io.IOException;
import java.util.*;

import static com.nobodiiiii.nexus.HandoffAuthorization.number;

/** Staged player data. Preparation can fail without mutating the resident entity. */
final class LegacyAvatar {
    final Point at;
    final boolean inPlace;
    final String original;
    final float yaw, pitch;
    final int selected;
    final ZonePlayerMotion movement;
    final LegacyItems.Prepared inventory, ender;
    final NBTTagCompound fields;
    final List<PotionEffect> effects;
    final Point remainder;
    final PlayerCompanion companion;
    final Set<String> missing=new HashSet<>();

    LegacyAvatar(EntityPlayerMP p, UUID identity, JsonObject state, UUID crossing) throws IOException {
        companion=PlayerCompanion.read(state);
        inPlace = HandoffAuthorization.inPlace(state, crossing);
        if (!identity.toString().equals(state.get("playerUuid").getAsString()) ||
            !"minecraft:overworld".equals(state.get("dimension").getAsString())) throw new IOException("本机玩家或维度与快照不符");
        at = Point.read(state);
        selected = state.get("selected").getAsInt();
        yaw = (float)number(state, "yaw");
        pitch = (float)number(state, "pitch");
        if (selected < 0 || selected > 8 || !Float.isFinite(yaw) || !Float.isFinite(pitch))
            throw new IOException("旧版玩家坐标或快捷栏无效");
        inventory = new LegacyItems.Prepared(p.inventory.getSizeInventory(), state.get("inventory").getAsString());
        original = state.get("player").getAsString();
        String raw = PlayerCompatibility.projectPlayer(original, !"1.7.10".equals(LegacyBindings.VERSION), false);
        SnbtFields portable = SnbtFields.parse(raw);
        for (String key : portable.keys()) if (!PlayerCompatibility.FIELDS.contains(key)) throw new IOException("无效的玩家字段 " + key);
        ender = new LegacyItems.Prepared(p.getInventoryEnderChest(),
            portable.has("EnderItems") ? portable.raw("EnderItems") : "[]");
        effects = PlayerCompatibility.projectEffects(portable.has("ActiveEffects") ? portable.raw("ActiveEffects") : "[]", false, entry -> {
            SnbtFields data = SnbtFields.parse(entry);
            int id = LegacyPlayers.effect(data.get("Id"));
            if (id < 0 || id > 255) return null;
            data.raw("Id", (byte)id + "b");
            return PotionEffect.readCustomPotionEffectFromNBT(LegacyItems.nativeTag(data));
        });
        if (Features.ENTITY_QUERY && portable.has("ActiveEffects")) {
            for (String entry:SnbtFields.list(portable.raw("ActiveEffects")))
                missing.add(SnbtFields.parse(entry).get("Id"));
            for (PotionEffect effect:effects) missing.remove(LegacyPlayers.effectName(effect));
        }
        for (String key : Arrays.asList("EnderItems", "Attributes", "ActiveEffects", "LastDeathLocation", "SpawnDimension"))
            portable.remove(key);
        fields = LegacyItems.nativeTag(portable);
        if (!fields.hasKey("playerGameType", 3) || !fields.hasKey("Health", 99) || !Float.isFinite(fields.getFloat("Health")) ||
            fields.getFloat("Health") < 0 || fields.getInteger("foodLevel") < 0 || fields.getInteger("foodLevel") > 20)
            throw new IOException("原生玩家生命或饥饿值无效");
        movement = ZonePlayerMotion.read(state, fields.getCompoundTag("abilities").getBoolean("flying"));
        remainder = state.has("zoneRemainder") ? Point.read(state.getAsJsonObject("zoneRemainder")) : null;
    }

    // An effect hosted by the previous owner must not reappear from the import witness after it expires.
    String witness() throws IOException {
        if (missing.isEmpty()) return original;
        SnbtFields fields=SnbtFields.parse(original);
        List<String> retained=new ArrayList<>();
        for (String entry:SnbtFields.list(fields.raw("ActiveEffects")))
            if (!missing.contains(SnbtFields.parse(entry).get("Id"))) retained.add(entry);
        fields.raw("ActiveEffects","["+String.join(",",retained)+"]");
        return fields.toString();
    }

    static Point foot(EntityPlayerMP p) { return new Point(p.posX, LegacyPlayers.feet(p), p.posZ); }
    static ZonePlayerMotion motion(net.minecraft.entity.player.EntityPlayer p) {
        int flags = (p.isSprinting() ? ZonePlayerMotion.SPRINTING : 0) | (p.isSneaking() ? ZonePlayerMotion.SHIFT : 0)
            | (p.capabilities.isFlying ? ZonePlayerMotion.FLYING : 0) | (p.onGround ? ZonePlayerMotion.ON_GROUND : 0)
            | (LegacyPlayers.fallFlying(p) ? ZonePlayerMotion.FALL_FLYING : 0);
        return new ZonePlayerMotion(p.motionX, p.motionY, p.motionZ, Math.max(0, p.fallDistance),
            LegacyPlayers.fallFlying(p) ? "FALL_FLYING" : p.isSneaking() ? "CROUCHING" : "STANDING", flags);
    }

    static JsonObject capture(EntityPlayerMP p, UUID identity, String offhand) throws IOException {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setFloat("Health", p.getHealth());
        tag.setFloat("AbsorptionAmount", p.getAbsorptionAmount());
        tag.setShort("Air", (short)p.getAir());
        tag.setFloat("FallDistance", p.fallDistance);
        tag.setBoolean("OnGround", p.onGround);
        tag.setInteger("XpLevel", p.experienceLevel);
        tag.setFloat("XpP", p.experience);
        tag.setInteger("XpTotal", p.experienceTotal);
        tag.setInteger("Score", p.getScore());
        tag.setInteger("playerGameType", LegacyPlayers.mode(p));
        p.getFoodStats().writeNBT(tag);
        p.capabilities.writeCapabilitiesToNBT(tag);
        SnbtFields portable = LegacyItems.fields(tag);
        List<String> effects = new ArrayList<>();
        for (Object entry : p.getActivePotionEffects()) {
            NBTTagCompound effect = ((PotionEffect)entry).writeCustomPotionEffectToNBT(new NBTTagCompound());
            String name = LegacyPlayers.effect(effect.getByte("Id") & 255);
            if (name == null) continue;
            SnbtFields value = LegacyItems.fields(effect);
            value.put("Id", name);
            effects.add(value.toString());
        }
        portable.raw("ActiveEffects", "[" + String.join(",", effects) + "]");
        portable.raw("EnderItems", LegacyItems.inventory(p.getInventoryEnderChest(), null));
        JsonObject snapshot = AtomicFiles.objectOf("playerUuid", identity.toString(), "player", portable.toString(),
            "inventory", LegacyItems.inventory(p.inventory, offhand), "selected", p.inventory.currentItem,
            "dimension", "minecraft:overworld", "x", p.posX, "y", LegacyPlayers.feet(p), "z", p.posZ,
            "yaw", p.rotationYaw, "pitch", p.rotationPitch);
        PlayerCompanion.write(snapshot,LegacyBindings.VERSION,p.getUniqueID(),p.getEntityData().getLong(ZoneWorld.COMPANION));
        motion(p).write(snapshot);
        return snapshot;
    }

    void apply(EntityPlayerMP p) {
        LegacyPlayers.stop(p);
        if (p.openContainer != p.inventoryContainer) p.closeScreen();
        LegacyPlayers.mode(p, fields.getInteger("playerGameType"));
        if (LegacyPlayers.mode(p) != fields.getInteger("playerGameType"))
            throw new IllegalStateException("Native player mode change rejected");
        p.capabilities.readCapabilitiesFromNBT(fields);
        p.getFoodStats().readNBT(fields);
        p.experienceLevel = fields.getInteger("XpLevel");
        p.experienceTotal = fields.getInteger("XpTotal");
        p.experience = fields.getFloat("XpP");
        p.setScore(fields.getInteger("Score"));
        p.clearActivePotions();
        boolean returning=companion!=null && companion.returning(LegacyBindings.VERSION);
        if (companion!=null && !returning) p.getEntityData().setLong(ZoneWorld.COMPANION,companion.token());
        else p.getEntityData().removeTag(ZoneWorld.COMPANION);
        List<PotionEffect> active=new ArrayList<>(effects);
        if (returning) {
            NBTTagCompound saved=CompanionState.of(p).returning(companion.key());
            LegacyPlayers.mergeData(p.getEntityData(),saved.getCompoundTag("data"));
            net.minecraft.nbt.NBTTagList list=saved.getTagList("effects",10);
            for (int i=0;i<list.tagCount();i++) {
                PotionEffect effect=PotionEffect.readCustomPotionEffectFromNBT(list.getCompoundTagAt(i));
                if (effect==null) throw new IllegalStateException("Cannot resolve returning potion");
                active.removeIf(current -> LegacyPlayers.sameEffect(current,effect));
                active.add(effect);
            }
        }
        for (PotionEffect effect : active) p.addPotionEffect(effect);
        p.setHealth(fields.getFloat("Health"));
        p.setAbsorptionAmount(fields.getFloat("AbsorptionAmount"));
        p.setAir(fields.getShort("Air"));
        inventory.install(p.inventory);
        ender.install(p.getInventoryEnderChest());
        p.inventory.currentItem = selected;
        p.sendContainerToPlayer(p.inventoryContainer);
        LegacyPlayers.teleport(p, at.x, at.y, at.z, yaw, pitch);
        LegacyPlatform.motion(p, movement);
        p.fallDistance = movement.fall;
        p.setSprinting(movement.has(ZonePlayerMotion.SPRINTING));
        p.setSneaking(movement.has(ZonePlayerMotion.SHIFT));
        LegacyPlayers.fallFlying(p, movement.has(ZonePlayerMotion.FALL_FLYING));
        p.sendPlayerAbilities();
        LegacyPlayers.notifyState(p);
        ZoneWorld.promoted(LegacyBindings.world(p),p,returning ? companion : null,missing);
        if (returning) CompanionState.of(p).release(companion.key());
    }
}
