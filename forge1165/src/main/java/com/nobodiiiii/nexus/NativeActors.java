package com.nobodiiiii.nexus;

import com.mojang.authlib.GameProfile;
import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import net.minecraft.util.DamageSource;
import net.minecraft.util.math.BlockPos;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.inventory.EquipmentSlotType;
import net.minecraft.util.HandSide;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.ai.attributes.*;
import net.minecraft.potion.Effect;
import net.minecraft.potion.EffectInstance;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.ProjectileEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;

import net.minecraft.util.math.AxisAlignedBB;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;
import static com.nobodiiiii.nexus.actor.ActorBody.*;

/** Native types for synchronous arguments only. The base constructor guard precedes effectful Forge hooks. */
public final class NativeActors {
    private NativeActors() {}

    static Boolean invoke(ZoneWorld state,Entity target,ActorCall request) {
        switch(request.method()) {
            case PUSH:
                ActorReference argument=state.argument(request.source());
                if (argument==null) return null;
                target.push((Entity)argument);
                return true;
            case VELOCITY:
                target.push(request.x(),request.y(),request.z());
                return true;
            case HURT:
                ActorDamage hit=request.damage();
                Entity direct=(Entity)state.resolve(hit.direct());
                Entity cause=hit.direct()==hit.cause()?direct:(Entity)state.resolve(hit.cause());
                if (hit.direct()!=null && direct==null || hit.cause()!=null && cause==null) return null;
                DamageSource source=NativeDamage.restore(target,hit,direct,cause);
                if (source==null) return null;
                return target.hurt(source,(float)request.x());
            case KNOCKBACK:
                if (!(target instanceof LivingEntity)) return null;
                ((LivingEntity)target).knockback((float)request.x(),request.y(),request.z());
                return true;
            case KILLED:
                Entity victim=(Entity)state.argument(request.source());
                if (!(victim instanceof LivingEntity)) return null;
                target.killed((net.minecraft.world.server.ServerWorld)target.level,(LivingEntity)victim);
                return true;
            case SET_VELOCITY:
                target.setDeltaMovement(request.x(),request.y(),request.z());
                if (request.payload()!=null && (request.payload().flags()&ActorCall.VEL_SYNC_MARK)!=0) target.hurtMarked=true;
                return true;
            case SET_HEALTH:
                ((LivingEntity)target).setHealth((float)request.x());
                return true;
            case SET_ABSORPTION:
                ((LivingEntity)target).setAbsorptionAmount((float)request.x());
                return true;
            case HEAL:
                if (!(target instanceof LivingEntity)) return null;
                ((LivingEntity)target).heal((float)request.x());
                return true;
            case IGNITE:
                int ticks=(int)request.x();
                if ((int)request.y()==ActorCall.IGNITE_SECONDS) target.setSecondsOnFire(ticks);
                else if ((int)request.y()==ActorCall.IGNITE_REMAINING) target.setRemainingFireTicks(ticks);
                else target.setRemainingFireTicks(Math.max(target.getRemainingFireTicks(),ticks));
                return true;
            case EFFECT_HURT:
            case EFFECT_END:
                return null;
            case EFFECT_TICK:
                return target instanceof CompanionEffects && ((CompanionEffects)target).companionTickEffects((int)request.x());
            case EFFECT_HAS:
                Effect type=resolve(request.payload().primary());
                return type!=null && ((LivingEntity)target).hasEffect(type);
            case EFFECT_CLEAR:
            case EFFECT_CURE:
                if (!(target instanceof LivingEntity) || request.payload()==null) return null;
                return cureEffects((LivingEntity)target,request.payload());
            case EFFECT_SYNC:
                if (!(target instanceof LivingEntity) || request.payload()==null) return null;
                return syncEffect((LivingEntity)target,request.payload());
            case ATTRIBUTE_MOD:
                if (!(target instanceof LivingEntity) || request.payload()==null) return null;
                return syncAttribute((LivingEntity)target,request.x(),request.payload());
            default: throw new IllegalStateException("Invalid entity method");
        }
    }

    private static String effectId(Effect effect) {
        ResourceLocation key=effect.getRegistryName();
        return key==null ? null : key.toString();
    }

    private static Effect resolve(String id) {
        ResourceLocation key=ResourceLocation.tryParse(id);
        return key!=null && ForgeRegistries.POTIONS.containsKey(key) ? ForgeRegistries.POTIONS.getValue(key) : null;
    }

