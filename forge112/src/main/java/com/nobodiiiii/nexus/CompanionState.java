package com.nobodiiiii.nexus;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.potion.PotionEffect;
import net.minecraft.world.storage.MapStorage;
import net.minecraft.world.storage.WorldSavedData;

/** Only the native per-dimension save cycle persists peer-local effects and ForgeData. */
public final class CompanionState extends WorldSavedData {
    private static final String NAME="epoch_nexus_companions";
    private NBTTagCompound dormant=new NBTTagCompound();
    private final Map<String,EntityLivingBase> live=new HashMap<>();

    public CompanionState(String name) { super(name); }

    static CompanionState of(EntityLivingBase entity) {
        MapStorage storage=entity.world.getPerWorldStorage();
        CompanionState state=(CompanionState)storage.getOrLoadData(CompanionState.class,NAME);
        if (state==null) {
            state=new CompanionState(NAME);
            storage.setData(NAME,state);
        }
        return state;
    }

    NBTTagCompound returning(String key) {
        if (live.containsKey(key)) return capture(live.get(key));
        return dormant.getCompoundTag(key);
    }

    void release(String key) {
        live.remove(key);
        dormant.removeTag(key);
        markDirty();
    }

    void track(String key,EntityLivingBase entity,boolean present,boolean closing) {
        if (live.get(key)!=null && live.get(key)!=entity) return;
        if (!present || closing) {
            live.remove(key);
            if (present) dormant.setTag(key,capture(entity));
            else dormant.removeTag(key);
        } else {
            live.put(key,entity);
            dormant.removeTag(key);
        }
        markDirty();
    }

    private static NBTTagCompound capture(EntityLivingBase entity) {
        NBTTagCompound tag=new NBTTagCompound();
        NBTTagList effects=new NBTTagList();
        for (PotionEffect effect:entity.getActivePotionEffects())
            effects.appendTag(effect.writeCustomPotionEffectToNBT(new NBTTagCompound()));
        if (!effects.isEmpty()) tag.setTag("effects",effects);
        if (!entity.getEntityData().isEmpty()) tag.setTag("data",entity.getEntityData().copy());
        return tag;
    }

    boolean restore(String key,EntityLivingBase entity) {
        if (!dormant.hasKey(key)) return false;
        NBTTagCompound tag=dormant.getCompoundTag(key);
        NBTTagList effects=tag.getTagList("effects",10);
        for (int i=0;i<effects.tagCount();i++) {
            PotionEffect effect=PotionEffect.readCustomPotionEffectFromNBT(effects.getCompoundTagAt(i));
            if (effect==null) throw new IllegalStateException("Cannot resolve saved companion effect "+key);
            entity.getActivePotionMap().put(effect.getPotion(),effect);
        }
        entity.getEntityData().merge(tag.getCompoundTag("data"));
        track(key,entity,true,false);
        return true;
    }

    @Override public void readFromNBT(NBTTagCompound tag) { dormant=tag; }
    @Override public NBTTagCompound writeToNBT(NBTTagCompound tag) {
        tag.merge(dormant);
        live.forEach((key,entity) -> tag.setTag(key,capture(entity)));
        return tag;
    }
}
