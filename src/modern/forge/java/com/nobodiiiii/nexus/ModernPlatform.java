package com.nobodiiiii.nexus;

import java.nio.file.Path;
import com.nobodiiiii.nexus.actor.ActorCall;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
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
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.server.ServerLifecycleHooks;

/** Native bindings shared by the modern game adapters on this loader. */
public final class ModernPlatform {
    private ModernPlatform() {}
    public static BlockState current(net.minecraftforge.common.util.BlockSnapshot change) { return change.getCurrentBlock(); }
    public static BlockState previous(net.minecraftforge.common.util.BlockSnapshot change) { return change.getReplacedBlock(); }
    public static void restore(net.minecraftforge.common.util.BlockSnapshot change) { change.restore(true, false); }
    static void spawn(com.nobodiiiii.nexus.bridge.WorldProfile data, net.minecraft.world.level.storage.WorldData info) {
        data.set("allowCommands",info.getAllowCommands());
        data.set("SpawnX",info.overworldData().getXSpawn());
        data.set("SpawnY",info.overworldData().getYSpawn());
        data.set("SpawnZ",info.overworldData().getZSpawn());
    }
    static net.minecraft.resources.ResourceLocation itemId(ItemStack item) {
        return net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(item.getItem());
    }
    static Path game() { return FMLPaths.GAMEDIR.get(); }
    static Path archive() { return ModList.get().getModFileById(ModIdentity.ID).getFile().getFilePath(); }
    static MinecraftServer server() { return ServerLifecycleHooks.getCurrentServer(); }
    static boolean client() { return net.minecraftforge.fml.loading.FMLEnvironment.dist == net.minecraftforge.api.distmarker.Dist.CLIENT; }
    static boolean rendered(Minecraft mc) { return mc.levelRenderer.hasRenderedAllChunks(); }
    static boolean compiled(net.minecraft.client.renderer.LevelRenderer renderer, BlockPos at) { return renderer.isChunkCompiled(at); }
    static boolean loading(Minecraft mc) { return mc.screen instanceof net.minecraft.client.gui.screens.GenericDirtMessageScreen; }
    static void disconnect(Minecraft mc) { mc.clearLevel(); }
    static float tickTime(MinecraftServer server) { return server.getAverageTickTime(); }
    static Connection connection(ServerPlayer player) { return player.connection.connection; }
    // Forge applies creative reach at the native query, without tick-maintained modifiers.
    static void refreshReach(ServerPlayer player) {}
    static java.util.function.Predicate<net.minecraft.world.entity.player.Player> prepareReach(ServerPlayer player) {
        return local -> true;
    }
    static void bindMenuReceiver(Connection connection) { LocalUseFrames.receive(connection); }
    static void bindMenuSender(Connection connection) { LocalUseFrames.send(connection); }
    static int menu(ServerboundContainerButtonClickPacket packet) { return packet.getContainerId(); }
    static boolean custom(Packet<?> packet) { return packet instanceof ServerboundCustomPayloadPacket; }
    static boolean commandFences() { return ZoneServerWake.commandFence(ForgeBindings.commandPacket()); }
    static void discard(Packet<?> packet) {
        if (packet instanceof ServerboundCustomPayloadPacket payload) payload.getData().release();
    }
    static boolean exempt(Packet<?> packet) {
        return packet instanceof ServerboundKeepAlivePacket || packet instanceof ServerboundPongPacket
            || packet instanceof ServerboundClientInformationPacket
            || packet instanceof ServerboundCustomPayloadPacket custom && custom.getIdentifier().toString().equals("epoch_nexus:handoff");
    }
    static InteractionResult interact(ServerPlayer player, Entity target, Vec3 offset, InteractionHand hand) {
        return net.minecraftforge.common.ForgeHooks.onInteractEntityAt(player, target, offset, hand);
    }
    // Forge exposes per-tile LazyOptionals. Removing the tile invalidates its handles.
    static void invalidate(net.minecraft.server.level.ServerLevel world, long pos) {}
    static com.nobodiiiii.nexus.box.PortGenerations devices(net.minecraft.server.level.ServerLevel world) {
        return new com.nobodiiiii.nexus.box.PortGenerations();
    }
    static void checkCapabilities() {}
    static Vec3 center(Explosion explosion) { return explosion.getPosition(); }
    static boolean pathfindable(BlockState state, BlockGetter getter, BlockPos pos) {
        return state.isPathfindable(getter, pos, PathComputationType.LAND);
    }
    public static CompoundTag save(ItemStack item) { return item.save(new CompoundTag()); }
    public static ItemStack parse(CompoundTag tag) { return ItemStack.of(tag); }
    static void loadEnder(ServerPlayer player,ListTag items) { player.getEnderChestInventory().fromTag(items); }
    static int stackLimit(net.minecraft.world.Container storage,ItemStack stack) { return storage.getMaxStackSize(); }
    static int count(CompoundTag stack) {
        return stack.contains("Count", Tag.TAG_BYTE) ? stack.getByte("Count") : -1;
    }
    public static boolean hasData(ItemStack stack) { return stack.hasTag(); }
    public static CompoundTag data(ItemStack stack) { return stack.getTag(); }
    public static CompoundTag full(BlockEntity tile) { return tile.saveWithFullMetadata(); }
    public static CompoundTag withId(BlockEntity tile) { return tile.saveWithId(); }
    public static void load(BlockEntity tile, CompoundTag data) { tile.load(data); }
    public static CompoundTag compressed(java.io.InputStream in) throws java.io.IOException { return NbtIo.readCompressed(in); }
    private static final class NativePose {
        static final java.lang.reflect.Method POSITION = net.minecraftforge.fml.util.ObfuscationReflectionHelper.findMethod(
            net.minecraft.client.Camera.class, "m_90584_", double.class, double.class, double.class);
        static final java.lang.reflect.Method ROTATION = net.minecraftforge.fml.util.ObfuscationReflectionHelper.findMethod(
            net.minecraft.client.Camera.class, "m_90572_", float.class, float.class);
    }

