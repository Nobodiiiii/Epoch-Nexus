package com.nobodiiiii.nexus;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.saveddata.SavedData;

/** Peer-local native state. Only the level's normal SavedData pass writes it to disk. */
abstract class CompanionState extends SavedData {
    static final String NAME="epoch_nexus_companions";
    private final CompoundTag dormant;
    private final Map<String,LivingEntity> live=new HashMap<>();

    CompanionState(CompoundTag tag) { dormant=tag; }

    static CompanionState of(LivingEntity entity) {
        return ModernPlatform.companions((ServerLevel)entity.getCommandSenderWorld());
    }

    CompoundTag returning(String key) {
        if (live.containsKey(key)) return capture(live.get(key));
        return dormant.getCompound(key);
    }

    void release(String key) {
        live.remove(key);
        dormant.remove(key);
        setDirty();
    }

    void track(String key,LivingEntity entity,boolean present,boolean closing) {
        if (live.get(key)!=null && live.get(key)!=entity) return;
        if (!present || closing) {
            live.remove(key);
            if (present) dormant.put(key,capture(entity));
            else dormant.remove(key);
        } else {
            live.put(key,entity);
            dormant.remove(key);
        }
        setDirty();
    }

    private static CompoundTag capture(LivingEntity entity) {
        CompoundTag tag=new CompoundTag();
        ListTag effects=new ListTag();
        for (var effect:entity.getActiveEffects()) effects.add(ModernPlatform.saveEffect(effect));
        if (!effects.isEmpty()) tag.put("effects",effects);
        if (!entity.getPersistentData().isEmpty()) tag.put("data",entity.getPersistentData().copy());
        ModernPlatform.saveAttachments(entity,tag);
        return tag;
    }

    boolean restore(String key,LivingEntity entity) {
        if (!dormant.contains(key)) return false;
        CompoundTag tag=dormant.getCompound(key);
        for (Tag entry:tag.getList("effects",Tag.TAG_COMPOUND)) {
            var effect=MobEffectInstance.load((CompoundTag)entry);
            if (effect==null) throw new IllegalStateException("Cannot resolve saved companion effect "+key);
            entity.getActiveEffectsMap().put(effect.getEffect(),effect);
        }
        entity.getPersistentData().merge(tag.getCompound("data"));
        ModernPlatform.restoreAttachments(entity,tag);
        track(key,entity,true,false);
        return true;
    }

    final CompoundTag snapshot(CompoundTag out) {
        out.merge(dormant);
        live.forEach((key,entity) -> out.put(key,capture(entity)));
        return out;
    }
}
