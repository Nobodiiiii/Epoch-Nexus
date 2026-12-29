package com.nobodiiiii.nexus;

import com.mojang.authlib.GameProfile;
import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.EntityGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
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
            case EFFECT_END:
                return ModernPlatform.endEffects((LivingEntity)target,request.x()==1);
            case EFFECT_HURT:
            case HURT:
                ActorDamage hit=request.damage();
                Entity direct=(Entity)state.resolve(hit.direct());
                Entity cause=hit.direct()==hit.cause()?direct:(Entity)state.resolve(hit.cause());
                if (hit.direct()!=null && direct==null || hit.cause()!=null && cause==null) return null;
                DamageSource source=NativeDamage.restore(target,hit,direct,cause);
                if (source==null) return null;
                if (request.method()==ActorCall.Method.EFFECT_HURT)
                    return ModernPlatform.hurtEffects((LivingEntity)target,source,(float)request.x());
                return target.hurt(source,(float)request.x());
            case KNOCKBACK:
                if (!(target instanceof LivingEntity)) return null;
                ((LivingEntity)target).knockback(request.x(),request.y(),request.z());
                return true;
            case KILLED:
                Entity victim=(Entity)state.argument(request.source());
                if (!(victim instanceof LivingEntity)) return null;
                return NativeDamage.killed(target,(LivingEntity)victim);
            case SET_VELOCITY:
                target.setDeltaMovement(request.x(),request.y(),request.z());
                if (request.payload()!=null && (request.payload().flags()&ActorCall.VEL_SYNC_MARK)!=0)
                    target.hurtMarked=true;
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
                return ModernPlatform.ignite(target,(int)request.x(),(int)request.y());
            case EFFECT_TICK:
                if (target instanceof CompanionEffects companion) return companion.companionTickEffects((int)request.x());
                return false;
            case EFFECT_HAS:
                return ModernPlatform.hasNativeEffect((LivingEntity)target,request.payload().primary());
            case EFFECT_CLEAR:
            case EFFECT_CURE:
                if (!(target instanceof LivingEntity living) || request.payload()==null) return null;
                return ModernPlatform.cureEffects(living,request.payload());
            case EFFECT_SYNC:
                if (!(target instanceof LivingEntity living) || request.payload()==null) return null;
                Entity applier=(request.payload().flags()&ActorCall.EFFECT_SELF)!=0 ? target : null;
                if (request.source()!=null) {
                    applier=(Entity)state.resolve(new ActorDamage.Subject(request.source(),request.ownerSource()));
                    if (applier==null) {
                        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_STALE.hit();
                        return false;
                    }
                }
                return ModernPlatform.syncEffect(living,request.payload(),applier);
            case ATTRIBUTE_MOD:
                if (!(target instanceof LivingEntity living) || request.payload()==null) return null;
                return ModernPlatform.syncAttribute(living,request.x(),request.payload());
            default: throw new IllegalStateException("Invalid entity method");
        }
    }

    private static boolean active(Object actor) {
        return !(actor instanceof net.minecraft.server.level.ServerPlayer) || NativeBodies.epoch((Entity)actor)>=0;
    }

    static boolean projectile(Entity e) { return e instanceof Projectile; }

    static ActorReference create(Level level,ActorLink link) {
        if (!ActorLink.Guarded.class.isAssignableFrom(Entity.class)) return null;
        var state=link.body();
        if (state.has(PLAYER)) return new ModernPlatform.Avatar(level,link);
        if (state.has(LIVING)) return new ModernPlatform.Living(level,link);
        if (state.has(ARROW)) return new ArrowView(level,link);
        return new Body(level,link);
    }

    static ActorReference motionArgument(Level level,ActorLink link) {
        if (!link.body().has(PLAYER)) return create(level,link);
        if (!ActorLink.Guarded.class.isAssignableFrom(Entity.class)) return null;
        return new Avatar(level,link) {
            @Override public boolean isLocalPlayer() { return true; }
        };
    }

    // Carry the shape query contract through Level.getEntities. Area searches
    // for other purposes must never include an overhanging hard box alone.
    private record CollisionTest(Predicate<? super Entity> original) implements Predicate<Object> {
        @Override public boolean test(Object value) { return active(value) && original.test((Entity)value); }
    }

    /** Preserve the caller's inflated sweep and canCollideWith predicate on both logical sides. */
    @SuppressWarnings("unchecked")
    public static List<Entity> collisionCandidates(EntityGetter view,Entity mover,AABB area,Predicate<? super Entity> test) {
        if (!Features.ENTITY_QUERY || !(view instanceof Level level)) return view.getEntities(mover,area,test);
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
        if (mover!=net.minecraft.client.Minecraft.getInstance().player) return local;
        var box=ModernTerrain.session(level);
        if (box==null || box.archived()) return local;
        var projection=ZoneWorld.movementActors(box.level(),box.manifest().layoutRevision());
        return projection==null ? local : projection.merge(local,level,area.minX,area.minY,area.minZ,
            area.maxX,area.maxY,area.maxZ,link -> create(level,link),Entity.class,test);
    }

    /** Only the native shape builder consumes the hard box. Picking and proximity still use the body. */
    public static AABB collisionBox(Entity candidate) {
        if (candidate instanceof ActorReference ref) {
            var body=ref.nexusLink().body();
            var box=body.collision();
            if (box!=null && !box.equals(body.bounds()))
                return new AABB(box.x0(),box.y0(),box.z0(),box.x1(),box.y1(),box.z1());
        }
        return candidate.getBoundingBox();
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    public static List merge(List nativeList,Object level,Object filter,Object bounds,Object test) {
        return merge(nativeList,level,filter,bounds,test,Integer.MAX_VALUE,false);
    }

    /** A predicate can have effects before the caller ever inspects the result list. */
    public static Predicate<Object> eligible(Object level,Predicate<Object> predicate) {
        if (predicate instanceof CollisionTest || ZoneWorld.searching(level)==null) return predicate;
        return value -> active(value) && (predicate==null || predicate.test(value));
    }

    @SuppressWarnings("rawtypes")
    public static void append(List nativeList,Object level,Object filter,Object bounds,Object test,int max) {
        if (nativeList.size()<max) merge(nativeList,level,filter,bounds,test,max,true);
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    private static List merge(List nativeList,Object level,Object filter,Object bounds,Object test,int max,boolean append) {
        ZoneWorld site=ZoneWorld.querying(level);
        if (site==null || nativeList==null) return nativeList;
        // The backing type of a generic reference supplies native data defaults only.
        // A registry-specific predicate may cast to a subclass the reference cannot represent.
        if (filter instanceof EntityType && filter!=EntityType.PLAYER) return nativeList;
        var area=(AABB)bounds;
        return ActorQueries.merge(nativeList,site,filter,false,area.minX,area.minY,area.minZ,
                area.maxX,area.maxY,area.maxZ,NativeActors::active,value -> {
            if (filter instanceof EntityTypeTest kind) {
                if (!kind.getBaseClass().isInstance(value)) return null;
                value=kind.tryCast(value);
                if (value==null) return null;
            }
            return test==null || ((Predicate)test).test(value) ? value : null;
        },max,append,test instanceof CollisionTest);
    }

    @SuppressWarnings("rawtypes")
    public static List players(List nativeList,Object level) {
        ZoneWorld site=ZoneWorld.querying(level);
        if (site==null) site=ZonePlayerIndex.playerQuery(level);
        // A withdrawn publication must not make the physical observer eligible
        // for a caller's predicate while the new player incarnation is pending.
        if (site==null) {
            if (Features.ENTITY_QUERY && level instanceof net.minecraft.server.level.ServerLevel server
                    && server.getServer().isSameThread() && nativeList.size()==1
                    && nativeList.get(0) instanceof net.minecraft.server.level.ServerPlayer player
                    && !ZoneObserverSession.spatialOwner(player)) return List.of();
            return nativeList;
        }
        return ActorQueries.merge(nativeList,site,null,true,-30001024,-30001024,-30001024,
            30001024,30001024,30001024,NativeActors::active,player -> true);
    }

    static final class EffectView extends MobEffectInstance implements ActorLink.EffectView {
        private static final EffectFields FIELDS=new EffectFields(MobEffectInstance.class,
            "f_19503_","f_19504_","f_19506_","f_19508_","f_19509_");
        @Override public void refreshEffect(ActorCall.Payload p) { FIELDS.apply(this,p); }
        private final ActorLink.Effect handle;
        EffectView(ActorLink.Effect handle,ActorCall.Payload p) {
            super(ModernPlatform.registeredEffect(p.primary()),p.a(),p.b(),
                (p.flags()&2)!=0,(p.flags()&4)!=0,(p.flags()&8)!=0);
            this.handle=handle;
        }
        @Override public int getDuration() { return handle==null ? super.getDuration() : handle.value().a(); }
        @Override public int getAmplifier() { return handle==null ? super.getAmplifier() : handle.value().b(); }
        @Override public boolean isAmbient() { return handle==null ? super.isAmbient() : (handle.value().flags()&2)!=0; }
        @Override public boolean isVisible() { return handle==null ? super.isVisible() : (handle.value().flags()&4)!=0; }
        @Override public boolean showIcon() { return handle==null ? super.showIcon() : (handle.value().flags()&8)!=0; }
        // The native virtual method exists from 1.19.4 onward.
        public boolean isInfiniteDuration() { return getDuration()==-1; }
        @Override public boolean update(MobEffectInstance next) {
            return handle.update(ModernPlatform.effectId(next.getEffect()),next.getDuration(),next.getAmplifier(),
                next.isAmbient(),next.isVisible(),next.showIcon());
        }
    }

    private interface CompanionEffects extends ActorReference {
        default boolean nexusAdopt(Object frozen) {
            var from=(LivingEntity)frozen;
            var target=(LivingEntity)this;
            for (var effect:List.copyOf(from.getActiveEffects())) {
                var reply=nexusLink().probeEffect(ModernPlatform.effectId(effect.getEffect()));
                if (!reply.executed()) return false;
                if (!reply.missingEffect()) continue;
                if (!from.getActiveEffectsMap().remove(effect.getEffect(),effect)) return false;
                ModernPlatform.detachModifier(from,effect);
                target.getActiveEffectsMap().put(effect.getEffect(),effect);
                ModernPlatform.effectAdded(nexusLink(),target,effect);
                nexusLink().checkpoint(false);
            }
            return true;
        }
        default boolean nexusHasState() {
            var entity=(LivingEntity)this;
            return !entity.getActiveEffectsMap().isEmpty() || !entity.getPersistentData().isEmpty()
                || ModernPlatform.hasAttachments(entity);
        }
        default boolean nexusRestore(String key) {
            var entity=(LivingEntity)this;
            return CompanionState.of(entity).restore(key,entity);
        }
        default void nexusStore(String key,boolean present,boolean closing) {
            var entity=(LivingEntity)this;
            CompanionState.of(entity).track(key,entity,present,closing);
        }
        default ActorCall.Reply route(MobEffectInstance effect,Entity source) {
            return nexusLink().syncEffect(ModernPlatform.effectId(effect.getEffect()),effect.getDuration(),
                effect.getAmplifier(),effect.isAmbient(),effect.isVisible(),effect.showIcon(),true,source);
        }
        default void restoreModifiers() {
            if (nexusLink().takeRestored()) {
                var entity=(LivingEntity)this;
                for (var effect:entity.getActiveEffects()) ModernPlatform.effectAdded(nexusLink(),entity,effect);
            }
        }
        boolean companionTickEffects(int ownerTickCount);
    }

    private static void markRemoved(Entity entity) {
        if (!entity.isRemoved()) entity.setRemoved(Entity.RemovalReason.DISCARDED);
    }

    private static void update(Entity entity,ActorBody state) {
        entity.setUUID(state.key().uuid());
        entity.setPos(state.x(),state.y(),state.z());
        entity.setYRot(state.yaw());
        entity.setXRot(state.pitch());
        var b=state.bounds();
        entity.setBoundingBox(new AABB(b.x0(),b.y0(),b.z0(),b.x1(),b.y1(),b.z1()));
        entity.setDeltaMovement(state.dx(),state.dy(),state.dz());
        entity.setRemainingFireTicks(state.fireTicks());
        entity.noPhysics=state.has(GHOST);
        entity.blocksBuilding=state.has(BLOCKS_BUILDING);
        entity.setOnGround(state.has(GROUND));
        entity.setShiftKeyDown(state.has(CROUCH));
        entity.setSprinting(state.has(SPRINT));
        entity.setInvulnerable(state.has(INVULNERABLE));
        entity.invulnerableTime=state.invulnerableTime();
        entity.setInvisible(state.has(INVISIBLE));
        if (entity instanceof LivingEntity living) {
            var max=living.getAttribute(Attributes.MAX_HEALTH);
            if (max!=null && state.maximum()>0 && max.getBaseValue()!=state.maximum()) max.setBaseValue(state.maximum());
            living.hurtTime=state.hurtTime();
            living.setHealth(state.health());
        }
    }

    // All four references implement both mapped signatures. The 1.18 killed method is void.
    // On newer engines killedEntity decides whether the native death loot pass runs.
    static class Avatar extends Player implements ActorReference, CompanionEffects {
        private final ActorLink link;
        private boolean refreshing;
        Avatar(Level level,ActorLink link) {
            super(level,BlockPos.ZERO,0,new GameProfile(link.body().key().uuid(),link.body().name()));
            this.link=link;
        }
        @Override public boolean isCreative() { return link!=null && link.body().has(CREATIVE); }
        @Override public boolean isSpectator() { return link!=null && link.body().has(SPECTATOR); }
        @Override public void knockback(double amount,double x,double z) { if (link!=null) link.knockback(null,amount,x,z); }
        @Override public net.minecraft.world.scores.PlayerTeam getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : getCommandSenderWorld().getScoreboard().getPlayerTeam(link.body().team());
        }
        @Override public boolean isVehicle() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.world.phys.HitResult hit) {
            return ModernPick.entity(this,hit);
        }
        @Override public void nexusMenu(Object menu) {
            containerMenu=menu==null ? inventoryMenu : (net.minecraft.world.inventory.AbstractContainerMenu)menu;
        }
        @Override public void nexusRemoved() { nexusMenu(null); markRemoved(this); }
        @Override public void nexusRefresh() {
            refreshing=true;
            try {
                var body=link.body();
                var abilities=getAbilities();
                abilities.invulnerable=body.has(PLAYER_INVULNERABLE);
                abilities.instabuild=body.has(INSTANT_BUILD);
                update(this,body);
            } finally { refreshing=false; }
        }
        final boolean canReadEffects() { return !refreshing && link!=null && link.activeReference(); }
        @Override public boolean companionTickEffects(int ownerTickCount) {
            this.tickCount=ownerTickCount;
            restoreModifiers();
            if (!getActiveEffectsMap().isEmpty()) super.tickEffects();
            return nexusHasState();
        }
        @Override public boolean addEffect(MobEffectInstance effect,Entity source) {
            if (link==null) return super.addEffect(effect,source);
            var reply=route(effect,source);
            if (!reply.missingEffect()) return reply.result();
            boolean added=super.addEffect(effect,source);
            link.checkpoint(false);
            return added;
        }
        @Override protected void onEffectUpdated(MobEffectInstance effect,boolean reapply,Entity source) {
            super.onEffectUpdated(effect,reapply,source);
            if (!refreshing && reapply) ModernPlatform.effectAdded(link,this,effect);
        }
        @Override protected void onEffectAdded(net.minecraft.world.effect.MobEffectInstance effect,Entity source) {
            super.onEffectAdded(effect,source);
            if (!refreshing) ModernPlatform.effectAdded(link,this,effect);
        }
        @Override protected void onEffectRemoved(net.minecraft.world.effect.MobEffectInstance effect) {
            super.onEffectRemoved(effect);
            if (!refreshing) ModernPlatform.effectRemoved(link,this,effect);
        }
        @Override public boolean isAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean isPickable() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean isPushable() { return link!=null && link.pushable(); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().collision()!=null; }
        @Override public float getPickRadius() { return link==null ? 0 : link.body().radius(); }
        @Override public void tick() {}
        @Override public void push(Entity source) { if (link!=null) link.push(source); }
        @Override public void push(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public void setDeltaMovement(net.minecraft.world.phys.Vec3 v) {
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
        @Override public void heal(float amount) { if (!refreshing && link!=null) link.heal(amount); }
        @Override public void setRemainingFireTicks(int ticks) {
            if (!refreshing && link!=null) link.ignite(ticks,ActorCall.IGNITE_REMAINING);
            else super.setRemainingFireTicks(ticks);
        }
        @Override public boolean hurt(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        public void killed(net.minecraft.server.level.ServerLevel level,LivingEntity victim) { link.killed(victim); }
        public boolean killedEntity(net.minecraft.server.level.ServerLevel level,LivingEntity victim) { return link.killed(victim); }
    }

    static class Living extends LivingEntity implements ActorReference, CompanionEffects {
        private final ActorLink link;
        private boolean refreshing;
        Living(Level level,ActorLink link) {
            super(EntityType.ARMOR_STAND,level);
            this.link=link;
        }
        @Override public boolean isSpectator() { return link!=null && link.body().has(SPECTATOR); }
        @Override public Iterable<ItemStack> getArmorSlots() { return Collections.nCopies(4,ItemStack.EMPTY); }
        @Override public ItemStack getItemBySlot(EquipmentSlot slot) { return ItemStack.EMPTY; }
        @Override public void setItemSlot(EquipmentSlot slot,ItemStack item) {}
        @Override public HumanoidArm getMainArm() { return HumanoidArm.RIGHT; }
        @Override public void knockback(double amount,double x,double z) { if (link!=null) link.knockback(null,amount,x,z); }
        @Override public net.minecraft.world.scores.PlayerTeam getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : getCommandSenderWorld().getScoreboard().getPlayerTeam(link.body().team());
        }
        @Override public boolean isVehicle() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.world.phys.HitResult hit) {
            return ModernPick.entity(this,hit);
        }
        @Override public void nexusRemoved() { markRemoved(this); }
        @Override public void nexusRefresh() {
            refreshing=true;
            try { update(this,link.body()); }
            finally { refreshing=false; }
        }
        final boolean canReadEffects() { return !refreshing && link!=null && link.activeReference(); }
        @Override public boolean companionTickEffects(int ownerTickCount) {
            this.tickCount=ownerTickCount;
            restoreModifiers();
            if (!getActiveEffectsMap().isEmpty()) super.tickEffects();
            return nexusHasState();
        }
        @Override public boolean addEffect(MobEffectInstance effect,Entity source) {
            if (link==null) return super.addEffect(effect,source);
            var reply=route(effect,source);
            if (!reply.missingEffect()) return reply.result();
            boolean added=super.addEffect(effect,source);
            link.checkpoint(false);
            return added;
        }
        @Override protected void onEffectUpdated(MobEffectInstance effect,boolean reapply,Entity source) {
            super.onEffectUpdated(effect,reapply,source);
            if (!refreshing && reapply) ModernPlatform.effectAdded(link,this,effect);
        }
        @Override protected void onEffectAdded(net.minecraft.world.effect.MobEffectInstance effect,Entity source) {
            super.onEffectAdded(effect,source);
            if (!refreshing) ModernPlatform.effectAdded(link,this,effect);
        }
        @Override protected void onEffectRemoved(net.minecraft.world.effect.MobEffectInstance effect) {
            super.onEffectRemoved(effect);
            if (!refreshing) ModernPlatform.effectRemoved(link,this,effect);
        }
        @Override public boolean isAlive() { return link!=null && link.valid() && !link.body().has(DEAD); }
        @Override public boolean isPickable() { return link!=null && link.valid() && link.body().has(PICK); }
        @Override public boolean isPushable() { return link!=null && link.pushable(); }
        @Override public boolean canBeCollidedWith() { return link!=null && link.valid() && link.body().collision()!=null; }
        @Override public float getPickRadius() { return link==null ? 0 : link.body().radius(); }
        @Override public void tick() {}
        @Override public void push(Entity source) { if (link!=null) link.push(source); }
        @Override public void push(double x,double y,double z) { if (link!=null) link.velocity(x,y,z); }
        @Override public void setDeltaMovement(net.minecraft.world.phys.Vec3 v) {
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
        @Override public void heal(float amount) { if (!refreshing && link!=null) link.heal(amount); }
        @Override public void setRemainingFireTicks(int ticks) {
            if (!refreshing && link!=null) link.ignite(ticks,ActorCall.IGNITE_REMAINING);
            else super.setRemainingFireTicks(ticks);
        }
        @Override public boolean hurt(DamageSource source,float amount) {
            return link!=null && NativeDamage.forward(link,source,amount);
        }
        public void killed(net.minecraft.server.level.ServerLevel level,LivingEntity victim) { link.killed(victim); }
        public boolean killedEntity(net.minecraft.server.level.ServerLevel level,LivingEntity victim) { return link.killed(victim); }
    }

    private static final class ArrowView extends net.minecraft.world.entity.projectile.Arrow implements ActorReference {
        private final ActorLink link;
        private boolean refreshing;
        ArrowView(Level level,ActorLink link) {
            super(EntityType.ARROW,level);
            this.link=link;
        }
        @Override public boolean isSpectator() { return link!=null && link.body().has(SPECTATOR); }
        @Override public byte getPierceLevel() { return link==null ? 0 : (byte)link.body().pierce(); }
        @Override public net.minecraft.world.scores.PlayerTeam getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : getCommandSenderWorld().getScoreboard().getPlayerTeam(link.body().team());
        }
        @Override public boolean isVehicle() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.world.phys.HitResult hit) {
            return ModernPick.entity(this,hit);
        }
        @Override public void nexusRemoved() { markRemoved(this); }
        @Override public void nexusRefresh() {
            refreshing=true;
            try { update(this,link.body()); } finally { refreshing=false; }
        }
        @Override public void setDeltaMovement(net.minecraft.world.phys.Vec3 v) {
            if (refreshing || link==null) super.setDeltaMovement(v);
            else link.setVelocity(v.x,v.y,v.z,false);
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
        public void killed(net.minecraft.server.level.ServerLevel level,LivingEntity victim) { link.killed(victim); }
        public boolean killedEntity(net.minecraft.server.level.ServerLevel level,LivingEntity victim) { return link.killed(victim); }
    }

    private static final class Body extends NativeBody implements ActorReference {
        private final ActorLink link;
        private boolean refreshing;
        Body(Level level,ActorLink link) {
            super(level);
            this.link=link;
        }
        @Override public boolean isSpectator() { return link!=null && link.body().has(SPECTATOR); }
        @Override public net.minecraft.world.scores.PlayerTeam getTeam() {
            return link==null || link.body().team().isEmpty() ? null
                : getCommandSenderWorld().getScoreboard().getPlayerTeam(link.body().team());
        }
        @Override public boolean isVehicle() { return link!=null && link.body().has(MOUNT); }
        @Override public boolean isInWater() { return link!=null && link.body().has(WATER); }
        @Override public ActorLink nexusLink() { return link; }
        @Override public ItemStack getPickedResult(net.minecraft.world.phys.HitResult hit) {
            return ModernPick.entity(this,hit);
        }
        @Override public void nexusRemoved() { markRemoved(this); }
        @Override public void nexusRefresh() {
            refreshing=true;
            try { update(this,link.body()); } finally { refreshing=false; }
        }
        @Override public void setDeltaMovement(net.minecraft.world.phys.Vec3 v) {
            if (refreshing || link==null) super.setDeltaMovement(v);
            else link.setVelocity(v.x,v.y,v.z,false);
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
        public void killed(net.minecraft.server.level.ServerLevel level,LivingEntity victim) { link.killed(victim); }
        public boolean killedEntity(net.minecraft.server.level.ServerLevel level,LivingEntity victim) { return link.killed(victim); }
    }
}