    static void applyCamera(net.minecraft.client.Camera camera, com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket shared) {
        try {
            NativePose.POSITION.invoke(camera, shared.position.x, shared.position.y, shared.position.z);
            // Update the native quaternion and basis vectors used by particles and billboards.
            NativePose.ROTATION.invoke(camera, shared.yaw, shared.pitch);
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException("时区无法应用原生相机位姿", failure); }
    }

    static java.lang.reflect.Field mappedField(Class<?> owner, String srg) {
        return net.minecraftforge.fml.util.ObfuscationReflectionHelper.findField(owner, srg);
    }
    static java.util.Map<String, String> mods() {
        java.util.Map<String, String> versions = new java.util.TreeMap<>();
        for (var mod : ModList.get().getMods()) versions.put(mod.getModId(), mod.getVersion().toString());
        return versions;
    }
    public static final net.minecraft.core.Registry<net.minecraft.world.level.block.Block> BLOCKS = ForgeWorldAdapter.BLOCKS;
    static void primeHeights(net.minecraft.world.level.chunk.LevelChunk chunk) {
        net.minecraft.world.level.levelgen.Heightmap.primeHeightmaps(chunk, net.minecraft.world.level.chunk.ChunkStatus.FULL.heightmapsAfter());
    }
    static final String MOUSE_TIME = "lastMouseEventTime";
    static final String SCROLL_Y = "accumulatedScroll";
    static final boolean HORIZONTAL_SCROLL = false;
    static final String DEADLINE_SUFFIX = "";
    static long tickClock() { return net.minecraft.Util.getMillis(); }
    static void scroll(net.minecraft.client.gui.screens.Screen screen, double x, double y, double dy) {
        screen.mouseScrolled(x, y, dy);
    }
    static void render(net.minecraft.client.renderer.GameRenderer renderer, float partial, long time, boolean level) {
        renderer.render(partial, time, level);
    }
    static void resetMesh() { com.mojang.blaze3d.vertex.Tesselator.getInstance().getBuilder().clear(); }
    static boolean power(net.minecraft.world.entity.projectile.AbstractHurtingProjectile fireball, ListTag power) {
        return Double.compare(fireball.xPower, power.getDouble(0)) == 0
            && Double.compare(fireball.yPower, power.getDouble(1)) == 0
            && Double.compare(fireball.zPower, power.getDouble(2)) == 0;
    }
    static net.minecraft.world.entity.ai.attributes.AttributeModifier babySpeed(net.minecraft.world.entity.ai.attributes.AttributeInstance speed) {
        return speed.getModifier(com.nobodiiiii.nexus.bridge.ActorLifePayloads.BABY_ZOMBIE_SPEED_UUID);
    }

