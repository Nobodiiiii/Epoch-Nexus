package com.nobodiiiii.nexus;

import java.nio.file.Path;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.minecraft.nbt.*;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.protocol.common.*;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.server.ServerLifecycleHooks;

/** Native bindings shared by the modern game adapters on this loader. */
public final class ModernPlatform {
    private ModernPlatform() {}
    public static BlockState current(net.neoforged.neoforge.common.util.BlockSnapshot change) { return change.getCurrentState(); }
    public static BlockState previous(net.neoforged.neoforge.common.util.BlockSnapshot change) { return change.getState(); }
    public static void restore(net.neoforged.neoforge.common.util.BlockSnapshot change) { change.restore(net.minecraft.world.level.block.Block.UPDATE_NONE); }
    static void spawn(com.nobodiiiii.nexus.bridge.WorldProfile data, net.minecraft.world.level.storage.WorldData info) {
        data.set("allowCommands",info.isAllowCommands());
        data.set("SpawnX",info.overworldData().getSpawnPos().getX());
        data.set("SpawnY",info.overworldData().getSpawnPos().getY());
        data.set("SpawnZ",info.overworldData().getSpawnPos().getZ());
    }
    static net.minecraft.resources.ResourceLocation itemId(ItemStack item) {
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item.getItem());
    }
    static Path game() { return FMLPaths.GAMEDIR.get(); }
    static Path archive() { return ModList.get().getModFileById(ModIdentity.ID).getFile().getFilePath(); }
    static MinecraftServer server() { return ServerLifecycleHooks.getCurrentServer(); }
    static boolean client() { return net.neoforged.fml.loading.FMLEnvironment.dist == net.neoforged.api.distmarker.Dist.CLIENT; }
    static boolean rendered(Minecraft mc) { return mc.levelRenderer.hasRenderedAllSections(); }
    static boolean compiled(net.minecraft.client.renderer.LevelRenderer renderer, BlockPos at) { return renderer.isSectionCompiled(at); }
    static boolean loading(Minecraft mc) { return mc.screen instanceof net.minecraft.client.gui.screens.GenericMessageScreen; }
    static void disconnect(Minecraft mc) { mc.disconnect(); }
    static float tickTime(MinecraftServer server) { return server.getCurrentSmoothedTickTime(); }
    static Connection connection(ServerPlayer player) { return player.connection.getConnection(); }
    private static final class Reach {
        static final ZoneUseMethod UPDATE=new ZoneUseMethod(ServerPlayer.class,"updatePlayerAttributes","updatePlayerAttributes");
    }

    // The observer skips the tail of ServerPlayer.tick. Run just its native creative modifiers.
    static void refreshReach(ServerPlayer player) {
        Reach.UPDATE.invoke(player);
        var block=player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE);
        var entity=player.getAttribute(Attributes.ENTITY_INTERACTION_RANGE);
        var attributes=new java.util.ArrayList<AttributeInstance>(2);
        if (block!=null) attributes.add(block);
        if (entity!=null) attributes.add(entity);
        // Leave the native dirty set intact for the normal tracker broadcast.
        if (!attributes.isEmpty()) player.connection.send(new ClientboundUpdateAttributesPacket(player.getId(),attributes));
    }

    static java.util.function.Predicate<Player> prepareReach(ServerPlayer player) {
        var block=expected(player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE));
        var entity=expected(player.getAttribute(Attributes.ENTITY_INTERACTION_RANGE));
        // A server tick can suspend flushing. Include the mode, attributes and slots in the input barrier.
        connection(player).flushChannel();
        return local -> block.test(local.getAttribute(Attributes.BLOCK_INTERACTION_RANGE))
            && entity.test(local.getAttribute(Attributes.ENTITY_INTERACTION_RANGE));
    }
    private static java.util.function.Predicate<AttributeInstance> expected(AttributeInstance server) {
        if (server==null) return client -> client==null;
        double base=server.getBaseValue();
        var modifiers=server.getModifiers(); // native immutable snapshot, no server object retained
        return client -> client!=null && client.getBaseValue()==base && modifiers.equals(client.getModifiers());
    }
    static void bindMenuReceiver(Connection connection) { if (Features.MENU) LocalMenuFrames.receive(connection); }
    static void bindMenuSender(Connection connection) { if (Features.MENU) LocalMenuFrames.send(connection); }
    static int menu(ServerboundContainerButtonClickPacket packet) { return packet.containerId(); }
    static boolean custom(Packet<?> packet) { return packet instanceof ServerboundCustomPayloadPacket; }
    static boolean commandFences() {
        return ZoneServerWake.commandFence(ServerboundChatCommandPacket.class)
            && ZoneServerWake.commandFence(ServerboundChatCommandSignedPacket.class);
    }
    static void discard(Packet<?> packet) {
        // NeoForge payloads have already been decoded and own no retained packet buffer.
    }
    static boolean exempt(Packet<?> packet) {
        // The observer still receives native terrain and light. Dropping its
        // first acknowledgement stalls PlayerChunkSender at one batch.
        return packet instanceof ServerboundKeepAlivePacket || packet instanceof ServerboundPongPacket
            || packet instanceof ServerboundChunkBatchReceivedPacket
            || packet instanceof ServerboundClientInformationPacket
            || packet instanceof ServerboundCustomPayloadPacket custom && HandoffFence.ordered(custom.payload());
    }
    static InteractionResult interact(ServerPlayer player, Entity target, Vec3 offset, InteractionHand hand) {
        return net.neoforged.neoforge.common.CommonHooks.onInteractEntityAt(player, target, offset, hand);
    }
    public static void prepareSpawn(net.minecraft.server.level.ServerLevel level, BlockPos pos, float angle) {
        if (!com.nobodiiiii.nexus.bridge.WorldAccess.zoneOpening()) level.setDefaultSpawnPos(pos, angle);
    }
    public static boolean spawnReady(int generated, int expected, MinecraftServer server) {
        return com.nobodiiiii.nexus.bridge.WorldAccess.zoneProjection() == null
            ? generated >= expected : StreamingWorld.spawnReady(generated, expected, server);
    }
    public static boolean walkable(BlockState state, PathComputationType type, BlockGetter access, BlockPos pos) {
        int projected = ModernTerrain.path(access, pos, type);
        return projected < 0 ? state.isPathfindable(type) : projected != 0;
    }
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    public @interface CapabilityFence {}

    public static boolean nativeCapability(net.minecraft.world.level.Level level, BlockPos pos) {
        if (!(level instanceof net.minecraft.server.level.ServerLevel server)) return true;
        return ModernTerrain.nativeCallback(level, pos) && ZoneTicketManager.nativeStorage(server, pos);
    }

    public static Object remoteCapability(Object capability, net.minecraft.world.level.Level level, BlockPos pos, Object context) {
        if (context != null && !(context instanceof net.minecraft.core.Direction)) return null;
        if (!(level instanceof ServerLevel server) || !server.getServer().isSameThread()) return null;
        Kind kind;
        if (capability == Capabilities.ItemHandler.BLOCK) kind = Kind.ITEM;
        else if (capability == Capabilities.FluidHandler.BLOCK) kind = Kind.FLUID;
        else if (capability == Capabilities.EnergyStorage.BLOCK) kind = Kind.ENERGY;
        else return null;
        var box=ModernTerrain.portHost(server);
        if (box==null || box.owns(pos) || server.isOutsideBuildHeight(pos)) return null;
        var face=(net.minecraft.core.Direction)context;
        int side=face==null ? -1 : face.get3DDataValue();
        long at=pos.asLong();
        if (box.ports().hasBalance(pos)) {
            var held=box.proxyAt(at);
            return held==null ? null : held.capability(capability,face);
        }
        if (!Features.port(kind)) return null;
        int mask=1 << (3*(side+1)+kind.ordinal());
        var reply=ZoneWorld.lookup(server,at,0,kind,side,false);
        if (reply==null) {
            if (server.isLoaded(pos)) box.ports().defer(at);
            Count.PORT_WAIT_WINDOW.hit(at,null,mask,null);
            return null;
        }
        var tile=reply.result().value()==0 ? null : box.ports().lookup(at,reply.provider(),mask);
        Object result=tile==null ? null : tile.capability(capability,face);
        if (result==null && server.isLoaded(pos)) box.ports().absent(at);
        (result==null ? Count.PORT_ABSENT : Count.PORT_EXPOSED).hit(at,null,mask,null);
        return result;
    }
    static void invalidate(net.minecraft.server.level.ServerLevel world, long pos) {
        world.invalidateCapabilities(BlockPos.of(pos));
        Count.PORT_INVALIDATED.hit(pos,null);
    }
    static com.nobodiiiii.nexus.box.PortGenerations devices(net.minecraft.server.level.ServerLevel world) {
        return new com.nobodiiiii.nexus.box.PortGenerations(position -> {
            var pos=BlockPos.of(position);
            var lifetime=new CapabilityLifetime(() -> ZoneWorld.capabilityInvalidated(world,position));
            world.registerCapabilityListener(pos,lifetime);
            return lifetime;
        });
    }

    /** NeoForge providers can create a new wrapper per query. A single native
     * invalidation retires every face, even when the block and mask stay unchanged. */
    private static final class CapabilityLifetime implements java.util.function.BooleanSupplier,
            net.neoforged.neoforge.capabilities.ICapabilityInvalidationListener {
        private final Runnable changed;
        private volatile boolean valid=true;
        CapabilityLifetime(Runnable changed) { this.changed=changed; }
        @Override public boolean getAsBoolean() { return valid; }
        @Override public boolean onInvalidate() {
            valid=false;
            changed.run();
            return false;
        }
    }
    static void checkCapabilities() {
        if (!ZoneTicketManager.hasFence(net.neoforged.neoforge.capabilities.BlockCapability.class, CapabilityFence.class))
            throw new IllegalStateException("Missing NeoForge block capability fence");
    }
    static Vec3 center(Explosion explosion) { return explosion.center(); }
    static boolean pathfindable(BlockState state, BlockGetter getter, BlockPos pos) {
        return state.isPathfindable(PathComputationType.LAND);
    }
    public static HolderLookup.Provider registries() {
        var server = server();
        if (server != null) return server.registryAccess();
        var client = Minecraft.getInstance();
        if (client != null && client.level != null) return client.level.registryAccess();
        return net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
    }
    static HolderLookup.Provider lookup(BlockEntity tile) {
        return tile.hasLevel() ? tile.getLevel().registryAccess() : registries();
    }
    public static CompoundTag save(ItemStack item) { return (CompoundTag) item.save(registries()); }
    public static ItemStack parse(CompoundTag tag) { return ItemStack.parse(registries(), tag).orElse(ItemStack.EMPTY); }
    static void loadEnder(ServerPlayer player,ListTag items) {
        player.getEnderChestInventory().fromTag(items,player.registryAccess());
    }
    static int stackLimit(net.minecraft.world.Container storage,ItemStack stack) { return storage.getMaxStackSize(stack); }
    static int count(CompoundTag stack) {
        if (!stack.contains("Count")) return stack.contains("count", Tag.TAG_INT) ? stack.getInt("count") : -1;
        return stack.contains("Count", Tag.TAG_BYTE) ? stack.getByte("Count") : -1;
    }
    public static boolean hasData(ItemStack stack) { return !stack.getComponentsPatch().isEmpty(); }
    public static CompoundTag data(ItemStack stack) {
        var custom = stack.get(DataComponents.CUSTOM_DATA);
        return custom == null ? null : custom.copyTag();
    }
    public static CompoundTag full(BlockEntity tile) { return tile.saveWithFullMetadata(lookup(tile)); }
    public static CompoundTag withId(BlockEntity tile) { return tile.saveWithId(lookup(tile)); }
    public static void load(BlockEntity tile, CompoundTag data) { tile.loadWithComponents(data, lookup(tile)); }
    public static CompoundTag compressed(java.io.InputStream in) throws java.io.IOException {
        return NbtIo.readCompressed(in, NbtAccounter.create(64L << 20));
    }
    private static final class NativePose {
        static final java.lang.reflect.Method POSITION = net.neoforged.fml.util.ObfuscationReflectionHelper.findMethod(
            net.minecraft.client.Camera.class, "setPosition", double.class, double.class, double.class);
        static final java.lang.reflect.Method ROTATION = net.neoforged.fml.util.ObfuscationReflectionHelper.findMethod(
            net.minecraft.client.Camera.class, "setRotation", float.class, float.class, float.class);
    }

    static void applyCamera(net.minecraft.client.Camera camera, com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket shared) {
        try {
            NativePose.POSITION.invoke(camera, shared.position.x, shared.position.y, shared.position.z);
            // Update the native quaternion and basis vectors used by particles and billboards.
            NativePose.ROTATION.invoke(camera, shared.yaw, shared.pitch, -shared.roll);
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException("时区无法应用原生相机位姿", failure); }
    }

    static java.lang.reflect.Field mappedField(Class<?> owner, String srg) {
        throw new IllegalStateException("Missing native field on " + owner.getName() + " (" + srg + ")");
    }
    static java.util.Map<String, String> mods() {
        java.util.Map<String, String> versions = new java.util.TreeMap<>();
        for (var mod : ModList.get().getMods()) versions.put(mod.getModId(), mod.getVersion().toString());
        return versions;
    }
    public static final net.minecraft.core.Registry<net.minecraft.world.level.block.Block> BLOCKS = ForgeWorldAdapter.BLOCKS;
    static void primeHeights(net.minecraft.world.level.chunk.LevelChunk chunk) {
        net.minecraft.world.level.levelgen.Heightmap.primeHeightmaps(chunk, net.minecraft.world.level.chunk.status.ChunkStatus.FULL.heightmapsAfter());
    }
    static final String MOUSE_TIME = "lastHandleMovementTime";
    static final String SCROLL_Y = "accumulatedScrollY";
    static final boolean HORIZONTAL_SCROLL = true;
    static final String DEADLINE_SUFFIX = "Nanos";
    static long tickClock() { return net.minecraft.Util.getNanos(); }
    static void scroll(net.minecraft.client.gui.screens.Screen screen, double x, double y, double dy) {
        screen.mouseScrolled(x, y, 0, dy);
    }
    static void render(net.minecraft.client.renderer.GameRenderer renderer, float partial, long time, boolean level) {
        renderer.render(Minecraft.getInstance().getTimer(), level);
    }
    static void resetMesh() { com.mojang.blaze3d.vertex.Tesselator.getInstance().clear(); }
    static boolean power(net.minecraft.world.entity.projectile.AbstractHurtingProjectile fireball, ListTag power) {
        // 1.21 stores a scalar acceleration. Never reinterpret a three-axis legacy force.
        return false;
    }
    static net.minecraft.world.entity.ai.attributes.AttributeModifier babySpeed(net.minecraft.world.entity.ai.attributes.AttributeInstance speed) {
        return speed.getModifier(net.minecraft.resources.ResourceLocation.withDefaultNamespace("baby"));
    }

    private static final class Companions extends CompanionState {
        Companions(CompoundTag data) { super(data); }
        @Override public CompoundTag save(CompoundTag out,HolderLookup.Provider registries) { return snapshot(out); }
    }
    static CompanionState companions(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(new net.minecraft.world.level.saveddata.SavedData.Factory<>(
            () -> new Companions(new CompoundTag()),(tag,provider) -> new Companions(tag)),CompanionState.NAME);
    }
    static void detachModifier(LivingEntity entity,MobEffectInstance effect) {
        effect.getEffect().value().removeAttributeModifiers(entity.getAttributes());
    }
    static void attachModifier(LivingEntity entity,MobEffectInstance effect) {
        effect.getEffect().value().addAttributeModifiers(entity.getAttributes(),effect.getAmplifier());
    }
    static Tag saveEffect(MobEffectInstance effect) { return effect.save(); }
    private interface WithAttachments {
        void loadAttachments(CompoundTag tag);
        void endCompanionEffects(Entity.RemovalReason reason);
    }
    static Boolean endEffects(LivingEntity entity,boolean killed) {
        if (!(entity instanceof WithAttachments companion)) return null;
        companion.endCompanionEffects(killed ? Entity.RemovalReason.KILLED : Entity.RemovalReason.DISCARDED);
        return true;
    }
    static Boolean hurtEffects(LivingEntity entity,net.minecraft.world.damagesource.DamageSource source,float amount) {
        for (var effect:entity.getActiveEffects()) effect.onMobHurt(entity,source,amount);
        return true;
    }
    static boolean hasAttachments(LivingEntity target) { return target.hasAttachments(); }
    static CompoundTag playerAttachments(ServerPlayer player,CompoundTag extension,CompoundTag saved) {
        if (!saved.contains("attachments")) return extension;
        CompoundTag result=extension==null ? new CompoundTag() : extension.copy();
        if (extension==null) {
            var original=player.saveWithoutId(new CompoundTag());
            for (var key:original.getAllKeys()) if (com.nobodiiiii.nexus.bridge.PlayerCompatibility.extension(key))
                result.put(key,original.get(key).copy());
        }
        String key=Entity.ATTACHMENTS_NBT_KEY;
        result.put(key,result.getCompound(key).merge(saved.getCompound("attachments")));
        return result;
    }
    static void saveAttachments(LivingEntity target,CompoundTag tag) {
        var attachments=target.serializeAttachments(target.registryAccess());
        if (attachments!=null && !attachments.isEmpty()) tag.put("attachments",attachments);
    }
    static void restoreAttachments(LivingEntity target,CompoundTag tag) {
        if (tag.contains("attachments")) ((WithAttachments)target).loadAttachments(tag.getCompound("attachments"));
    }
    static String effectId(net.minecraft.core.Holder<MobEffect> effect) {
        var id=effect.unwrapKey().map(net.minecraft.resources.ResourceKey::location).orElse(null);
        return id==null ? null : id.toString();
    }
    static net.minecraft.core.Holder<MobEffect> registeredEffect(String name) {
        var id=net.minecraft.resources.ResourceLocation.tryParse(name);
        return id==null ? null : net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.getHolder(id).orElse(null);
    }
    static MobEffectInstance activeEffect(LivingEntity target,String id) {
        var effect=registeredEffect(id);
        return effect==null ? null : target.getEffect(effect);
    }
    static boolean hasNativeEffect(LivingEntity target,String id) {
        var effect=registeredEffect(id);
        return effect!=null && target.hasEffect(effect);
    }
    private static MobEffectInstance remoteEffect(ActorLink link,net.minecraft.core.Holder<MobEffect> effect) {
        return (MobEffectInstance)link.readEffect(effectId(effect),handle -> new NativeActors.EffectView(handle,handle.value()));
    }
    private static boolean remove(ActorLink link,net.minecraft.core.Holder<MobEffect> effect) {
        return link!=null && link.syncEffect(effectId(effect),0,0,false,false,false,false,null).result();
    }

    static final class Avatar extends NativeActors.Avatar implements WithAttachments {
        Avatar(Level level,ActorLink link) { super(level,link); }
        @Override public boolean hasEffect(net.minecraft.core.Holder<MobEffect> effect) {
            return super.hasEffect(effect) || canReadEffects() && nexusLink().hasEffect(effectId(effect));
        }
        @Override public MobEffectInstance getEffect(net.minecraft.core.Holder<MobEffect> effect) {
            var local=super.getEffect(effect);
            return local!=null || !canReadEffects() ? local : remoteEffect(nexusLink(),effect);
        }
        @Override public boolean removeEffect(net.minecraft.core.Holder<MobEffect> effect) {
            return super.hasEffect(effect) ? super.removeEffect(effect) : ModernPlatform.remove(nexusLink(),effect);
        }
        @Override public void igniteForTicks(int value) {
            if (nexusLink()!=null) nexusLink().ignite(value,ActorCall.IGNITE_TICKS);
            else super.igniteForTicks(value);
        }
        @Override public void endCompanionEffects(Entity.RemovalReason reason) { triggerOnDeathMobEffects(reason); }
        @Override public void loadAttachments(CompoundTag tag) { deserializeAttachments(registryAccess(),tag); }
    }

    static final class Living extends NativeActors.Living implements WithAttachments {
        Living(Level level,ActorLink link) { super(level,link); }
        @Override public boolean hasEffect(net.minecraft.core.Holder<MobEffect> effect) {
            return super.hasEffect(effect) || canReadEffects() && nexusLink().hasEffect(effectId(effect));
        }
        @Override public MobEffectInstance getEffect(net.minecraft.core.Holder<MobEffect> effect) {
            var local=super.getEffect(effect);
            return local!=null || !canReadEffects() ? local : remoteEffect(nexusLink(),effect);
        }
        @Override public boolean removeEffect(net.minecraft.core.Holder<MobEffect> effect) {
            return super.hasEffect(effect) ? super.removeEffect(effect) : ModernPlatform.remove(nexusLink(),effect);
        }
        @Override public void igniteForTicks(int value) {
            if (nexusLink()!=null) nexusLink().ignite(value,ActorCall.IGNITE_TICKS);
            else super.igniteForTicks(value);
        }
        @Override public void endCompanionEffects(Entity.RemovalReason reason) { triggerOnDeathMobEffects(reason); }
        @Override public void loadAttachments(CompoundTag tag) { deserializeAttachments(registryAccess(),tag); }
    }

    static boolean ignite(Entity target,int value,int mode) {
        if (mode==ActorCall.IGNITE_SECONDS) target.igniteForSeconds(value);
        else if (mode==ActorCall.IGNITE_TICKS) target.igniteForTicks(value);
        else target.setRemainingFireTicks(value);
        return true;
    }
    static Boolean syncEffect(LivingEntity target,ActorCall.Payload p,Entity source) {
        var id=net.minecraft.resources.ResourceLocation.tryParse(p.primary());
        if (id==null) return null;
        var holder=net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.getHolder(id).orElse(null);
        if (holder==null) return null;
        if ((p.flags()&ActorCall.EFFECT_PROBE)!=0) return true;
        if ((p.flags()&1)!=0) {
            return target.addEffect(new net.minecraft.world.effect.MobEffectInstance(
                holder,p.a(),p.b(),(p.flags()&2)!=0,(p.flags()&4)!=0,(p.flags()&8)!=0),source);
        }
        return target.removeEffect(holder);
    }
    static Boolean cureEffects(LivingEntity target,ActorCall.Payload p) {
        if (p.a()==ActorCall.CURE_ALL) return target.removeAllEffects();
        if (p.a()!=ActorCall.CURE_KEY || p.primary().isEmpty()) return null;
        return target.removeEffectsCuredBy(net.neoforged.neoforge.common.EffectCure.get(p.primary()));
    }
    static Boolean syncAttribute(net.minecraft.world.entity.LivingEntity target,double amount,
                                 ActorCall.Payload p) {
        var id=net.minecraft.resources.ResourceLocation.tryParse(
            com.nobodiiiii.nexus.bridge.PlayerCompatibility.canonicalAttribute(p.primary()));
        if (id==null) return null;
        var holder=net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.getHolder(id).orElse(null);
        var instance=holder==null ? null : target.getAttribute(holder);
        if (instance==null) return null;
        var modKey=net.minecraft.resources.ResourceLocation.tryParse(p.secondary());
        if (modKey==null) modKey=net.minecraft.resources.ResourceLocation.fromNamespaceAndPath(
            ModIdentity.ID,"uuid/"+p.secondary().toLowerCase(java.util.Locale.ROOT));
        if ((p.flags()&1)==0) {
            if (target instanceof ServerPlayer) ZoneWorld.trackModifier(target.level(),target,instance,modKey,null);
            return instance.removeModifier(modKey);
        }
        var op=net.minecraft.world.entity.ai.attributes.AttributeModifier.Operation.BY_ID.apply(p.a());
        var mod=new net.minecraft.world.entity.ai.attributes.AttributeModifier(modKey,amount,op);
        if ((p.flags()&2)!=0) instance.addOrReplacePermanentModifier(mod);
        else {
            instance.addOrUpdateTransientModifier(mod);
            if (target instanceof ServerPlayer)
                ZoneWorld.trackModifier(target.level(),target,instance,mod.id(),() -> {
                    if (instance.getModifier(mod.id())==mod) instance.removeModifier(mod.id());
                });
        }
        return true;
    }
    /** The public setter is final here. Its native clamp must see the owner's actual attributes. */
    public static boolean setReferenceAbsorption(LivingEntity entity,float amount) {
        if (!(entity instanceof ActorReference ref) || ref.nexusLink()==null) return false;
        ref.nexusLink().setAbsorption(amount);
        return true;
    }
    public static boolean afterCureKey(boolean removed,net.minecraft.world.entity.LivingEntity entity,
                                       net.neoforged.neoforge.common.EffectCure cure) {
        if (entity==null || cure==null) return removed;
        var state=ZoneWorld.of(entity.getCommandSenderWorld());
        if (state==null || !(entity instanceof ActorReference) && !state.hasRemoteAttachment(entity)) return removed;
        return state.effectCure(entity,ActorCall.CURE_KEY,cure.name(),0) || removed;
    }
    static void effectAdded(ActorLink link,net.minecraft.world.entity.LivingEntity holder,
                            net.minecraft.world.effect.MobEffectInstance effect) {
        if (link==null || !link.valid() || effect==null) return;
        effect.getEffect().value().createModifiers(effect.getAmplifier(),(attr,mod) -> {
            var attrId=attr.unwrapKey().map(net.minecraft.resources.ResourceKey::location).orElse(null);
            if (attrId!=null) link.syncAttribute(attrId.toString(),mod.id().toString(),
                mod.amount(),mod.operation().id(),false,true);
        });
    }
    static void effectRemoved(ActorLink link,net.minecraft.world.entity.LivingEntity holder,
                              net.minecraft.world.effect.MobEffectInstance effect) {
        if (link==null || !link.valid() || effect==null) return;
        effect.getEffect().value().createModifiers(effect.getAmplifier(),(attr,mod) -> {
            var attrId=attr.unwrapKey().map(net.minecraft.resources.ResourceKey::location).orElse(null);
            if (attrId!=null) link.syncAttribute(attrId.toString(),mod.id().toString(),0,0,false,false);
        });
    }
    static final String LOADER = "neoforge";
}
