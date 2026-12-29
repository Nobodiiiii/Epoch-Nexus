package com.nobodiiiii.nexus;
import com.nobodiiiii.nexus.bridge.*;
import java.util.*;
import java.nio.file.*;
import java.io.IOException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.nbt.*;
import net.minecraft.server.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.network.protocol.game.*;

/** Environment migration is prepared completely before the first world mutation. */
final class EnvironmentTransfer {
 static void restoreActivity(ServerLevel target, ServerPlayer p, Snapshot s) throws IOException {
  if (s.vehicleId!=null) {
   UUID id=UUID.fromString(s.vehicleId);
   net.minecraft.world.entity.Entity vehicle=target.getEntity(id);
   if (vehicle==null || (p.getVehicle()!=vehicle && !p.startRiding(vehicle,true)))
    throw new IOException("Saved vehicle is unavailable in this dimension: "+id);
  }
  if (s.sleeping) p.startSleeping(new net.minecraft.core.BlockPos(s.bed[0],s.bed[1],s.bed[2]));
 }
 static void requireTransferable(ServerPlayer p) throws IOException {
  if(!p.isAlive()||p.isPassenger()||p.isSleeping())throw new IOException("Finish respawning, dismount and wake up before switching");
 }

 static void playerDrankMilk(net.neoforged.neoforge.event.entity.living.LivingEntityUseItemEvent.Finish event){
  if(event.getItem().getItem()==net.minecraft.world.item.Items.MILK_BUCKET)clearPlayerEffects(event.getEntity());
 }
 static void playerDied(net.neoforged.neoforge.event.entity.living.LivingDeathEvent event){
  clearPlayerEffects(event.getEntity());
 }
 private static void clearPlayerEffects(Object entity){
  if(!(entity instanceof ServerPlayer player) || !WorldAccess.mayPublish() || System.getProperty("nexus.ipcAuthority") == null
      || !StreamingWorld.checkpointPlayer(player))return;
  MinecraftServer server=player.getServer();
  try {WorldExtras.clearPlayerEffects(carryPath(server));}
  catch(IOException failure){NexusLog.WARNING.log("Cannot persist the player effect edit",failure);}
 }
 static Path carryPath(MinecraftServer server) {
   return carryPath(Path.of(System.getProperty("nexus.ipcAuthority")), System.getProperty("nexus.instanceId"));
 }
 static Path carryPath(Path authority, String instance) {
   return authority.resolve("client-data").resolve(instance).resolve("environment.json.gz");
 }
 static Map<String,Holder<Biome>> registry(ServerLevel level){
  net.minecraft.core.Registry<Biome> registry=level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
  Map<String,Holder<Biome>> out=new TreeMap<>();for(ResourceLocation id:registry.keySet())out.put(id.toString(),registry.getHolderOrThrow(net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.BIOME,id)));return out;
 }

 static java.lang.reflect.Field thunderField;
 static java.lang.reflect.Field thunderStorage()throws Exception{
  if(thunderField==null){for(String name:new String[]{"thunderLevel","f_46440_"})try{thunderField=net.minecraft.world.level.Level.class.getDeclaredField(name);thunderField.setAccessible(true);break;}catch(NoSuchFieldException ignored){}
   if(thunderField==null)throw new IOException("Missing native thunder field");}
  return thunderField;
 }
 static float rawThunder(net.minecraft.world.level.Level level)throws Exception{return thunderStorage().getFloat(level);}
 static void capture(MinecraftServer server,ServerLevel level,ServerPlayer p,Snapshot s)throws Exception{
  s.settings=NativeWorldProfile.capture(level);
  WorldExtras out=new WorldExtras();WorldExtras.Carry carry=WorldExtras.readCarry(carryPath(server));
  out.worldFiles=WorldFileData.capture(Nexus.VERSION,
    NativeWorldFileStorage.capture(new NativeWorldFiles(level)),carry==null?null:carry.worldFiles);
  out.dragonFight=DragonFightTransfer.capture(server,()->NativeDragonFight.capture(server.getLevel(Level.END)),carry);
  net.minecraft.world.level.storage.ServerLevelData info=(net.minecraft.world.level.storage.ServerLevelData)level.getLevelData();out.weather=new WorldExtras.Weather();
  out.weather.raining=info.isRaining();out.weather.thundering=info.isThundering();out.weather.rainTime=Math.max(0,info.getRainTime());
  out.weather.thunderTime=Math.max(0,info.getThunderTime());out.weather.clearTime=Math.max(0,info.getClearWeatherTime());
  out.weather.rainLevel=level.getRainLevel(1);out.weather.thunderLevel=rawThunder(level);
  CompoundTag rules=level.getGameRules().createTag();for(String key:rules.getAllKeys())out.gameRules.put(key,rules.getString(key));
  if(carry!=null)for(Map.Entry<String,String> e:carry.rules.entrySet())if(!out.gameRules.containsKey(e.getKey()))out.gameRules.put(e.getKey(),e.getValue());
  out.player=restorePlayer(exportPlayer(p,s),carry,s.gameTime,WorldExtras.playerEffectsCleared(carryPath(server),carry)).toString();s.extras=out;
 }
 static CompoundTag restorePlayer(CompoundTag current,WorldExtras.Carry carry,long tick,boolean effectsCleared)throws Exception{
  return TagParser.parseTag(PlayerCompatibility.restorePlayer(current.toString(),carry,tick,effectsCleared));
 }
 static CompoundTag exportPlayer(ServerPlayer p)throws Exception{
  return exportPlayer(p,null);
 }
 static CompoundTag exportPlayer(ServerPlayer p, Snapshot snapshot)throws Exception{
  CompoundTag raw=p.saveWithoutId(new CompoundTag()),out=new CompoundTag();
  if (snapshot!=null) {
   CompoundTag extension=new CompoundTag();
   for (String key:raw.getAllKeys()) if (PlayerCompatibility.extension(key)) extension.put(key,raw.get(key).copy());
   snapshot.playerExtensions.put(Snapshot.extensionOwner(Nexus.VERSION),extension.toString());
   snapshot.vehicleId=p.getVehicle()==null?null:p.getVehicle().getUUID().toString();
   snapshot.sleeping=p.isSleeping();
   if (snapshot.sleeping) {
    net.minecraft.core.BlockPos bed=p.getSleepingPos().orElseThrow(() -> new IOException("Sleeping player has no bed"));
    snapshot.bed=new int[]{bed.getX(),bed.getY(),bed.getZ()};
   }
  }
  for(String key:PlayerCompatibility.FIELDS)if(raw.contains(key))out.put(key,raw.get(key).copy());
  out.putInt("playerGameType",p.gameMode.getGameModeForPlayer().getId());
  out.put("EnderItems", ItemTransfer.capture(p.getEnderChestInventory(), p.registryAccess(), false));
  out.put("Attributes", exportAttributes(raw.getList("attributes", Tag.TAG_COMPOUND)));
  var effects = new ListTag();
  for (Tag entry : raw.getList("active_effects", Tag.TAG_COMPOUND))
   effects.add(effect((CompoundTag)entry, false, null));
  if (!effects.isEmpty()) out.put("ActiveEffects", effects);
  return out;
 }

 // Nested vanilla effects share the outer holder. The transport includes the ID at every depth.
 static CompoundTag effect(CompoundTag input, boolean toNative, String outer) throws IOException {
  var tag = input.copy();
  String id = outer == null ? tag.getString(toNative ? "Id" : "id") : outer;
  if (ResourceLocation.tryParse(id) == null) throw new IOException("Invalid effect ID");
  if (toNative && !id.equals(tag.getString("Id"))) throw new IOException("Nested effect ID mismatch");
  tag.remove(toNative ? "Id" : "id");
  if (!toNative || outer == null) tag.putString(toNative ? "id" : "Id", id);
  for (var pair : EFFECT_KEYS.entrySet()) {
   String from = toNative ? pair.getKey() : pair.getValue();
   String to = toNative ? pair.getValue() : pair.getKey();
   if (tag.contains(from)) {
    Tag value = tag.get(from);
    tag.remove(from);
    if (pair.getKey().equals("HiddenEffect")) value = effect((CompoundTag)value, toNative, id);
    if (pair.getKey().equals("Amplifier"))
     value = toNative ? IntTag.valueOf(tagNumber(value) & 255) : ByteTag.valueOf((byte)tagNumber(value));
    tag.put(to, value);
   }
  }
  return tag;
 }
 private static int tagNumber(Tag value) { return ((NumericTag)value).getAsInt(); }
 private static final Map<String, String> EFFECT_KEYS = Map.of(
     "Duration", "duration", "Amplifier", "amplifier", "Ambient", "ambient",
     "ShowParticles", "show_particles", "ShowIcon", "show_icon", "HiddenEffect", "hidden_effect");

 static ListTag exportAttributes(ListTag raw) throws IOException {
  var result = new ListTag();
  for (Tag value : raw) {
   var nativeTag = (CompoundTag)value;
   var attr = new CompoundTag();
   attr.putString("Name", PlayerCompatibility.canonicalAttribute(nativeTag.getString("id")));
   attr.putDouble("Base", nativeTag.getDouble("base"));
   var modifiers = new ListTag();
   for (Tag entry : nativeTag.getList("modifiers", Tag.TAG_COMPOUND)) {
    var mod = AttributeModifier.load((CompoundTag)entry);
    if (mod == null) throw new IOException("Invalid native attribute modifier");
    var record = new CompoundTag();
    record.putString("Name", mod.id().toString());
    record.putDouble("Amount", mod.amount());
    record.putInt("Operation", mod.operation().id());
    // Preserve the resource ID. A stable UUID represents it in older player snapshots.
    UUID uuid = modifierUuid(mod.id());
    record.putLong("UUIDMost", uuid.getMostSignificantBits());
    record.putLong("UUIDLeast", uuid.getLeastSignificantBits());
    modifiers.add(record);
   }
   if (!modifiers.isEmpty()) attr.put("Modifiers", modifiers);
   result.add(attr);
  }
  return result;
 }
 private static UUID modifierUuid(ResourceLocation id) {
  if (ModIdentity.ID.equals(id.getNamespace()) && id.getPath().startsWith("uuid/")) {
   try { return UUID.fromString(id.getPath().substring(5)); } catch (IllegalArgumentException ignored) {}
  }
  return UUID.nameUUIDFromBytes(id.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
 }
 static ListTag importAttributes(ListTag list, ServerPlayer player) throws IOException {
  var result = new ListTag();
  var seen = new HashSet<ResourceLocation>();
  for (Tag value : list) {
   var attr = (CompoundTag)value;
   var id = ResourceLocation.tryParse(attr.getString("Name"));
   if (id == null || !seen.add(id) || !Double.isFinite(attr.getDouble("Base"))) throw new IOException("Invalid player attribute");
   var holder = BuiltInRegistries.ATTRIBUTE.getHolder(id).orElse(null);
   if (holder == null || player != null && player.getAttribute(holder) == null) continue;
   var instance = new AttributeInstance(holder, ignored -> {});
   instance.setBaseValue(attr.getDouble("Base"));
   for (Tag entry : attr.getList("Modifiers", Tag.TAG_COMPOUND)) {
    var mod = (CompoundTag)entry;
    int op = mod.getInt("Operation");
    if (!mod.contains("UUIDMost") || !mod.contains("UUIDLeast") || op < 0 || op > 2
        || !Double.isFinite(mod.getDouble("Amount"))) continue;
    UUID uuid = new UUID(mod.getLong("UUIDMost"), mod.getLong("UUIDLeast"));
    var key = ResourceLocation.tryParse(mod.getString("Name"));
    if (key == null || !uuid.equals(modifierUuid(key)))
     key = ResourceLocation.fromNamespaceAndPath(ModIdentity.ID, "uuid/" + uuid);
    if (instance.getModifier(key) != null) throw new IOException("Duplicate player modifier");
    instance.addPermanentModifier(new AttributeModifier(key, mod.getDouble("Amount"), AttributeModifier.Operation.BY_ID.apply(op)));
   }
   result.add(instance.save());
  }
  return result;
 }
 static void validateScalars(CompoundTag tag)throws IOException{
  for(String key:Arrays.asList("Health","AbsorptionAmount","Air","Fire","FallDistance","foodLevel","foodTickTimer","foodExhaustionLevel","foodSaturationLevel","XpLevel","XpP","XpTotal","XpSeed","Score","SpawnX","SpawnY","SpawnZ","SpawnAngle","HurtTime","DeathTime","PortalCooldown","playerGameType"))
   if(tag.contains(key)&&(!tag.contains(key,99)||!Double.isFinite(tag.getDouble(key))))throw new IOException("Invalid numeric player field: "+key);
  for(String key:Arrays.asList("ActiveEffects","Attributes","EnderItems","Motion"))if(tag.contains(key)&&!tag.contains(key,9))throw new IOException("Invalid player list: "+key);
  for(String key:Arrays.asList("ActiveEffects","Attributes","EnderItems"))if(tag.contains(key)&&((ListTag)tag.get(key)).size()!=tag.getList(key,10).size())throw new IOException("Player list entries must be compounds: "+key);
  if(tag.contains("abilities")&&!tag.contains("abilities",10))throw new IOException("Invalid abilities");
  CompoundTag abilities=tag.getCompound("abilities");for(String key:Arrays.asList("walkSpeed","flySpeed"))if(abilities.contains(key)&&(!abilities.contains(key,99)||!Double.isFinite(abilities.getDouble(key))||abilities.getDouble(key)<0))throw new IOException("Invalid ability speed");
  if(tag.contains("Motion")){
   ListTag motion=tag.getList("Motion",6);
   if(motion.size()!=3)throw new IOException("Motion must contain three doubles");
   // Entity.load resets excessive finite components independently on native restore.
   for(int n=0;n<3;n++)if(!Double.isFinite(motion.getDouble(n)))throw new IOException("Non-finite player motion");
  }
  if(tag.getDouble("foodLevel")<0||tag.getDouble("foodLevel")>20||tag.getDouble("foodSaturationLevel")<0||tag.getDouble("foodExhaustionLevel")<0||tag.getDouble("AbsorptionAmount")<0||tag.getDouble("FallDistance")<0)throw new IOException("Invalid hunger/absorption/fall state");
 }
 static List<CompoundTag> projectPlayerEffects(String text)throws IOException{
  String sourceEffects=SnbtFields.parse(text).raw("ActiveEffects");
  return PlayerCompatibility.projectEffects(sourceEffects,true,effectText->{
   var tag = effect(TagParser.parseTag(effectText), true, null);
   return MobEffectInstance.CODEC.parse(NbtOps.INSTANCE, tag).result().map(e -> (CompoundTag)e.save()).orElse(null);
  });
 }
 static CompoundTag preparePlayer(ServerPlayer p,String text)throws Exception{
  CompoundTag canonical=TagParser.parseTag(text);for(String key:canonical.getAllKeys())if(!PlayerCompatibility.FIELDS.contains(key))throw new IOException("Unsupported player field: "+key);
  validateScalars(canonical);
  lastDeathLocation(canonical);
  float health=canonical.getFloat("Health"),xp=canonical.getFloat("XpP");
  if(!Float.isFinite(health)||health<0||!Float.isFinite(xp)||xp<0||xp>1||canonical.getInt("XpLevel")<0||canonical.getInt("XpTotal")<0)throw new IOException("Invalid player health/experience");
  ListTag ender=canonical.getList("EnderItems",10);Set<Integer> slots=new HashSet<>();
  for(int n=0;n<ender.size();n++){CompoundTag stack=ender.getCompound(n);int slot=stack.getByte("Slot")&255;if(slot>=27||!slots.add(slot))throw new IOException("Invalid ender chest slot");}
  ender=ItemTransfer.decodeList(ender,ItemTransfer.destination(p.getCommandSenderWorld()));
  Nexus.validateInventory(ender,p.getEnderChestInventory());
  CompoundTag nativeTag=TagParser.parseTag(PlayerCompatibility.projectPlayer(text,true,true));nativeTag.put("EnderItems",ender);
  ListTag effects=new ListTag();
  for(CompoundTag effect:projectPlayerEffects(canonical.toString()))effects.add(effect);
  nativeTag.put("ActiveEffects",effects);
  nativeTag.put("Attributes", importAttributes(canonical.getList("Attributes", Tag.TAG_COMPOUND), p));
  return nativeTag;
 }
 static Optional<GlobalPos> lastDeathLocation(CompoundTag player) throws IOException {
  Tag raw=player.get("LastDeathLocation");
  if(raw==null)return Optional.empty();
  GlobalPos parsed=GlobalPos.CODEC.parse(NbtOps.INSTANCE,raw).result().orElseThrow(()->new IOException("Invalid player last death location"));
  Tag encoded=GlobalPos.CODEC.encodeStart(NbtOps.INSTANCE,parsed).result().orElseThrow(()->new IOException("Cannot encode player last death location"));
  if(!raw.equals(encoded))throw new IOException("Player last death location cannot roundtrip");
  return Optional.of(parsed);
 }
 static final class Prepared {
  final WorldExtras extra;
  final CompoundTag player;
  final CompoundTag rules;
  final WorldExtras.Carry carry;
  final NativeWorldFileStorage.Prepared worldFiles;
  Prepared(WorldExtras extra, CompoundTag player, CompoundTag rules, WorldExtras.Carry carry, NativeWorldFileStorage.Prepared worldFiles) {
   this.extra=extra; this.player=player; this.rules=rules; this.carry=carry; this.worldFiles=worldFiles;
  }
 }
 static Prepared prepare(MinecraftServer server,ServerLevel level,ServerPlayer p,Snapshot s)throws Exception{
  s.validate();

  CompoundTag nativeRules=level.getGameRules().createTag();WorldExtras.Carry carry=new WorldExtras.Carry();
  carry.dragonFight=s.extras.dragonFight;
  for(Map.Entry<String,String> e:s.extras.gameRules.entrySet()){
   if(nativeRules.contains(e.getKey())){WorldExtras.validateRule(e.getKey(),e.getValue(),nativeRules.getString(e.getKey()));nativeRules.putString(e.getKey(),e.getValue());}
   else carry.rules.put(e.getKey(),e.getValue());
  }

  WorldFileData.Projection fileProjection=WorldFileData.project(s.extras.worldFiles,Nexus.VERSION,NativeWorldFiles::supportsCriterion);
  NativeWorldFileStorage.Prepared worldFiles=NativeWorldFileStorage.prepare(new NativeWorldFiles(level),fileProjection.nativeFiles);
  carry.worldFiles=fileProjection.carry;
  return new Prepared(s.extras,preparePlayer(p,s.extras.player),nativeRules,carry,worldFiles);
 }
 static void apply(MinecraftServer server,ServerLevel level,ServerPlayer p,Snapshot s,Prepared prepared)throws Exception{
  NativeWorldProfile.apply(level,s.settings);
  level.getGameRules().assignFrom(new GameRules(new com.mojang.serialization.Dynamic<>(NbtOps.INSTANCE,prepared.rules)),server);
  net.minecraft.world.level.storage.ServerLevelData info=(net.minecraft.world.level.storage.ServerLevelData)level.getLevelData();WorldExtras.Weather weather=prepared.extra.weather;
  info.setRaining(weather.raining);info.setThundering(weather.thundering);info.setRainTime(weather.rainTime);info.setThunderTime(weather.thunderTime);info.setClearWeatherTime(weather.clearTime);
  level.setRainLevel(weather.rainLevel);level.setThunderLevel(weather.thunderLevel);
  p.connection.send(new ClientboundGameEventPacket(weather.raining?ClientboundGameEventPacket.START_RAINING:ClientboundGameEventPacket.STOP_RAINING,0));
  p.connection.send(new ClientboundGameEventPacket(ClientboundGameEventPacket.RAIN_LEVEL_CHANGE,weather.rainLevel));p.connection.send(new ClientboundGameEventPacket(ClientboundGameEventPacket.THUNDER_LEVEL_CHANGE,weather.thunderLevel));
  applyPlayer(p,prepared.player,s.playerExtensions.get(Snapshot.extensionOwner(Nexus.VERSION)));
  prepared.worldFiles.apply();
  prepared.carry.worldFiles.rememberApplied();
  prepared.carry.playerAppliedAt=s.gameTime;
  prepared.carry.playerEffectWitness=UUID.randomUUID().toString();
  prepared.carry.playerOriginal=prepared.extra.player;prepared.carry.playerApplied=exportPlayer(p).toString();
  StreamingWorld.restoreDragonFight(server);
  StreamingWorld.writeCarry(level,carryPath(server),prepared.carry);
  p.connection.send(new ClientboundSetTimePacket(s.gameTime,s.dayTime,level.getGameRules().getBoolean(GameRules.RULE_DAYLIGHT)));
  Nexus.bridge().diagnostics.put("environment",WorldExtras.diagnostics(prepared.carry));
 }

 static void applyPlayer(ServerPlayer p, CompoundTag player, String encoded)throws Exception{
  applyPreparedPlayer(p,player,encoded==null?null:TagParser.parseTag(encoded));
 }
 static void applyPreparedPlayer(ServerPlayer p, CompoundTag player, CompoundTag extension)throws Exception{
  int modeId=player.getInt("playerGameType");
  if(!player.contains("playerGameType",3)||modeId<0||modeId>3)throw new IOException("Invalid authoritative player game mode");
  var mode=net.minecraft.world.level.GameType.byId(modeId);
  // Remove old effects and only persisted attribute modifiers; equipment modifiers remain native.
  p.removeAllEffects();
  for (Tag entry : p.getAttributes().save()) {
   var attr = (CompoundTag)entry;
   var type = BuiltInRegistries.ATTRIBUTE.getHolder(ResourceLocation.parse(attr.getString("id"))).orElse(null);
   var instance = type == null ? null : p.getAttribute(type);
   if (instance == null) continue;
   instance.setBaseValue(type.value().getDefaultValue());
   for (Tag modifier : attr.getList("modifiers", Tag.TAG_COMPOUND))
    instance.removeModifier(ResourceLocation.parse(((CompoundTag)modifier).getString("id")));
  }
  p.setGameMode(mode);
  if(p.gameMode.getGameModeForPlayer()!=mode)throw new IOException("Native game mode change rejected: "+mode);
  CompoundTag merged=p.saveWithoutId(new CompoundTag());
  if (extension!=null) {
   for (String key:new ArrayList<String>(merged.getAllKeys())) if (PlayerCompatibility.extension(key)) merged.remove(key);
   for (String key:extension.getAllKeys()) if (PlayerCompatibility.extension(key)) merged.put(key,extension.get(key).copy());
  }
  PlayerCompatibility.overlay(player::contains,key->merged.put(key,player.get(key).copy()),merged::remove);
  merged.put("active_effects", merged.getList("ActiveEffects", Tag.TAG_COMPOUND));
  merged.put("attributes", merged.getList("Attributes", Tag.TAG_COMPOUND));
  merged.remove("ActiveEffects");
  merged.remove("Attributes");
  Optional<GlobalPos> lastDeath=lastDeathLocation(merged);
  p.setLastDeathLocation(Optional.empty());
  p.setRespawnPosition(net.minecraft.world.level.Level.OVERWORLD,null,0,false,false);p.load(merged);p.getAbilities().loadSaveData(merged);p.onUpdateAbilities();
  if(!lastDeath.equals(p.getLastDeathLocation()))throw new IOException("Native player did not load the last death location");
  p.connection.send(new ClientboundSetHealthPacket(p.getHealth(),p.getFoodData().getFoodLevel(),p.getFoodData().getSaturationLevel()));
  p.connection.send(new ClientboundSetExperiencePacket(p.experienceProgress,p.totalExperience,p.experienceLevel));
  for(MobEffectInstance effect:p.getActiveEffects())p.connection.send(new ClientboundUpdateMobEffectPacket(p.getId(),effect,true));
  p.connection.send(new ClientboundSetEntityMotionPacket(p));
 }
}