    private static final class Companions extends CompanionState {
        Companions(CompoundTag data) { super(data); }
        @Override public CompoundTag save(CompoundTag out) { return snapshot(out); }
    }
    static CompanionState companions(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(Companions::new,
            () -> new Companions(new CompoundTag()),CompanionState.NAME);
    }
    static void detachModifier(LivingEntity entity,MobEffectInstance effect) {
        effect.getEffect().removeAttributeModifiers(entity,entity.getAttributes(),effect.getAmplifier());
    }
    static void attachModifier(LivingEntity entity,MobEffectInstance effect) {
        effect.getEffect().addAttributeModifiers(entity,entity.getAttributes(),effect.getAmplifier());
    }
    static Tag saveEffect(MobEffectInstance effect) { return effect.save(new CompoundTag()); }
    static boolean hasAttachments(LivingEntity target) { return false; }
    static CompoundTag playerAttachments(ServerPlayer player,CompoundTag extension,CompoundTag saved) { return extension; }
    static void saveAttachments(LivingEntity target,CompoundTag tag) {}
    static void restoreAttachments(LivingEntity target,CompoundTag tag) {}
    static String effectId(MobEffect effect) {
        var id=net.minecraftforge.registries.ForgeRegistries.MOB_EFFECTS.getKey(effect);
        return id==null ? null : id.toString();
    }
    static MobEffect registeredEffect(String name) {
        var id=net.minecraft.resources.ResourceLocation.tryParse(name);
        return id==null ? null : net.minecraftforge.registries.ForgeRegistries.MOB_EFFECTS.containsKey(id)
            ? net.minecraftforge.registries.ForgeRegistries.MOB_EFFECTS.getValue(id) : null;
    }
    static MobEffectInstance activeEffect(LivingEntity target,String id) {
        var effect=registeredEffect(id);
        return effect==null ? null : target.getEffect(effect);
    }
    static boolean hasNativeEffect(LivingEntity target,String id) {
        var effect=registeredEffect(id);
        return effect!=null && target.hasEffect(effect);
    }
    private static MobEffectInstance remoteEffect(ActorLink link,MobEffect effect) {
        return (MobEffectInstance)link.readEffect(effectId(effect),handle -> new NativeActors.EffectView(handle,handle.value()));
    }
    private static boolean remove(ActorLink link,MobEffect effect) {
        return link!=null && link.syncEffect(effectId(effect),0,0,false,false,false,false,null).result();
    }

    static final class Avatar extends NativeActors.Avatar {
        Avatar(Level level,ActorLink link) { super(level,link); }
        @Override public boolean hasEffect(MobEffect effect) {
            return super.hasEffect(effect) || canReadEffects() && nexusLink().hasEffect(effectId(effect));
        }
        @Override public MobEffectInstance getEffect(MobEffect effect) {
            var local=super.getEffect(effect);
            return local!=null || !canReadEffects() ? local : remoteEffect(nexusLink(),effect);
        }
        @Override public boolean removeEffect(MobEffect effect) {
            return super.hasEffect(effect) ? super.removeEffect(effect) : ModernPlatform.remove(nexusLink(),effect);
        }
        @Override public void setAbsorptionAmount(float value) {
            if (nexusLink()==null) super.setAbsorptionAmount(value);
            else nexusLink().setAbsorption(value);
        }
        @Override public void setSecondsOnFire(int value) {
            if (nexusLink()!=null) nexusLink().ignite(value,ActorCall.IGNITE_SECONDS);
            else super.setSecondsOnFire(value);
        }
    }

    static final class Living extends NativeActors.Living {
        Living(Level level,ActorLink link) { super(level,link); }
        @Override public boolean hasEffect(MobEffect effect) {
            return super.hasEffect(effect) || canReadEffects() && nexusLink().hasEffect(effectId(effect));
        }
        @Override public MobEffectInstance getEffect(MobEffect effect) {
            var local=super.getEffect(effect);
            return local!=null || !canReadEffects() ? local : remoteEffect(nexusLink(),effect);
        }
        @Override public boolean removeEffect(MobEffect effect) {
            return super.hasEffect(effect) ? super.removeEffect(effect) : ModernPlatform.remove(nexusLink(),effect);
        }
        @Override public void setAbsorptionAmount(float value) {
            if (nexusLink()==null) super.setAbsorptionAmount(value);
            else nexusLink().setAbsorption(value);
        }
        @Override public void setSecondsOnFire(int value) {
            if (nexusLink()!=null) nexusLink().ignite(value,ActorCall.IGNITE_SECONDS);
            else super.setSecondsOnFire(value);
        }
    }

