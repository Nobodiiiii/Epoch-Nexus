package com.nobodiiiii.nexus;

import com.mojang.authlib.GameProfile;
import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.IProjectile;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.DamageSource;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraft.world.World;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.util.EnumHandSide;
import java.util.Collections;
import java.util.List;
import static com.nobodiiiii.nexus.actor.ActorBody.*;

public final class NativeActors {
    private NativeActors() {}

    static Boolean invoke(ZoneWorld state,Entity target,ActorCall request) {
        switch(request.method()) {
            case PUSH:
                ActorReference argument=state.argument(request.source());
                if (argument==null) return null;
                target.applyEntityCollision((Entity)argument);
                return true;
            case VELOCITY:
                target.addVelocity(request.x(),request.y(),request.z());
                return true;
            case HURT:
                ActorDamage hit=request.damage();
                Entity direct=(Entity)state.resolve(hit.direct());
                Entity cause=hit.direct()==hit.cause()?direct:(Entity)state.resolve(hit.cause());
                if (hit.direct()!=null && direct==null || hit.cause()!=null && cause==null) return null;
                DamageSource source=NativeDamage.restore(target,hit,direct,cause);
                if (source==null) return null;
                return target.attackEntityFrom(source,(float)request.x());
            case KNOCKBACK:
                if (!(target instanceof EntityLivingBase)) return null;
                Entity from=request.source()==null ? null : (Entity)state.argument(request.source());
                if (request.source()!=null && from==null) return null;
                ((EntityLivingBase)target).knockBack(from,(float)request.x(),request.y(),request.z());
                return true;
            case KILLED:
                Entity victim=(Entity)state.argument(request.source());
                if (!(victim instanceof EntityLivingBase)) return null;
                target.onKillEntity((EntityLivingBase)victim);
                return true;
            case SET_VELOCITY:
                target.motionX=request.x();
                target.motionY=request.y();
                target.motionZ=request.z();
                if (request.payload()!=null && (request.payload().flags()&ActorCall.VEL_SYNC_MARK)!=0)
                    target.velocityChanged=true;
                return true;
            case SET_HEALTH:
                ((EntityLivingBase)target).setHealth((float)request.x());
                return true;
            case SET_ABSORPTION:
                ((EntityLivingBase)target).setAbsorptionAmount((float)request.x());
                return true;
            case HEAL:
                if (!(target instanceof EntityLivingBase)) return null;
                ((EntityLivingBase)target).heal((float)request.x());
                return true;
            case IGNITE: {
                int val=(int)request.x();
                int mode=(int)request.y();
                if (val<=0) target.extinguish();
                else target.setFire(mode==ActorCall.IGNITE_SECONDS ? val : (val+19)/20);
                return true;
            }
            case EFFECT_HURT:
            case EFFECT_END:
                return null;
            case EFFECT_TICK:
                if (target instanceof CompanionEffects) return ((CompanionEffects)target).companionTickEffects((int)request.x());
                return false;
            case EFFECT_HAS: {
                Potion potion=Potion.getPotionFromResourceLocation(request.payload().primary());
                return potion!=null && ((EntityLivingBase)target).isPotionActive(potion);
            }
            case EFFECT_CLEAR:
            case EFFECT_CURE:
                if (!(target instanceof EntityLivingBase) || request.payload()==null) return null;
                return cureEffects((EntityLivingBase)target,request.payload());
            case EFFECT_SYNC:
                if (!(target instanceof EntityLivingBase) || request.payload()==null) return null;
                return syncEffect((EntityLivingBase)target,request.payload());
            case ATTRIBUTE_MOD:
                if (!(target instanceof EntityLivingBase) || request.payload()==null) return null;
                return syncAttribute((EntityLivingBase)target,request.x(),request.payload());
            default: throw new IllegalStateException("Invalid entity method");
        }
    }

