package com.nobodiiiii.nexus;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.entity.LivingEntity;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.nbt.ListNBT;
import net.minecraft.potion.EffectInstance;
import net.minecraft.world.server.ServerWorld;
import net.minecraft.world.storage.WorldSavedData;

/** Only the native per-dimension save cycle persists peer-local effects and ForgeData. */
public final class CompanionState extends WorldSavedData {
    private static final String NAME="epoch_nexus_companions";
    private CompoundNBT dormant=new CompoundNBT();
    private final Map<String,LivingEntity> live=new HashMap<>();

    public CompanionState(String name) { super(name); }

    static CompanionState of(LivingEntity entity) {
        return ((ServerWorld)entity.level).getDataStorage().computeIfAbsent(() -> new CompanionState(NAME),NAME);
    }

    CompoundNBT returning(String key) {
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

    private static CompoundNBT capture(LivingEntity entity) {
        CompoundNBT tag=new CompoundNBT();
        ListNBT effects=new ListNBT();
        for (EffectInstance effect:entity.getActiveEffects())
            effects.add(effect.save(new CompoundNBT()));
        if (!effects.isEmpty()) tag.put("effects",effects);
        if (!entity.getPersistentData().isEmpty()) tag.put("data",entity.getPersistentData().copy());
        return tag;
    }

    boolean restore(String key,LivingEntity entity) {
        if (!dormant.contains(key)) return false;
        CompoundNBT tag=dormant.getCompound(key);
        ListNBT effects=tag.getList("effects",10);
        for (int i=0;i<effects.size();i++) {
            EffectInstance effect=EffectInstance.load(effects.getCompound(i));
            if (effect==null) throw new IllegalStateException("Cannot resolve saved companion effect "+key);
            entity.getActiveEffectsMap().put(effect.getEffect(),effect);
        }
        entity.getPersistentData().merge(tag.getCompound("data"));
        track(key,entity,true,false);
        return true;
    }

    @Override public void load(CompoundNBT tag) { dormant=tag; }
    @Override public CompoundNBT save(CompoundNBT tag) {
        tag.merge(dormant);
        live.forEach((key,entity) -> tag.put(key,capture(entity)));
        return tag;
    }
}