    static Object activeEffect(Object receiver,String id) {
        Effect type=resolve(id);
        return type==null ? null : ((LivingEntity)receiver).getEffect(type);
    }

    static ActorCall.Payload describeEffect(Object instance,String id,String generation) {
        EffectInstance effect=(EffectInstance)instance;
        return new ActorCall.Payload(id,generation,effect.getDuration(),effect.getAmplifier(),
            (effect.isAmbient()?2:0) | (effect.isVisible()?4:0) | (effect.showIcon()?8:0));
    }

    static Boolean updateEffect(Object instance,ActorCall.Payload p) {
        Effect operand=resolve(p.operand());
        if (operand==null) return null;
        return ((EffectInstance)instance).update(new EffectInstance(operand,p.a()==-1 ? Integer.MAX_VALUE : p.a(),p.b(),
            (p.flags()&2)!=0,(p.flags()&4)!=0,(p.flags()&8)!=0));
    }

    private static final class EffectView extends EffectInstance implements ActorLink.EffectView {
        private static final EffectFields FIELDS=new EffectFields(EffectInstance.class,
            "field_76460_b","field_76461_c","field_82724_e","field_188421_h","field_205349_i");
        private final ActorLink.Effect handle;
        EffectView(Effect effect,ActorLink.Effect handle,ActorCall.Payload p) {
            super(effect,p.a()==-1 ? Integer.MAX_VALUE : p.a(),p.b(),(p.flags()&2)!=0,(p.flags()&4)!=0,(p.flags()&8)!=0);
            this.handle=handle;
        }
        @Override public void refreshEffect(ActorCall.Payload p) {
            FIELDS.apply(this,p.a()!=-1 ? p : new ActorCall.Payload(p.primary(),p.secondary(),Integer.MAX_VALUE,p.b(),p.flags()));
        }
        @Override public int getDuration() {
            int ticks=handle==null ? super.getDuration() : handle.value().a();
            return ticks==-1 ? Integer.MAX_VALUE : ticks;
        }
        @Override public int getAmplifier() { return handle==null ? super.getAmplifier() : handle.value().b(); }
        @Override public boolean isAmbient() { return handle==null ? super.isAmbient() : (handle.value().flags()&2)!=0; }
        @Override public boolean isVisible() { return handle==null ? super.isVisible() : (handle.value().flags()&4)!=0; }
        @Override public boolean showIcon() { return handle==null ? super.showIcon() : (handle.value().flags()&8)!=0; }
        @Override public boolean update(EffectInstance next) {
            return handle.update(effectId(next.getEffect()),next.getDuration(),next.getAmplifier(),
                next.isAmbient(),next.isVisible(),next.showIcon());
        }
    }

    private interface CompanionEffects extends ActorReference {
        default boolean nexusAdopt(Object frozen) {
            LivingEntity from=(LivingEntity)frozen,target=(LivingEntity)this;
            for (EffectInstance effect:new java.util.ArrayList<>(from.getActiveEffects())) {
                ActorCall.Reply reply=nexusLink().probeEffect(effectId(effect.getEffect()));
                if (!reply.executed()) return false;
                if (!reply.missingEffect()) continue;
                if (!from.getActiveEffectsMap().remove(effect.getEffect(),effect)) return false;
                effect.getEffect().removeAttributeModifiers(from,from.getAttributes(),effect.getAmplifier());
                target.getActiveEffectsMap().put(effect.getEffect(),effect);
                modifiers(nexusLink(),effect,true);
                nexusLink().checkpoint(false);
            }
            return true;
        }
        default boolean nexusHasState() {
            LivingEntity entity=(LivingEntity)this;
            return !entity.getActiveEffectsMap().isEmpty() || !entity.getPersistentData().isEmpty();
        }
        default boolean nexusRestore(String key) {
            LivingEntity entity=(LivingEntity)this;
            return CompanionState.of(entity).restore(key,entity);
        }
        default void nexusStore(String key,boolean present,boolean closing) {
            LivingEntity entity=(LivingEntity)this;
            CompanionState.of(entity).track(key,entity,present,closing);
        }
        default ActorCall.Reply route(EffectInstance effect) {
            return nexusLink().syncEffect(effectId(effect.getEffect()),effect.getDuration(),effect.getAmplifier(),
                effect.isAmbient(),effect.isVisible(),effect.showIcon(),true,null);
        }
        default void restoreModifiers() {
            if (nexusLink().takeRestored())
                for (EffectInstance effect:((LivingEntity)this).getActiveEffects()) modifiers(nexusLink(),effect,true);
        }
        boolean companionTickEffects(int ownerTickCount);
    }