    private static final class EffectView extends PotionEffect implements ActorLink.EffectView {
        private static final EffectFields FIELDS=new EffectFields(PotionEffect.class,
            "field_76460_b","field_76461_c","field_82724_e","field_188421_h",null);
        @Override public void refreshEffect(ActorCall.Payload p) { FIELDS.apply(this,p); }
        private final ActorLink.Effect handle;
        EffectView(Potion potion,ActorLink.Effect handle,ActorCall.Payload p) {
            super(potion,p.a()==-1 ? Integer.MAX_VALUE : p.a(),p.b(),(p.flags()&2)!=0,(p.flags()&4)!=0);
            this.handle=handle;
        }
        @Override public int getDuration() {
            int value=handle==null ? super.getDuration() : handle.value().a();
            return value==-1 ? Integer.MAX_VALUE : value;
        }
        @Override public int getAmplifier() { return handle==null ? super.getAmplifier() : handle.value().b(); }
        @Override public boolean getIsAmbient() { return handle==null ? super.getIsAmbient() : (handle.value().flags()&2)!=0; }
        @Override public boolean doesShowParticles() { return handle==null ? super.doesShowParticles() : (handle.value().flags()&4)!=0; }
        @Override public void combine(PotionEffect next) {
            net.minecraft.util.ResourceLocation key=next.getPotion().getRegistryName();
            handle.update(key==null ? null : key.toString(),next.getDuration(),next.getAmplifier(),
                next.getIsAmbient(),next.doesShowParticles(),true);
        }
    }

    private interface CompanionEffects extends ActorReference {
        default boolean nexusAdopt(Object frozen) {
            EntityLivingBase from=(EntityLivingBase)frozen;
            EntityLivingBase target=(EntityLivingBase)this;
            for (PotionEffect effect:new java.util.ArrayList<>(from.getActivePotionEffects())) {
                if (effect.getPotion().getRegistryName()==null) continue;
                ActorCall.Reply reply=nexusLink().probeEffect(effect.getPotion().getRegistryName().toString());
                if (!reply.executed()) return false;
                if (!reply.missingEffect()) continue;
                if (!from.getActivePotionMap().remove(effect.getPotion(),effect)) return false;
                effect.getPotion().removeAttributesModifiersFromEntity(from,from.getAttributeMap(),effect.getAmplifier());
                target.getActivePotionMap().put(effect.getPotion(),effect);
                effectAdded(nexusLink(),target,effect);
                nexusLink().checkpoint(false);
            }
            return true;
        }
        default boolean nexusHasState() {
            EntityLivingBase entity=(EntityLivingBase)this;
            return !entity.getActivePotionMap().isEmpty() || !entity.getEntityData().isEmpty();
        }
        default boolean nexusRestore(String key) {
            EntityLivingBase entity=(EntityLivingBase)this;
            return CompanionState.of(entity).restore(key,entity);
        }
        default void nexusStore(String key,boolean present,boolean closing) {
            EntityLivingBase entity=(EntityLivingBase)this;
            CompanionState.of(entity).track(key,entity,present,closing);
        }
        default boolean route(PotionEffect effect) {
            net.minecraft.util.ResourceLocation id=effect.getPotion().getRegistryName();
            return id!=null && nexusLink().syncEffect(id.toString(),effect.getDuration(),effect.getAmplifier(),
                effect.getIsAmbient(),effect.doesShowParticles(),true,true,null).missingEffect();
        }
        default void removeRemote(Potion effect) {
            net.minecraft.util.ResourceLocation id=effect.getRegistryName();
            if (id!=null) nexusLink().syncEffect(id.toString(),0,0,false,false,false,false,null);
        }
        default void restoreModifiers() {
            if (nexusLink().takeRestored()) {
                EntityLivingBase entity=(EntityLivingBase)this;
                for (PotionEffect effect:entity.getActivePotionEffects()) effectAdded(nexusLink(),entity,effect);
            }
        }
        boolean companionTickEffects(int ownerTickCount);
    }

