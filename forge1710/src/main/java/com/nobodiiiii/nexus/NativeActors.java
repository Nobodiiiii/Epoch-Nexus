package com.nobodiiiii.nexus;

import com.mojang.authlib.GameProfile;
import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.IProjectile;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.DamageSource;
import net.minecraft.world.World;
import net.minecraft.util.AxisAlignedBB;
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
                Potion potion=potion(request.payload().primary());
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
            "field_76460_b","field_76461_c","field_82724_e",null,null);
        @Override public void refreshEffect(ActorCall.Payload p) { FIELDS.apply(this,p); }
        private final ActorLink.Effect handle;
        EffectView(Potion potion,ActorLink.Effect handle,ActorCall.Payload p) {
            super(potion.id,p.a()==-1 ? Integer.MAX_VALUE : p.a(),p.b(),(p.flags()&2)!=0);
            this.handle=handle;
        }
        @Override public int getDuration() {
            int value=handle==null ? super.getDuration() : handle.value().a();
            return value==-1 ? Integer.MAX_VALUE : value;
        }
        @Override public int getAmplifier() { return handle==null ? super.getAmplifier() : handle.value().b(); }
        @Override public boolean getIsAmbient() { return handle==null ? super.getIsAmbient() : (handle.value().flags()&2)!=0; }
        @Override public void combine(PotionEffect next) {
            handle.update(LegacyPlayers.effectName(next),next.getDuration(),next.getAmplifier(),next.getIsAmbient(),true,true);
        }
    }

    private interface CompanionEffects extends ActorReference {
        default boolean nexusAdopt(Object frozen) {
            EntityLivingBase from=(EntityLivingBase)frozen;
            EntityLivingBase target=(EntityLivingBase)this;
            for (PotionEffect effect:new java.util.ArrayList<>(CompanionState.effects(from).values())) {
                String id=LegacyPlayers.effectName(effect);
                if (id!=null) {
                    ActorCall.Reply reply=nexusLink().probeEffect(id);
                    if (!reply.executed()) return false;
                    if (!reply.missingEffect()) continue;
                }
                if (!CompanionState.effects(from).remove(effect.getPotionID(),effect)) return false;
                Potion.potionTypes[effect.getPotionID()].removeAttributesModifiersFromEntity(from,from.getAttributeMap(),effect.getAmplifier());
                CompanionState.effects(target).put(effect.getPotionID(),effect);
                effectAdded(nexusLink(),target,effect);
                nexusLink().checkpoint(false);
            }
            return true;
        }
        default boolean nexusHasState() {
            EntityLivingBase entity=(EntityLivingBase)this;
            return !entity.getActivePotionEffects().isEmpty() || !entity.getEntityData().hasNoTags();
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
            String id=LegacyPlayers.effectName(effect);
            return id==null || nexusLink().syncEffect(id,effect.getDuration(),effect.getAmplifier(),
                effect.getIsAmbient(),true,true,true,null).missingEffect();
        }
        default void removeRemote(int effect) {
            String id=LegacyPlayers.effect(effect);
            if (id!=null) nexusLink().syncEffect(id,0,0,false,false,false,false,null);
        }
        default void restoreModifiers() {
            if (nexusLink().takeRestored()) {
                EntityLivingBase entity=(EntityLivingBase)this;
                for (PotionEffect effect:CompanionState.effects(entity).values()) effectAdded(nexusLink(),entity,effect);
            }
        }
        boolean companionTickEffects(int ownerTickCount);
    }

    private static Potion potion(String name) {
        int id=LegacyPlayers.effect(name);
        return id<0 || id>=Potion.potionTypes.length ? null : Potion.potionTypes[id];
    }

    static Object activeEffect(Object receiver,String id) {
        Potion effect=potion(id);
        return effect==null ? null : ((EntityLivingBase)receiver).getActivePotionEffect(effect);
    }
    static ActorCall.Payload describeEffect(Object instance,String id,String generation) {
        PotionEffect effect=(PotionEffect)instance;
        return new ActorCall.Payload(id,generation,effect.getDuration(),effect.getAmplifier(),(effect.getIsAmbient()?2:0)|4|8);
    }
    static Boolean updateEffect(Object instance,ActorCall.Payload p) {
        PotionEffect effect=(PotionEffect)instance;
        Potion operand=potion(p.operand());
        if (operand==null) return null;
        PotionEffect before=snapshot(effect);
        effect.combine(new PotionEffect(operand.id,p.a()==-1 ? Integer.MAX_VALUE : p.a(),p.b(),(p.flags()&2)!=0));
        return changed(before,effect);
    }
    // 1.7's copy constructor omits the ambient bit, which combine can change.
    private static PotionEffect snapshot(PotionEffect effect) {
        return effect==null ? null : new PotionEffect(effect.getPotionID(),effect.getDuration(),effect.getAmplifier(),effect.getIsAmbient());
    }
    private static boolean changed(PotionEffect before,PotionEffect after) {
        if (before==null || after==null) return before!=after;
        return before.getDuration()!=after.getDuration() || before.getAmplifier()!=after.getAmplifier()
            || before.getIsAmbient()!=after.getIsAmbient();
    }

    private static Boolean syncEffect(EntityLivingBase target,ActorCall.Payload p) {
        int id=LegacyPlayers.effect(p.primary());
        Potion potion=id<0 || id>=Potion.potionTypes.length ? null : Potion.potionTypes[id];
        if (potion==null) return null;
        if ((p.flags()&ActorCall.EFFECT_PROBE)!=0) return true;
        if ((p.flags()&1)!=0) {
            PotionEffect prior=target.getActivePotionEffect(potion);
            PotionEffect before=snapshot(prior);
            target.addPotionEffect(new PotionEffect(id,p.a()==-1 ? Integer.MAX_VALUE : p.a(),
                p.b(),(p.flags()&2)!=0));
            return changed(before,target.getActivePotionEffect(potion));
        }
        boolean had=target.isPotionActive(potion);
        if (had) target.removePotionEffect(id);
        return had && !target.isPotionActive(potion);
    }

    private static Boolean cureEffects(EntityLivingBase target,ActorCall.Payload p) {
        int before=target.getActivePotionEffects().size();
        if (p.a()==ActorCall.CURE_ALL) target.clearActivePotions();
        else if (p.a()==ActorCall.CURE_ITEM) {
            ItemStack stack;
            try {
                stack=LegacyItems.project(com.nobodiiiii.nexus.bridge.SnbtFields.parse(p.primary()));
            } catch (java.io.IOException invalid) { return null; }
            if (LegacyStacks.empty(stack) || stack.getItem()==LegacyContent.STORED || p.b()<1) return null;
            target.curePotionEffects(LegacyStacks.copy(stack,p.b()));
        } else return null;
        return target.getActivePotionEffects().size()<before;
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
            if (target instanceof EntityPlayer) ZoneWorld.trackModifier(target.worldObj,target,instance,uuid,null);
            boolean present=instance.getModifier(uuid)!=null;
            if (present) instance.removeModifier(instance.getModifier(uuid));
            return present;
        }
        if (instance.getModifier(uuid)!=null) instance.removeModifier(instance.getModifier(uuid));
        net.minecraft.entity.ai.attributes.AttributeModifier mod=
            new net.minecraft.entity.ai.attributes.AttributeModifier(uuid,p.secondary(),amount,p.a())
                .setSaved((p.flags()&2)!=0);
        instance.applyModifier(mod);
        if (target instanceof EntityPlayer && (p.flags()&2)==0) {
            final net.minecraft.entity.ai.attributes.IAttributeInstance attribute=instance;
            ZoneWorld.trackModifier(target.worldObj,target,attribute,mod.getID(),() -> {
                if (attribute.getModifier(mod.getID())==mod) attribute.removeModifier(mod);
            });
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<net.minecraft.entity.ai.attributes.IAttribute,net.minecraft.entity.ai.attributes.AttributeModifier>
            modifiers(PotionEffect effect) {
        return Potion.potionTypes[effect.getPotionID()].func_111186_k();
    }

    private static void effectAdded(ActorLink link,EntityLivingBase holder,net.minecraft.potion.PotionEffect effect) {
        if (link==null || !link.valid() || effect==null) return;
        for (java.util.Map.Entry<net.minecraft.entity.ai.attributes.IAttribute,net.minecraft.entity.ai.attributes.AttributeModifier> entry
                : modifiers(effect).entrySet()) {
            net.minecraft.entity.ai.attributes.AttributeModifier mod=entry.getValue();
            double value=Potion.potionTypes[effect.getPotionID()].func_111183_a(effect.getAmplifier(),mod);
            link.syncAttribute(entry.getKey().getAttributeUnlocalizedName(),mod.getID().toString(),value,mod.getOperation(),false,true);
        }
    }

    private static void effectRemoved(ActorLink link,EntityLivingBase holder,net.minecraft.potion.PotionEffect effect) {
        if (link==null || !link.valid() || effect==null) return;
        for (java.util.Map.Entry<net.minecraft.entity.ai.attributes.IAttribute,net.minecraft.entity.ai.attributes.AttributeModifier> entry
                : modifiers(effect).entrySet()) {
            link.syncAttribute(entry.getKey().getAttributeUnlocalizedName(),entry.getValue().getID().toString(),0,0,false,false);
        }
    }

    private static boolean active(Object actor) {
        return !(actor instanceof net.minecraft.entity.player.EntityPlayerMP) || NativeBodies.epoch((Entity)actor)>=0;
    }
    public static net.minecraft.command.IEntitySelector eligible(Object level,net.minecraft.command.IEntitySelector predicate) {
        if (ZoneWorld.searching(level)==null) return predicate;
        return entity -> active(entity) && (predicate==null || predicate.isEntityApplicable(entity));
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

    /** World.getCollidingBoundingBoxes still asks both the candidate and the mover for their exact boxes. */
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
                value -> true);
        }
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || world!=server.runtime.mc.theWorld || mover!=server.runtime.mc.thePlayer
                || !server.runtime.mc.func_152345_ab() || !LegacyBindings.inOverworld(server.runtime.mc)) return local;
        LegacyBox box=server.box;
        if (box==null || box.archived()) return local;
        MovementActors projection=ZoneWorld.movementActors(box.world,box.manifest().layoutRevision());
        return projection==null ? local : projection.merge(local,world,area.minX,area.minY,area.minZ,
            area.maxX,area.maxY,area.maxZ,link -> create(world,link),Entity.class,
            value -> true);
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    public static List merge(List nativeList,Object level,Object filter,Object bounds,Object test) {
        ZoneWorld site=ZoneWorld.querying(level);
        if (site==null || nativeList==null) return nativeList;
        AxisAlignedBB area=(AxisAlignedBB)bounds;
        return ActorQueries.merge(nativeList,site,filter,false,area.minX,area.minY,area.minZ,
                area.maxX,area.maxY,area.maxZ,NativeActors::active,value -> {
            if (filter instanceof Class && !((Class)filter).isInstance(value)) return false;
            return test==null || ((net.minecraft.command.IEntitySelector)test).isEntityApplicable((Entity)value);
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
        return b==null ? null : AxisAlignedBB.getBoundingBox(b.x0(),b.y0(),b.z0(),b.x1(),b.y1(),b.z1());
    }
    private static void update(Entity entity,ActorBody state) {
        entity.isDead=false;
        entity.setPosition(state.x(),state.y(),state.z());
        entity.rotationYaw=state.yaw(); entity.rotationPitch=state.pitch();
        entity.boundingBox.setBB(box(state.bounds()));
        entity.motionX=state.dx();entity.motionY=state.dy();entity.motionZ=state.dz();
        entity.noClip=state.has(GHOST);
        entity.preventEntitySpawning=state.has(BLOCKS_BUILDING);
        entity.hurtResistantTime=state.invulnerableTime();
        entity.onGround=state.has(GROUND);
        entity.setSneaking(state.has(CROUCH));
        entity.setSprinting(state.has(SPRINT));
        entity.setInvisible(state.has(INVISIBLE));
        if (entity instanceof EntityLivingBase) {
            EntityLivingBase living=(EntityLivingBase)entity;
            if (state.maximum()>0) living.getEntityAttribute(SharedMonsterAttributes.maxHealth).setBaseValue(state.maximum());
            living.hurtTime=state.hurtTime();
            living.setHealth(state.health());
        }
    }

    private static final class Avatar extends EntityPlayer implements CompanionEffects {
        private boolean refreshing;
        private final ActorLink link;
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
            LegacyBox box=LegacyHooks.box(worldObj);
            return box!=null && box.live() ? box.owner.resident() : null;
        }
        @Override public net.minecraftforge.common.IExtendedEntityProperties getExtendedProperties(String key) {
            net.minecraftforge.common.IExtendedEntityProperties value=super.getExtendedProperties(key);
            if (value!=null) return value;
            EntityPlayer owner=attachmentOwner();
            return owner==null ? null : owner.getExtendedProperties(key);
        }
        @Override public void addChatMessage(net.minecraft.util.IChatComponent text) {}
        @Override public boolean canCommandSenderUseCommand(int level,String name) { return false; }
        @Override public net.minecraft.util.ChunkCoordinates getPlayerCoordinates() {
            return new net.minecraft.util.ChunkCoordinates((int)Math.floor(posX),(int)Math.floor(posY),(int)Math.floor(posZ));
        }

        @Override public void knockBack(Entity source,float amount,double x,double z) { if (link!=null) link.knockback(source,amount,x,z); }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : worldObj.getScoreboard().getTeam(link.body().team());
        }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ItemStack getPickedResult(net.minecraft.util.MovingObjectPosition hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public boolean isBlocking() { return link==null ? super.isBlocking() : link.body().has(BLOCKING); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public boolean isEntityInvulnerable() {
            return link==null ? super.isEntityInvulnerable() : link.body().has(INVULNERABLE);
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
            if (!getActivePotionEffects().isEmpty()) super.updatePotionEffects();
            return nexusHasState();
        }
        @Override public void addPotionEffect(PotionEffect effect) {
            if (link==null) super.addPotionEffect(effect);
            else if (route(effect)) {
                super.addPotionEffect(effect);
                link.checkpoint(false);
            }
        }
        @Override public boolean isPotionActive(Potion potion) { return isPotionActive(potion.id); }
        @Override public boolean isPotionActive(int potion) {
            if (super.isPotionActive(potion)) return true;
            String id=LegacyPlayers.effect(potion);
            return !refreshing && link!=null && link.activeReference() && id!=null && link.hasEffect(id);
        }
        @Override public PotionEffect getActivePotionEffect(Potion potion) {
            PotionEffect local=super.getActivePotionEffect(potion);
            String id=LegacyPlayers.effect(potion.id);
            if (local!=null || refreshing || link==null || !link.activeReference() || id==null) return local;
            return (PotionEffect)link.readEffect(id,entry -> new EffectView(potion,entry,entry.value()));
        }
        @Override public void removePotionEffect(int potion) {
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
        @Override public AxisAlignedBB getBoundingBox() { return link==null ? null : box(link.body().collision()); }
        @Override public void onUpdate() {}
        @Override public void applyEntityCollision(Entity source) { if (link!=null) link.push(source); }
        @Override public void addVelocity(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean attackEntityFrom(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void onKillEntity(EntityLivingBase victim) { link.killed(victim); }
        @Override public java.util.UUID getUniqueID() { return link==null ? super.getUniqueID() : link.body().key().uuid(); }
    }
    private static final class Living extends EntityLivingBase implements CompanionEffects {
        private boolean refreshing;
        private final ActorLink link;
        Living(World world,ActorLink link) {
            super(world);
            this.link=link;
        }
        @Override public ItemStack getHeldItem() { return null; }
        @Override public ItemStack getEquipmentInSlot(int slot) { return null; }
        @Override public void setCurrentItemOrArmor(int slot,ItemStack stack) {}
        @Override public ItemStack[] getLastActiveItems() { return new ItemStack[5]; }
        @Override public void knockBack(Entity source,float amount,double x,double z) { if (link!=null) link.knockback(source,amount,x,z); }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : worldObj.getScoreboard().getTeam(link.body().team());
        }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ItemStack getPickedResult(net.minecraft.util.MovingObjectPosition hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public ActorLink nexusLink() { return link; }
        @Override public boolean isEntityInvulnerable() {
            return link==null ? super.isEntityInvulnerable() : link.body().has(INVULNERABLE);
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
            if (!getActivePotionEffects().isEmpty()) super.updatePotionEffects();
            return nexusHasState();
        }
        @Override public void addPotionEffect(PotionEffect effect) {
            if (link==null) super.addPotionEffect(effect);
            else if (route(effect)) {
                super.addPotionEffect(effect);
                link.checkpoint(false);
            }
        }
        @Override public boolean isPotionActive(Potion potion) { return isPotionActive(potion.id); }
        @Override public boolean isPotionActive(int potion) {
            if (super.isPotionActive(potion)) return true;
            String id=LegacyPlayers.effect(potion);
            return !refreshing && link!=null && link.activeReference() && id!=null && link.hasEffect(id);
        }
        @Override public PotionEffect getActivePotionEffect(Potion potion) {
            PotionEffect local=super.getActivePotionEffect(potion);
            String id=LegacyPlayers.effect(potion.id);
            if (local!=null || refreshing || link==null || !link.activeReference() || id==null) return local;
            return (PotionEffect)link.readEffect(id,entry -> new EffectView(potion,entry,entry.value()));
        }
        @Override public void removePotionEffect(int potion) {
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
        @Override public AxisAlignedBB getBoundingBox() { return link==null ? null : box(link.body().collision()); }
        @Override public void onUpdate() {}
        @Override public void applyEntityCollision(Entity source) { if (link!=null) link.push(source); }
        @Override public void addVelocity(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean attackEntityFrom(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void onKillEntity(EntityLivingBase victim) { link.killed(victim); }
        @Override public java.util.UUID getUniqueID() { return link==null ? super.getUniqueID() : link.body().key().uuid(); }
    }
    private static final class ArrowView extends net.minecraft.entity.projectile.EntityArrow implements ActorReference {
        private final ActorLink link;
        ArrowView(World world,ActorLink link) {
            super(world);
            this.link=link;
        }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ItemStack getPickedResult(net.minecraft.util.MovingObjectPosition hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public ActorLink nexusLink() { return link; }
        @Override public boolean isEntityInvulnerable() {
            return link==null ? super.isEntityInvulnerable() : link.body().has(INVULNERABLE);
        }
        @Override public void nexusRemoved() { this.isDead=true; }
        @Override public void nexusRefresh() { update(this,link.body()); }
        @Override public boolean isEntityAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean canBePushed() { return link!=null && link.pushable(); }
        @Override public float getCollisionBorderSize() { return link==null ? 0 : link.body().radius(); }
        @Override public AxisAlignedBB getBoundingBox() { return link==null ? null : box(link.body().collision()); }
        @Override public void onUpdate() {}
        @Override public void applyEntityCollision(Entity source) { if (link!=null) link.push(source); }
        @Override public void addVelocity(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean attackEntityFrom(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void onKillEntity(EntityLivingBase victim) { link.killed(victim); }
        @Override public java.util.UUID getUniqueID() { return link==null ? super.getUniqueID() : link.body().key().uuid(); }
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
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ItemStack getPickedResult(net.minecraft.util.MovingObjectPosition hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public ActorLink nexusLink() { return link; }
        @Override public boolean isEntityInvulnerable() {
            return link==null ? super.isEntityInvulnerable() : link.body().has(INVULNERABLE);
        }
        @Override public void nexusRemoved() { this.isDead=true; }
        @Override public void nexusRefresh() { update(this,link.body()); }
        @Override public boolean isEntityAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean canBePushed() { return link!=null && link.pushable(); }
        @Override public float getCollisionBorderSize() { return link==null ? 0 : link.body().radius(); }
        @Override public AxisAlignedBB getBoundingBox() { return link==null ? null : box(link.body().collision()); }
        @Override public void onUpdate() {}
        @Override public void applyEntityCollision(Entity source) { if (link!=null) link.push(source); }
        @Override public void addVelocity(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean attackEntityFrom(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void onKillEntity(EntityLivingBase victim) { link.killed(victim); }
        @Override public java.util.UUID getUniqueID() { return link==null ? super.getUniqueID() : link.body().key().uuid(); }
    }
}