    private static Boolean syncEffect(LivingEntity target,ActorCall.Payload p) {
        Effect effect=resolve(p.primary());
        if (effect==null) return null;
        if ((p.flags()&ActorCall.EFFECT_PROBE)!=0) return true;
        if ((p.flags()&1)==0) return target.removeEffect(effect);
        return target.addEffect(new EffectInstance(effect,p.a()==-1 ? Integer.MAX_VALUE : p.a(),p.b(),
            (p.flags()&2)!=0,(p.flags()&4)!=0,(p.flags()&8)!=0));
    }

    private static Boolean cureEffects(LivingEntity target,ActorCall.Payload p) {
        if (p.a()==ActorCall.CURE_ALL) return target.removeAllEffects();
        if (p.a()!=ActorCall.CURE_ITEM || p.b()<1) return null;
        ItemStack stack;
        try { stack=LegacyItems.project(com.nobodiiiii.nexus.bridge.SnbtFields.parse(p.primary())); }
        catch (java.io.IOException invalid) { return null; }
        if (stack.isEmpty() || stack.getItem()==LegacyContent.STORED) return null;
        return target.curePotionEffects(LegacyStacks.copy(stack,p.b()));
    }

    private static Boolean syncAttribute(LivingEntity target,double amount,ActorCall.Payload p) {
        ResourceLocation id=ResourceLocation.tryParse(
            com.nobodiiiii.nexus.bridge.PlayerCompatibility.canonicalAttribute(p.primary()));
        if (id==null || !ForgeRegistries.ATTRIBUTES.containsKey(id)) return null;
        Attribute attribute=ForgeRegistries.ATTRIBUTES.getValue(id);
        ModifiableAttributeInstance instance=attribute==null ? null : target.getAttribute(attribute);
        if (instance==null) return null;
        java.util.UUID uuid;
        try { uuid=java.util.UUID.fromString(p.secondary()); }
        catch (IllegalArgumentException invalid) {
            uuid=java.util.UUID.nameUUIDFromBytes(p.secondary().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if ((p.flags()&1)==0) {
            if (target instanceof PlayerEntity) ZoneWorld.trackModifier(target.level,target,instance,uuid,null);
            boolean present=instance.getModifier(uuid)!=null;
            if (present) instance.removeModifier(uuid);
            return present;
        }
        AttributeModifier.Operation operation=AttributeModifier.Operation.fromValue(p.a());
        instance.removeModifier(uuid);
        AttributeModifier mod=new AttributeModifier(uuid,p.secondary(),amount,operation);
        if ((p.flags()&2)!=0) instance.addPermanentModifier(mod);
        else {
            instance.addTransientModifier(mod);
            if (target instanceof PlayerEntity) ZoneWorld.trackModifier(target.level,target,instance,mod.getId(),()->{
                if (instance.getModifier(mod.getId())==mod) instance.removeModifier(mod.getId());
            });
        }
        return true;
    }

    private static void modifiers(ActorLink link,EffectInstance effect,boolean add) {
        if (link==null || !link.valid() || effect==null) return;
        for (java.util.Map.Entry<Attribute,AttributeModifier> entry:effect.getEffect().getAttributeModifiers().entrySet()) {
            ResourceLocation id=entry.getKey().getRegistryName();
            if (id==null) continue;
            AttributeModifier mod=entry.getValue();
            double value=add ? effect.getEffect().getAttributeModifierValue(effect.getAmplifier(),mod) : 0;
            link.syncAttribute(id.toString(),mod.getId().toString(),value,add ? mod.getOperation().toValue() : 0,false,add);
        }
    }

    private static boolean active(Object actor) {
        return !(actor instanceof net.minecraft.entity.player.ServerPlayerEntity) || NativeBodies.epoch((Entity)actor)>=0;
    }

    private static final class CollisionTest implements Predicate<Entity> {
        final Predicate<? super Entity> test;
        CollisionTest(Predicate<? super Entity> test) { this.test=test; }
        public boolean test(Entity value) { return active(value) && test.test(value); }
    }

    public static Predicate<Entity> eligible(Object level,Predicate<Entity> predicate) {
        if (predicate instanceof CollisionTest || ZoneWorld.searching(level)==null) return predicate;
        return value -> active(value) && (predicate==null || predicate.test(value));
    }

    @SuppressWarnings("unchecked")
    public static List<Entity> collisionCandidates(net.minecraft.world.IEntityReader view,Entity mover,
                                                    AxisAlignedBB area,Predicate<? super Entity> test) {
        if (!Features.ENTITY_QUERY || !(view instanceof World)) return view.getEntities(mover,area,test);
        World level=(World)view;
        if (!level.isClientSide && ZoneWorld.querying(level)!=null)
            return view.getEntities(mover,area,new CollisionTest(test));
        List<Entity> local=view.getEntities(mover,area,test);
        if (mover==null) return local;
        if (!level.isClientSide) {
            ZoneWorld state=ZoneWorld.movementValidation(level,mover);
            if (state==null) return local;
            return ActorQueries.merge(local,state,mover,false,area.minX,area.minY,area.minZ,
                area.maxX,area.maxY,area.maxZ,NativeActors::active,value -> test.test((Entity)value) ? value : null,
                Integer.MAX_VALUE,false,true);
        }
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || level!=server.runtime.mc.level || mover!=server.runtime.mc.player
                || !server.runtime.mc.isSameThread() || !LegacyBindings.inOverworld(server.runtime.mc)) return local;
        LegacyBox box=server.box;
        if (box==null || box.archived()) return local;
        MovementActors projection=ZoneWorld.movementActors(box.world,box.manifest().layoutRevision());
        return projection==null ? local : projection.merge(local,level,area.minX,area.minY,area.minZ,
            area.maxX,area.maxY,area.maxZ,link -> create(level,link),Entity.class,test);
    }

    public static AxisAlignedBB collisionBox(Entity candidate) {
        if (candidate instanceof ActorReference) {
            ActorBody body=((ActorReference)candidate).nexusLink().body();
            ActorBody.Box box=body.collision();
            if (box!=null && !box.equals(body.bounds()))
                return new AxisAlignedBB(box.x0(),box.y0(),box.z0(),box.x1(),box.y1(),box.z1());
        }
        return candidate.getBoundingBox();
    }

    public static java.util.function.Function<Entity,AxisAlignedBB> collisionBoxes() { return NativeActors::collisionBox; }

    static boolean projectile(Entity e) { return e instanceof ProjectileEntity; }

    static ActorReference create(World level,ActorLink link) {
        if (!ActorLink.Guarded.class.isAssignableFrom(Entity.class)) return null;
        ActorBody state=link.body();
        if (state.has(PLAYER)) return new Avatar(level,link);
        if (state.has(LIVING)) return new Living(level,link);
        if (state.has(ARROW)) return new ArrowView(level,link);
        return new Body(level,link);
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    public static List merge(List nativeList,Object level,Object filter,Object bounds,Object test) {
        ZoneWorld site=ZoneWorld.querying(level);
        if (site==null || nativeList==null) return nativeList;
        // The backing type of a generic reference supplies native data defaults only.
        // A registry-specific predicate may cast to a subclass the reference cannot represent.
        if (filter instanceof EntityType && filter!=EntityType.PLAYER) return nativeList;
        AxisAlignedBB area=(AxisAlignedBB)bounds;
        return ActorQueries.merge(nativeList,site,filter,false,area.minX,area.minY,area.minZ,
                area.maxX,area.maxY,area.maxZ,NativeActors::active,value -> {
            if (filter instanceof Class && !((Class)filter).isInstance(value)) return null;
            if (filter instanceof EntityType && ((Entity)value).getType()!=filter) return null;
            return test==null || ((Predicate)test).test(value) ? value : null;
        },Integer.MAX_VALUE,false,test instanceof CollisionTest);
    }

    @SuppressWarnings("rawtypes")
    public static List players(List nativeList,Object level) {
        ZoneWorld site=ZoneWorld.querying(level);
        if (site==null) site=ZonePlayerIndex.playerQuery(level);
        if (site==null && Features.ENTITY_QUERY && level instanceof net.minecraft.world.server.ServerWorld
                && ((World)level).getServer().isSameThread() && nativeList.size()==1 && !active(nativeList.get(0)))
            return Collections.emptyList();
        if (site==null) return nativeList;
        return ActorQueries.merge(nativeList,site,null,true,-30001024,-30001024,-30001024,
            30001024,30001024,30001024,NativeActors::active,player -> true);
    }

    private static void update(Entity entity,ActorBody state) {
        entity.setUUID(state.key().uuid());
        entity.setPos(state.x(),state.y(),state.z());
        entity.yRot=state.yaw();
        entity.xRot=state.pitch();
        ActorBody.Box b=state.bounds();
        entity.setBoundingBox(new AxisAlignedBB(b.x0(),b.y0(),b.z0(),b.x1(),b.y1(),b.z1()));
        entity.setDeltaMovement(state.dx(),state.dy(),state.dz());
        entity.setRemainingFireTicks(state.fireTicks());
        entity.noPhysics=state.has(GHOST);
        entity.blocksBuilding=state.has(BLOCKS_BUILDING);
        entity.setInvulnerable(state.has(INVULNERABLE));
        entity.invulnerableTime=state.invulnerableTime();
        entity.setOnGround(state.has(GROUND));
        entity.setShiftKeyDown(state.has(CROUCH));
        entity.setSprinting(state.has(SPRINT));
        entity.setInvisible(state.has(INVISIBLE));
        if (entity instanceof LivingEntity) {
            LivingEntity living=(LivingEntity)entity;
            net.minecraft.entity.ai.attributes.ModifiableAttributeInstance max=living.getAttribute(Attributes.MAX_HEALTH);
            if (max!=null && state.maximum()>0 && max.getBaseValue()!=state.maximum()) max.setBaseValue(state.maximum());
            living.hurtTime=state.hurtTime();
            living.setHealth(state.health());
        }
    }

    private static final class Avatar extends PlayerEntity implements CompanionEffects {
        private boolean refreshing;
        private final ActorLink link;
        Avatar(World level,ActorLink link) {
            super(level,BlockPos.ZERO,0,new GameProfile(link.body().key().uuid(),link.body().name()));
            this.link=link;
        }
        @Override public boolean isCreative() { return link!=null && link.body().has(CREATIVE); }
        @Override public boolean isSpectator() { return link!=null && link.body().has(SPECTATOR); }
        @Override public void knockback(float amount,double x,double z) { if (link!=null) link.knockback(null,amount,x,z); }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : getCommandSenderWorld().getScoreboard().getPlayerTeam(link.body().team());
        }
        @Override public boolean isVehicle() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.util.math.RayTraceResult hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public void nexusMenu(Object menu) {
            containerMenu=menu==null ? inventoryMenu : (net.minecraft.inventory.container.Container)menu;
        }
        @Override public void nexusRemoved() { nexusMenu(null); removed=true; }
        @Override public void nexusRefresh() {
            refreshing=true;
            try {
                ActorBody body=link.body();
                abilities.invulnerable=body.has(PLAYER_INVULNERABLE);
                abilities.instabuild=body.has(INSTANT_BUILD);
                update(this,body);
            } finally { refreshing=false; }
        }
        @Override public boolean companionTickEffects(int ownerTickCount) {
            tickCount=ownerTickCount;
            restoreModifiers();
            if (!getActiveEffectsMap().isEmpty()) super.tickEffects();
            return nexusHasState();
        }
        @Override public boolean addEffect(EffectInstance effect) {
            if (link==null) return super.addEffect(effect);
            ActorCall.Reply reply=route(effect);
            if (!reply.missingEffect()) return reply.result();
            boolean added=super.addEffect(effect);
            link.checkpoint(false);
            return added;
        }
        @Override public boolean hasEffect(Effect effect) {
            return super.hasEffect(effect) || !refreshing && link!=null && link.activeReference()
                && effect!=null && effect.getRegistryName()!=null && link.hasEffect(effectId(effect));
        }
        @Override public EffectInstance getEffect(Effect effect) {
            EffectInstance local=super.getEffect(effect);
            if (local!=null || refreshing || link==null || !link.activeReference()
                    || effect==null || effect.getRegistryName()==null) return local;
            return (EffectInstance)link.readEffect(effectId(effect),entry->new EffectView(effect,entry,entry.value()));
        }
        @Override public boolean removeEffect(Effect effect) {
            if (link==null || super.hasEffect(effect)) return super.removeEffect(effect);
            return link.syncEffect(effectId(effect),0,0,false,false,false,false,null).result();
        }
        @Override protected void onEffectUpdated(EffectInstance effect,boolean reapply) {
            super.onEffectUpdated(effect,reapply);
            if (!refreshing && reapply) modifiers(link,effect,true);
        }
        @Override protected void onEffectAdded(EffectInstance effect) {
            super.onEffectAdded(effect);
            if (!refreshing) modifiers(link,effect,true);
        }
        @Override protected void onEffectRemoved(EffectInstance effect) {
            super.onEffectRemoved(effect);
            if (!refreshing) modifiers(link,effect,false);
        }
        @Override public void setDeltaMovement(net.minecraft.util.math.vector.Vector3d v) {
            if (refreshing || link==null) super.setDeltaMovement(v);
            else link.setVelocity(v.x,v.y,v.z,false);
        }
        @Override public boolean isBlocking() { return link!=null && link.body().has(BLOCKING); }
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
        @Override public void setRemainingFireTicks(int ticks) {
            if (!refreshing && link!=null) link.ignite(ticks,ActorCall.IGNITE_REMAINING);
            else super.setRemainingFireTicks(ticks);
        }
        @Override public void setSecondsOnFire(int seconds) {
            if (!refreshing && link!=null) link.ignite(seconds,ActorCall.IGNITE_SECONDS);
            else super.setSecondsOnFire(seconds);
        }
        @Override public boolean isAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean isPickable() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean isPushable() { return link!=null && link.pushable(); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().collision()!=null; }
        @Override public float getPickRadius() { return link==null ? 0 : link.body().radius(); }
        @Override public void tick() {}
        @Override public void push(Entity source) { if (link!=null) link.push(source); }
        @Override public void push(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean hurt(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void killed(net.minecraft.world.server.ServerWorld level,LivingEntity victim) { link.killed(victim); }
    }

    private static final class Living extends LivingEntity implements CompanionEffects {
        private boolean refreshing;
        private final ActorLink link;
        Living(World level,ActorLink link) {
            super(EntityType.ARMOR_STAND,level);
            this.link=link;
        }
        @Override public Iterable<ItemStack> getArmorSlots() { return Collections.nCopies(4,ItemStack.EMPTY); }
        @Override public ItemStack getItemBySlot(EquipmentSlotType slot) { return ItemStack.EMPTY; }
        @Override public void setItemSlot(EquipmentSlotType slot,ItemStack item) {}
        @Override public HandSide getMainArm() { return HandSide.RIGHT; }
        @Override public void knockback(float amount,double x,double z) { if (link!=null) link.knockback(null,amount,x,z); }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : getCommandSenderWorld().getScoreboard().getPlayerTeam(link.body().team());
        }
        @Override public boolean isVehicle() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.util.math.RayTraceResult hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public void nexusRemoved() { removed=true; }
        @Override public void nexusRefresh() {
            refreshing=true;
            try {
                ActorBody body=link.body();
                update(this,body);
            } finally { refreshing=false; }
        }
        @Override public boolean companionTickEffects(int ownerTickCount) {
            tickCount=ownerTickCount;
            restoreModifiers();
            if (!getActiveEffectsMap().isEmpty()) super.tickEffects();
            return nexusHasState();
        }
        @Override public boolean addEffect(EffectInstance effect) {
            if (link==null) return super.addEffect(effect);
            ActorCall.Reply reply=route(effect);
            if (!reply.missingEffect()) return reply.result();
            boolean added=super.addEffect(effect);
            link.checkpoint(false);
            return added;
        }
        @Override public boolean hasEffect(Effect effect) {
            return super.hasEffect(effect) || !refreshing && link!=null && link.activeReference()
                && effect!=null && effect.getRegistryName()!=null && link.hasEffect(effectId(effect));
        }
        @Override public EffectInstance getEffect(Effect effect) {
            EffectInstance local=super.getEffect(effect);
            if (local!=null || refreshing || link==null || !link.activeReference()
                    || effect==null || effect.getRegistryName()==null) return local;
            return (EffectInstance)link.readEffect(effectId(effect),entry->new EffectView(effect,entry,entry.value()));
        }
        @Override public boolean removeEffect(Effect effect) {
            if (link==null || super.hasEffect(effect)) return super.removeEffect(effect);
            return link.syncEffect(effectId(effect),0,0,false,false,false,false,null).result();
        }
        @Override protected void onEffectUpdated(EffectInstance effect,boolean reapply) {
            super.onEffectUpdated(effect,reapply);
            if (!refreshing && reapply) modifiers(link,effect,true);
        }
        @Override protected void onEffectAdded(EffectInstance effect) {
            super.onEffectAdded(effect);
            if (!refreshing) modifiers(link,effect,true);
        }
        @Override protected void onEffectRemoved(EffectInstance effect) {
            super.onEffectRemoved(effect);
            if (!refreshing) modifiers(link,effect,false);
        }
        @Override public void setDeltaMovement(net.minecraft.util.math.vector.Vector3d v) {
            if (refreshing || link==null) super.setDeltaMovement(v);
            else link.setVelocity(v.x,v.y,v.z,false);
        }
        @Override public boolean isBlocking() { return link!=null && link.body().has(BLOCKING); }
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
        @Override public void setRemainingFireTicks(int ticks) {
            if (!refreshing && link!=null) link.ignite(ticks,ActorCall.IGNITE_REMAINING);
            else super.setRemainingFireTicks(ticks);
        }
        @Override public void setSecondsOnFire(int seconds) {
            if (!refreshing && link!=null) link.ignite(seconds,ActorCall.IGNITE_SECONDS);
            else super.setSecondsOnFire(seconds);
        }
        @Override public boolean isAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean isPickable() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean isPushable() { return link!=null && link.pushable(); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().collision()!=null; }
        @Override public float getPickRadius() { return link==null ? 0 : link.body().radius(); }
        @Override public void tick() {}
        @Override public void push(Entity source) { if (link!=null) link.push(source); }
        @Override public void push(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean hurt(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void killed(net.minecraft.world.server.ServerWorld level,LivingEntity victim) { link.killed(victim); }
    }

    private static final class ArrowView extends net.minecraft.entity.projectile.ArrowEntity implements ActorReference {
        private final ActorLink link;
        ArrowView(World level,ActorLink link) {
            super(EntityType.ARROW,level);
            this.link=link;
        }
        @Override public byte getPierceLevel() { return link==null ? 0 : (byte)link.body().pierce(); }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : getCommandSenderWorld().getScoreboard().getPlayerTeam(link.body().team());
        }
        @Override public boolean isVehicle() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.util.math.RayTraceResult hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public void nexusRemoved() { removed=true; }
        @Override public void nexusRefresh() { update(this,link.body()); }
        @Override public boolean isAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean isPickable() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean isPushable() { return link!=null && link.pushable(); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().collision()!=null; }
        @Override public float getPickRadius() { return link==null ? 0 : link.body().radius(); }
        @Override public void tick() {}
        @Override public void push(Entity source) { if (link!=null) link.push(source); }
        @Override public void push(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean hurt(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void killed(net.minecraft.world.server.ServerWorld level,LivingEntity victim) { link.killed(victim); }
    }

    private static final class Body extends NativeBody implements ActorReference {
        private final ActorLink link;
        Body(World level,ActorLink link) {
            super(level);
            this.link=link;
        }
        @Override public net.minecraft.scoreboard.Team getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : getCommandSenderWorld().getScoreboard().getPlayerTeam(link.body().team());
        }
        @Override public boolean isVehicle() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.util.math.RayTraceResult hit) {
            return LegacyPickItems.entity(this,hit);
        }
        @Override public void nexusRemoved() { removed=true; }
        @Override public void nexusRefresh() { update(this,link.body()); }
        @Override public boolean isAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean isPickable() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean isPushable() { return link!=null && link.pushable(); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().collision()!=null; }
        @Override public float getPickRadius() { return link==null ? 0 : link.body().radius(); }
        @Override public void tick() {}
        @Override public void push(Entity source) { if (link!=null) link.push(source); }
        @Override public void push(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public boolean hurt(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        @Override public void killed(net.minecraft.world.server.ServerWorld level,LivingEntity victim) { link.killed(victim); }
    }
}