    private static Boolean syncEffect(EntityLivingBase target,ActorCall.Payload p) {
        net.minecraft.potion.Potion potion=net.minecraft.potion.Potion.getPotionFromResourceLocation(p.primary());
        if (potion==null) return null;
        if ((p.flags()&ActorCall.EFFECT_PROBE)!=0) return true;
        if ((p.flags()&1)!=0) {
            PotionEffect prior=target.getActivePotionEffect(potion);
            PotionEffect before=prior==null ? null : new PotionEffect(prior);
            target.addPotionEffect(new PotionEffect(potion,p.a()==-1 ? Integer.MAX_VALUE : p.a(),
                p.b(),(p.flags()&2)!=0,(p.flags()&4)!=0));
            return changed(before,target.getActivePotionEffect(potion));
        }
        boolean had=target.isPotionActive(potion);
        if (had) target.removePotionEffect(potion);
        return had && !target.isPotionActive(potion);
    }

    static Object activeEffect(Object receiver,String id) {
        Potion effect=Potion.getPotionFromResourceLocation(id);
        return effect==null ? null : ((EntityLivingBase)receiver).getActivePotionEffect(effect);
    }
    static ActorCall.Payload describeEffect(Object instance,String id,String generation) {
        PotionEffect effect=(PotionEffect)instance;
        return new ActorCall.Payload(id,generation,effect.getDuration(),effect.getAmplifier(),
            (effect.getIsAmbient()?2:0) | (effect.doesShowParticles()?4:0) | 8);
    }
    static Boolean updateEffect(Object instance,ActorCall.Payload p) {
        PotionEffect effect=(PotionEffect)instance;
        Potion operand=Potion.getPotionFromResourceLocation(p.operand());
        if (operand==null) return null;
        PotionEffect before=new PotionEffect(effect);
        effect.combine(new PotionEffect(operand,p.a()==-1 ? Integer.MAX_VALUE : p.a(),p.b(),
            (p.flags()&2)!=0,(p.flags()&4)!=0));
        return changed(before,effect);
    }

    static boolean changed(PotionEffect before,PotionEffect after) {
        if (before==null || after==null) return before!=after;
        return before.getDuration()!=after.getDuration() || before.getAmplifier()!=after.getAmplifier()
            || before.getIsAmbient()!=after.getIsAmbient() || before.doesShowParticles()!=after.doesShowParticles();
    }

    private static Boolean cureEffects(EntityLivingBase target,ActorCall.Payload p) {
        int before=target.getActivePotionMap().size();
        if (p.a()==ActorCall.CURE_ALL) target.clearActivePotions();
        else if (p.a()==ActorCall.CURE_ITEM) {
            ItemStack stack;
            try {
                stack=LegacyItems.project(com.nobodiiiii.nexus.bridge.SnbtFields.parse(p.primary()));
            } catch (java.io.IOException invalid) { return null; }
            if (stack.isEmpty() || stack.getItem()==LegacyContent.STORED || p.b()<1) return null;
            target.curePotionEffects(LegacyStacks.copy(stack,p.b()));
        } else return null;
        return target.getActivePotionMap().size()<before;
    }