    static boolean ignite(Entity target,int value,int mode) {
        if (mode==ActorCall.IGNITE_SECONDS) target.setSecondsOnFire(value);
        else if (mode==ActorCall.IGNITE_REMAINING) target.setRemainingFireTicks(value);
        else target.setRemainingFireTicks(Math.max(target.getRemainingFireTicks(),value));
        return true;
    }
    static Boolean syncEffect(LivingEntity target,ActorCall.Payload p,Entity source) {
        var id=net.minecraft.resources.ResourceLocation.tryParse(p.primary());
        if (id==null || !net.minecraftforge.registries.ForgeRegistries.MOB_EFFECTS.containsKey(id)) return null;
        var effect=net.minecraftforge.registries.ForgeRegistries.MOB_EFFECTS.getValue(id);
        if (effect==null) return null;
        if ((p.flags()&ActorCall.EFFECT_PROBE)!=0) return true;
        if ((p.flags()&1)!=0) {
            return target.addEffect(new net.minecraft.world.effect.MobEffectInstance(
                effect,p.a(),p.b(),(p.flags()&2)!=0,(p.flags()&4)!=0,(p.flags()&8)!=0),source);
        }
        return target.removeEffect(effect);
    }
    // This engine has no MobEffectInstance.onMobHurt / onMobRemoved entry.
    static Boolean endEffects(LivingEntity entity,boolean killed) { return null; }
    static Boolean hurtEffects(LivingEntity entity,net.minecraft.world.damagesource.DamageSource source,float amount) { return null; }
    static Boolean cureEffects(LivingEntity target,ActorCall.Payload p) {
        if (p.a()==ActorCall.CURE_ALL) return target.removeAllEffects();
        if (p.a()!=ActorCall.CURE_ITEM) return null;
        ItemStack stack;
        try {
            var unit=com.nobodiiiii.nexus.bridge.PortableItem.read(com.nobodiiiii.nexus.bridge.SnbtFields.parse(p.primary()));
            stack=ModernItems.materialize(unit,p.b());
        } catch (java.io.IOException invalid) { return null; }
        return stack.isEmpty() || ModIdentity.STORED_ITEM.equals(String.valueOf(itemId(stack)))
            ? null : target.curePotionEffects(stack);
    }
    static Boolean syncAttribute(net.minecraft.world.entity.LivingEntity target,double amount,
                                 ActorCall.Payload p) {
        var id=net.minecraft.resources.ResourceLocation.tryParse(
            com.nobodiiiii.nexus.bridge.PlayerCompatibility.canonicalAttribute(p.primary()));
        if (id==null || !net.minecraftforge.registries.ForgeRegistries.ATTRIBUTES.containsKey(id)) return null;
        var attr=net.minecraftforge.registries.ForgeRegistries.ATTRIBUTES.getValue(id);
        var instance=attr==null ? null : target.getAttribute(attr);
        if (instance==null) return null;
        java.util.UUID uuid;
        try { uuid=java.util.UUID.fromString(p.secondary()); }
        catch (IllegalArgumentException notUuid) {
            uuid=java.util.UUID.nameUUIDFromBytes(p.secondary().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if ((p.flags()&1)==0) {
            if (target instanceof ServerPlayer) ZoneWorld.trackModifier(target.getCommandSenderWorld(),target,instance,uuid,null);
            boolean present=instance.getModifier(uuid)!=null;
            if (present) instance.removeModifier(uuid);
            return present;
        }
        var op=net.minecraft.world.entity.ai.attributes.AttributeModifier.Operation.fromValue(p.a());
        instance.removeModifier(uuid);
        var mod=new net.minecraft.world.entity.ai.attributes.AttributeModifier(uuid,p.secondary(),amount,op);
        if ((p.flags()&2)!=0) instance.addPermanentModifier(mod);
        else {
            instance.addTransientModifier(mod);
            if (target instanceof ServerPlayer)
                ZoneWorld.trackModifier(target.getCommandSenderWorld(),target,instance,mod.getId(),() -> {
                    if (instance.getModifier(mod.getId())==mod) instance.removeModifier(mod.getId());
                });
        }
        return true;
    }
    static void effectAdded(ActorLink link,net.minecraft.world.entity.LivingEntity holder,
                            net.minecraft.world.effect.MobEffectInstance effect) {
        if (link==null || !link.valid() || effect==null) return;
        for (var entry : effect.getEffect().getAttributeModifiers().entrySet()) {
            var attrId=net.minecraftforge.registries.ForgeRegistries.ATTRIBUTES.getKey(entry.getKey());
            if (attrId==null) continue;
            var mod=entry.getValue();
            double value=effect.getEffect().getAttributeModifierValue(effect.getAmplifier(),mod);
            link.syncAttribute(attrId.toString(),mod.getId().toString(),value,mod.getOperation().toValue(),false,true);
        }
    }
    static void effectRemoved(ActorLink link,net.minecraft.world.entity.LivingEntity holder,
                              net.minecraft.world.effect.MobEffectInstance effect) {
        if (link==null || !link.valid() || effect==null) return;
        for (var entry : effect.getEffect().getAttributeModifiers().entrySet()) {
            var attrId=net.minecraftforge.registries.ForgeRegistries.ATTRIBUTES.getKey(entry.getKey());
            if (attrId==null) continue;
            link.syncAttribute(attrId.toString(),entry.getValue().getId().toString(),0,0,false,false);
        }
    }
    static final String LOADER = "forge";
}