    private static Boolean syncAttribute(EntityLivingBase target,double amount,ActorCall.Payload p) {
        String legacyName=com.nobodiiiii.nexus.bridge.PlayerCompatibility.legacyAttribute(p.primary());
        net.minecraft.entity.ai.attributes.IAttributeInstance instance=
            target.getAttributeMap().getAttributeInstanceByName(legacyName);
        if (instance==null) instance=target.getAttributeMap().getAttributeInstanceByName(p.primary());
        if (instance==null) return null;
        java.util.UUID uuid;
        try { uuid=java.util.UUID.fromString(p.secondary()); }
        catch (IllegalArgumentException notUuid) {
            uuid=java.util.UUID.nameUUIDFromBytes(p.secondary().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if ((p.flags()&1)==0) {
            if (target instanceof EntityPlayer) ZoneWorld.trackModifier(target.world,target,instance,uuid,null);
            boolean present=instance.getModifier(uuid)!=null;
            if (present) instance.removeModifier(uuid);
            return present;
        }
        instance.removeModifier(uuid);
        net.minecraft.entity.ai.attributes.AttributeModifier mod=
            new net.minecraft.entity.ai.attributes.AttributeModifier(uuid,p.secondary(),amount,p.a())
                .setSaved((p.flags()&2)!=0);
        instance.applyModifier(mod);
        if (target instanceof EntityPlayer && (p.flags()&2)==0) {
            final net.minecraft.entity.ai.attributes.IAttributeInstance attribute=instance;
            ZoneWorld.trackModifier(target.world,target,attribute,mod.getID(),() -> {
                if (attribute.getModifier(mod.getID())==mod) attribute.removeModifier(mod.getID());
            });
        }
        return true;
    }

    private static void effectAdded(ActorLink link,EntityLivingBase holder,net.minecraft.potion.PotionEffect effect) {
        if (link==null || !link.valid() || effect==null) return;
        for (java.util.Map.Entry<net.minecraft.entity.ai.attributes.IAttribute,net.minecraft.entity.ai.attributes.AttributeModifier> entry
                : effect.getPotion().getAttributeModifierMap().entrySet()) {
            net.minecraft.entity.ai.attributes.AttributeModifier mod=entry.getValue();
            double value=effect.getPotion().getAttributeModifierAmount(effect.getAmplifier(),mod);
            link.syncAttribute(entry.getKey().getName(),mod.getID().toString(),value,mod.getOperation(),false,true);
        }
    }

    private static void effectRemoved(ActorLink link,EntityLivingBase holder,net.minecraft.potion.PotionEffect effect) {
        if (link==null || !link.valid() || effect==null) return;
        for (java.util.Map.Entry<net.minecraft.entity.ai.attributes.IAttribute,net.minecraft.entity.ai.attributes.AttributeModifier> entry
                : effect.getPotion().getAttributeModifierMap().entrySet()) {
            link.syncAttribute(entry.getKey().getName(),entry.getValue().getID().toString(),0,0,false,false);
        }
    }

    private static boolean active(Object actor) {
        return !(actor instanceof net.minecraft.entity.player.EntityPlayerMP) || NativeBodies.epoch((Entity)actor)>=0;
    }
    public static com.google.common.base.Predicate<Object> eligible(Object level,com.google.common.base.Predicate<Object> predicate) {
        if (ZoneWorld.searching(level)==null) return predicate;
        return value -> active(value) && (predicate==null || predicate.apply(value));
    }
    static boolean projectile(Entity actor) { return actor instanceof IProjectile; }

    static ActorReference create(World world,ActorLink link) {
        if (!ActorLink.Guarded.class.isAssignableFrom(Entity.class)) return null;
        ActorReference ref=link.body().has(PLAYER) ? new Avatar(world,link)
            : link.body().has(LIVING) ? new Living(world,link)
            : link.body().has(ARROW) ? new ArrowView(world,link) : new Body(world,link);
        ((Entity)ref).setEntityId(ActorLink.alias());
        return ref;
    }

    /** World.getCollisionBoxes still asks both the candidate and the mover for their exact boxes. */
    @SuppressWarnings("unchecked")
    public static List<Entity> collisionCandidates(Object level,Object moving,Object bounds) {
        World world=(World)level;
        Entity mover=(Entity)moving;
        AxisAlignedBB area=(AxisAlignedBB)bounds;
        List<Entity> local=world.getEntitiesWithinAABBExcludingEntity(mover,area);
        if (!Features.ENTITY_QUERY || mover==null) return local;
        if (!world.isRemote) {
            ZoneWorld state=ZoneWorld.movementValidation(world,mover);
            if (state==null) return local;
            return ActorQueries.merge(local,state,mover,false,area.minX,area.minY,area.minZ,
                area.maxX,area.maxY,area.maxZ,NativeActors::active,
                value -> net.minecraft.util.EntitySelectors.NOT_SPECTATING.apply((Entity)value));
        }
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || world!=server.runtime.mc.world || mover!=server.runtime.mc.player
                || !server.runtime.mc.isCallingFromMinecraftThread() || !LegacyBindings.inOverworld(server.runtime.mc)) return local;
        LegacyBox box=server.box;
        if (box==null || box.archived()) return local;
        MovementActors projection=ZoneWorld.movementActors(box.world,box.manifest().layoutRevision());
        return projection==null ? local : projection.merge(local,world,area.minX,area.minY,area.minZ,
            area.maxX,area.maxY,area.maxZ,link -> create(world,link),Entity.class,
            net.minecraft.util.EntitySelectors.NOT_SPECTATING::apply);
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    public static List merge(List nativeList,Object level,Object filter,Object bounds,Object test) {
        ZoneWorld site=ZoneWorld.querying(level);
        if (site==null || nativeList==null) return nativeList;
        AxisAlignedBB area=(AxisAlignedBB)bounds;
        return ActorQueries.merge(nativeList,site,filter,false,area.minX,area.minY,area.minZ,
                area.maxX,area.maxY,area.maxZ,NativeActors::active,value -> {
            if (filter instanceof Class && !((Class)filter).isInstance(value)) return false;
            return test==null || ((com.google.common.base.Predicate)test).apply(value);
        });
    }

    @SuppressWarnings("rawtypes")
    public static List players(List nativeList,Object level) {
        ZoneWorld site=ZoneWorld.querying(level);
        if (site==null) return nativeList;
        return ActorQueries.merge(nativeList,site,null,true,-30001024,-30001024,-30001024,
            30001024,30001024,30001024,NativeActors::active,player -> true);
    }

    private static AxisAlignedBB box(ActorBody.Box b) {
        return b==null ? null : new AxisAlignedBB(b.x0(),b.y0(),b.z0(),b.x1(),b.y1(),b.z1());
    }
    private static void update(Entity entity,ActorBody state) {
        entity.setUniqueId(state.key().uuid());
        entity.setPosition(state.x(),state.y(),state.z());
        entity.rotationYaw=state.yaw(); entity.rotationPitch=state.pitch();
        entity.setEntityBoundingBox(box(state.bounds()));
        entity.motionX=state.dx();entity.motionY=state.dy();entity.motionZ=state.dz();
        entity.noClip=state.has(GHOST);
        entity.preventEntitySpawning=state.has(BLOCKS_BUILDING);
        entity.onGround=state.has(GROUND);
        entity.setSneaking(state.has(CROUCH));
        entity.setSprinting(state.has(SPRINT));
        entity.setEntityInvulnerable(state.has(INVULNERABLE));
        entity.hurtResistantTime=state.invulnerableTime();
        entity.setInvisible(state.has(INVISIBLE));
        if (entity instanceof EntityLivingBase) {
            EntityLivingBase living=(EntityLivingBase)entity;
            if (state.maximum()>0) living.getEntityAttribute(SharedMonsterAttributes.MAX_HEALTH).setBaseValue(state.maximum());
            living.hurtTime=state.hurtTime();
            living.setHealth(state.health());
        }
    }

    private static final class Avatar extends EntityPlayer implements ActorReference, CompanionEffects {
        private final ActorLink link;
        private boolean refreshing;
        Avatar(World world,ActorLink link) {
            super(world,new GameProfile(link.body().key().uuid(),link.body().name()));
            this.link=link;
        }
        // Forge attaches providers once to the resident. The reference has no
        // construction events of its own. Only the session player has a positive epoch.
        private EntityPlayer attachmentOwner() {
            if (link==null || !link.boundTo(this) || !WorldAccess.zonePlayerAttached() || !WorldAccess.zoneObserver()) return null;
            long epoch=link.body().key().playerEpoch();
            ZoneSessionState session=ZoneLocalSession.state();
            ZoneSessionState.State current=session==null ? null : session.current();
            if (epoch<=0 || current==null || current.epoch()!=epoch || session.ownsAuthority(current)) return null;
            LegacyBox box=LegacyHooks.box(world);
            return box!=null && box.live() ? box.owner.resident() : null;
        }
        @Override public boolean hasCapability(Capability<?> capability,EnumFacing side) {
            if (super.hasCapability(capability,side)) return true;
            EntityPlayer owner=attachmentOwner();
            return owner!=null && owner.hasCapability(capability,side);
        }
        @Override public <T> T getCapability(Capability<T> capability,EnumFacing side) {
            T value=super.getCapability(capability,side);
            if (value!=null) return value;
            EntityPlayer owner=attachmentOwner();
            if (owner==null) return null;
            value=owner.getCapability(capability,side);
            (value==null ? Count.ACTOR_PLAYER_CAPABILITY_MISS : Count.ACTOR_PLAYER_CAPABILITY).hit();
            return value;
        }
        @Override public boolean isSpectator() { return link!=null && link.body().has(SPECTATOR); }
        @Override public boolean isCreative() { return link!=null && link.body().has(CREATIVE); }
        @Override public void knockBack(Entity source,float amount,double x,double z) { if (link!=null) link.knockback(source,amount,x,z); }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : world.getScoreboard().getTeam(link.body().team());
        }
        @Override public boolean isBeingRidden() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.util.math.RayTraceResult hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public void nexusMenu(Object menu) {
            openContainer=menu==null ? inventoryContainer : (net.minecraft.inventory.Container)menu;
        }
        @Override public void nexusRemoved() { nexusMenu(null); this.isDead=true; }
        @Override public void nexusRefresh() {
            refreshing=true;
            try {
                ActorBody body=link.body();
                capabilities.disableDamage=body.has(PLAYER_INVULNERABLE);
                capabilities.isCreativeMode=body.has(INSTANT_BUILD);
                update(this,body);
            } finally { refreshing=false; }
        }
        @Override public boolean companionTickEffects(int ownerTickCount) {
            this.ticksExisted=ownerTickCount;
            restoreModifiers();
            if (!getActivePotionMap().isEmpty()) super.updatePotionEffects();
            return nexusHasState();
        }
        @Override public void addPotionEffect(PotionEffect effect) {
            if (link==null) super.addPotionEffect(effect);
            else if (route(effect)) {
                super.addPotionEffect(effect);
                link.checkpoint(false);
            }
        }
        @Override public boolean isPotionActive(Potion potion) {
            return super.isPotionActive(potion) || !refreshing && link!=null && link.activeReference()
                && potion!=null && potion.getRegistryName()!=null && link.hasEffect(potion.getRegistryName().toString());
        }
        @Override public PotionEffect getActivePotionEffect(Potion potion) {
            PotionEffect local=super.getActivePotionEffect(potion);
            if (local!=null || refreshing || link==null || !link.activeReference()
                    || potion==null || potion.getRegistryName()==null) return local;
            return (PotionEffect)link.readEffect(potion.getRegistryName().toString(),
                entry -> new EffectView(potion,entry,entry.value()));
        }
        @Override public void removePotionEffect(Potion potion) {
            if (link==null || super.isPotionActive(potion)) super.removePotionEffect(potion);
            else removeRemote(potion);
        }
        @Override protected void onChangedPotionEffect(PotionEffect effect,boolean reapply) {
            super.onChangedPotionEffect(effect,reapply);
            if (!refreshing && reapply) effectAdded(link,this,effect);
        }
        @Override protected void onNewPotionEffect(net.minecraft.potion.PotionEffect effect) {
            super.onNewPotionEffect(effect);
            if (!refreshing) effectAdded(link,this,effect);
        }
        @Override protected void onFinishedPotionEffect(net.minecraft.potion.PotionEffect effect) {
            super.onFinishedPotionEffect(effect);
            if (!refreshing) effectRemoved(link,this,effect);
        }
        @Override public boolean isActiveItemStackBlocking() { return link!=null && link.body().has(BLOCKING); }
        @Override public float getAbsorptionAmount() {
            return link==null ? super.getAbsorptionAmount() : link.body().absorption();
        }
        @Override public void setHealth(float value) {
            if (link==null || refreshing) super.setHealth(value);
            else link.setHealth(value);
        }
        @Override public void setAbsorptionAmount(float value) {
            if (link==null || refreshing) super.setAbsorptionAmount(value);
            else link.setAbsorption(value);
        }
        @Override public void heal(float amount) { if (!refreshing && link!=null) link.heal(amount); }
        @Override public void setFire(int seconds) {
            if (!refreshing && link!=null) link.ignite(seconds,ActorCall.IGNITE_SECONDS);
            else super.setFire(seconds);
        }
        @Override public boolean isEntityAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean canBePushed() { return link!=null && link.pushable(); }
        @Override public float getCollisionBorderSize() { return link==null ? 0 : link.body().radius(); }
        @Override public AxisAlignedBB getCollisionBoundingBox() { return link==null ? null : box(link.body().collision()); }
        @Override public void onUpdate() {}
        @Override public void applyEntityCollision(Entity source) { if (link!=null) link.push(source); }
        @Override public void addVelocity(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean attackEntityFrom(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void onKillEntity(EntityLivingBase victim) { link.killed(victim); }
    }
    private static final class Living extends EntityLivingBase implements ActorReference, CompanionEffects {
        private final ActorLink link;
        private boolean refreshing;
        Living(World world,ActorLink link) {
            super(world);
            this.link=link;
        }
        @Override public Iterable<ItemStack> getArmorInventoryList() { return Collections.nCopies(4,ItemStack.EMPTY); }
        @Override public ItemStack getItemStackFromSlot(EntityEquipmentSlot slot) { return ItemStack.EMPTY; }
        @Override public void setItemStackToSlot(EntityEquipmentSlot slot,ItemStack stack) {}
        @Override public EnumHandSide getPrimaryHand() { return EnumHandSide.RIGHT; }
        @Override public void knockBack(Entity source,float amount,double x,double z) { if (link!=null) link.knockback(source,amount,x,z); }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : world.getScoreboard().getTeam(link.body().team());
        }
        @Override public boolean isBeingRidden() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.util.math.RayTraceResult hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public void nexusRemoved() { this.isDead=true; }
        @Override public void nexusRefresh() {
            refreshing=true;
            try { update(this,link.body()); }
            finally { refreshing=false; }
        }
        @Override public boolean companionTickEffects(int ownerTickCount) {
            this.ticksExisted=ownerTickCount;
            restoreModifiers();
            if (!getActivePotionMap().isEmpty()) super.updatePotionEffects();
            return nexusHasState();
        }
        @Override public void addPotionEffect(PotionEffect effect) {
            if (link==null) super.addPotionEffect(effect);
            else if (route(effect)) {
                super.addPotionEffect(effect);
                link.checkpoint(false);
            }
        }
        @Override public boolean isPotionActive(Potion potion) {
            return super.isPotionActive(potion) || !refreshing && link!=null && link.activeReference()
                && potion!=null && potion.getRegistryName()!=null && link.hasEffect(potion.getRegistryName().toString());
        }
        @Override public PotionEffect getActivePotionEffect(Potion potion) {
            PotionEffect local=super.getActivePotionEffect(potion);
            if (local!=null || refreshing || link==null || !link.activeReference()
                    || potion==null || potion.getRegistryName()==null) return local;
            return (PotionEffect)link.readEffect(potion.getRegistryName().toString(),
                entry -> new EffectView(potion,entry,entry.value()));
        }
        @Override public void removePotionEffect(Potion potion) {
            if (link==null || super.isPotionActive(potion)) super.removePotionEffect(potion);
            else removeRemote(potion);
        }
        @Override protected void onChangedPotionEffect(PotionEffect effect,boolean reapply) {
            super.onChangedPotionEffect(effect,reapply);
            if (!refreshing && reapply) effectAdded(link,this,effect);
        }
        @Override protected void onNewPotionEffect(net.minecraft.potion.PotionEffect effect) {
            super.onNewPotionEffect(effect);
            if (!refreshing) effectAdded(link,this,effect);
        }
        @Override protected void onFinishedPotionEffect(net.minecraft.potion.PotionEffect effect) {
            super.onFinishedPotionEffect(effect);
            if (!refreshing) effectRemoved(link,this,effect);
        }
        @Override public boolean isActiveItemStackBlocking() { return link!=null && link.body().has(BLOCKING); }
        @Override public float getAbsorptionAmount() {
            return link==null ? super.getAbsorptionAmount() : link.body().absorption();
        }
        @Override public void setHealth(float value) {
            if (link==null || refreshing) super.setHealth(value);
            else link.setHealth(value);
        }
        @Override public void setAbsorptionAmount(float value) {
            if (link==null || refreshing) super.setAbsorptionAmount(value);
            else link.setAbsorption(value);
        }
        @Override public void heal(float amount) { if (!refreshing && link!=null) link.heal(amount); }
        @Override public void setFire(int seconds) {
            if (!refreshing && link!=null) link.ignite(seconds,ActorCall.IGNITE_SECONDS);
            else super.setFire(seconds);
        }
        @Override public boolean isEntityAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean canBePushed() { return link!=null && link.pushable(); }
        @Override public float getCollisionBorderSize() { return link==null ? 0 : link.body().radius(); }
        @Override public AxisAlignedBB getCollisionBoundingBox() { return link==null ? null : box(link.body().collision()); }
        @Override public void onUpdate() {}
        @Override public void applyEntityCollision(Entity source) { if (link!=null) link.push(source); }
        @Override public void addVelocity(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean attackEntityFrom(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void onKillEntity(EntityLivingBase victim) { link.killed(victim); }
    }
    private static final class ArrowView extends net.minecraft.entity.projectile.EntityTippedArrow implements ActorReference {
        private final ActorLink link;
        ArrowView(World world,ActorLink link) {
            super(world);
            this.link=link;
        }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : world.getScoreboard().getTeam(link.body().team());
        }
        @Override public boolean isBeingRidden() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.util.math.RayTraceResult hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public void nexusRemoved() { this.isDead=true; }
        @Override public void nexusRefresh() { update(this,link.body()); }
        @Override public boolean isEntityAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean canBePushed() { return link!=null && link.pushable(); }
        @Override public float getCollisionBorderSize() { return link==null ? 0 : link.body().radius(); }
        @Override public AxisAlignedBB getCollisionBoundingBox() { return link==null ? null : box(link.body().collision()); }
        @Override public void onUpdate() {}
        @Override public void applyEntityCollision(Entity source) { if (link!=null) link.push(source); }
        @Override public void addVelocity(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean attackEntityFrom(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void onKillEntity(EntityLivingBase victim) { link.killed(victim); }
    }

    private static final class Body extends Entity implements ActorReference {
        private final ActorLink link;
        Body(World world,ActorLink link) {
            super(world);
            this.link=link;
        }
        @Override protected void entityInit() {}
        @Override protected void readEntityFromNBT(NBTTagCompound data) {}
        @Override protected void writeEntityToNBT(NBTTagCompound data) {}
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : world.getScoreboard().getTeam(link.body().team());
        }
        @Override public boolean isBeingRidden() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.util.math.RayTraceResult hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public void nexusRemoved() { this.isDead=true; }
        @Override public void nexusRefresh() { update(this,link.body()); }
        @Override public boolean isEntityAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean canBePushed() { return link!=null && link.pushable(); }
        @Override public float getCollisionBorderSize() { return link==null ? 0 : link.body().radius(); }
        @Override public AxisAlignedBB getCollisionBoundingBox() { return link==null ? null : box(link.body().collision()); }
        @Override public void onUpdate() {}
        @Override public void applyEntityCollision(Entity source) { if (link!=null) link.push(source); }
        @Override public void addVelocity(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean attackEntityFrom(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void onKillEntity(EntityLivingBase victim) { link.killed(victim); }
    }
}
