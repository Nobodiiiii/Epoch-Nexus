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

 static void playerDrankMilk(net.minecraftforge.event.entity.living.LivingEntityUseItemEvent.Finish event){
  if(event.getItem().getItem()==net.minecraft.world.item.Items.MILK_BUCKET)clearPlayerEffects(event.getEntity());
 }
 static void playerDied(net.minecraftforge.event.entity.living.LivingDeathEvent event){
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
  out.put("EnderItems",ModernItems.inventory(p.getEnderChestInventory(),ItemTransfer.destination(p.getCommandSenderWorld()),false));
  out.putInt("playerGameType",p.gameMode.getGameModeForPlayer().getId());
  names(out,false);return out;
 }
 static void effectNames(CompoundTag tag,boolean nativeIds)throws Exception{
  if(nativeIds){
   ResourceLocation id=new ResourceLocation(tag.getString("Id"));
   if(!net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.containsKey(id))throw new IOException("Effect unavailable: "+id);
   if(tag.getInt("Duration")==-1&&!Nexus.VERSION.equals("1.20.1"))throw new IOException("Infinite effect cannot be represented: "+id);
   int numeric=net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.getId(net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.get(id));if(numeric>255)throw new IOException("Effect ID exceeds this Tag format: "+id);
   tag.putByte("Id",(byte)numeric);
  }else{
   MobEffectInstance effect=MobEffectInstance.load(tag.copy());if(effect==null)throw new IOException("Unknown native effect");
   tag.putString("Id",net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.getKey(effect.getEffect()).toString());
  }
  if(tag.contains("HiddenEffect",10))effectNames(tag.getCompound("HiddenEffect"),nativeIds);
 }
 static void names(CompoundTag tag,boolean nativeIds)throws Exception{
  if(!nativeIds){
   ListTag effects=tag.getList("ActiveEffects",10);
   for(int n=0;n<effects.size();n++)effectNames(effects.getCompound(n),false);
  }
  ListTag attributes=tag.getList("Attributes",10);
  for(int n=0;n<attributes.size();n++){
   CompoundTag attribute=attributes.getCompound(n);attribute.putString("Name",PlayerCompatibility.canonicalAttribute(attribute.getString("Name")));
   ListTag modifiers=attribute.getList("Modifiers",10);
   for(int m=0;m<modifiers.size();m++){
    CompoundTag modifier=modifiers.getCompound(m);
    if(nativeIds&&modifier.contains("UUIDMost")){modifier.putUUID("UUID",new UUID(modifier.getLong("UUIDMost"),modifier.getLong("UUIDLeast")));modifier.remove("UUIDMost");modifier.remove("UUIDLeast");}
    else if(!nativeIds&&modifier.hasUUID("UUID")){UUID id=modifier.getUUID("UUID");modifier.remove("UUID");modifier.putLong("UUIDMost",id.getMostSignificantBits());modifier.putLong("UUIDLeast",id.getLeastSignificantBits());}
   }
  }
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
   CompoundTag expected=TagParser.parseTag(effectText);
   effectNames(expected,true);
   MobEffectInstance decoded=MobEffectInstance.load(expected.copy());
   return decoded!=null && Nexus.preservesNbt(expected,decoded.save(new CompoundTag())) ? expected : null;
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
  CompoundTag nativeTag=TagParser.parseTag(PlayerCompatibility.projectPlayer(text,true,true));nativeTag.put("EnderItems",ender);names(nativeTag,true);
  ListTag effects=new ListTag();
  for(CompoundTag effect:projectPlayerEffects(canonical.toString()))effects.add(effect);
  nativeTag.put("ActiveEffects",effects);
  ListTag attributes=nativeTag.getList("Attributes",10),accepted=new ListTag();Set<String> seen=new HashSet<>();
  for(int n=0;n<attributes.size();n++){
   CompoundTag attr=attributes.getCompound(n);String name=attr.getString("Name");ResourceLocation id=new ResourceLocation(name);
   if(name.equals("forge:reach_distance") && !net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.containsKey(id))id=new ResourceLocation("forge:block_reach");
   // Resolve registry aliases before duplicate and lossless payload checks.
   if(net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.containsKey(id)){name=net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.getKey(net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.get(id)).toString();attr.putString("Name",name);}
   if(!seen.add(name)||!Double.isFinite(attr.getDouble("Base")))throw new IOException("Invalid player attribute");
   if(!net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.containsKey(id)||p.getAttribute(net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.get(id))==null)continue;
   CompoundTag projected=new CompoundTag();projected.putString("Name",name);projected.putDouble("Base",attr.getDouble("Base"));
   ListTag mods=attr.getList("Modifiers",10),supported=new ListTag();
   Set<UUID> ids=new HashSet<>();
   for(int m=0;m<mods.size();m++){
    CompoundTag mod=mods.getCompound(m);
    net.minecraft.world.entity.ai.attributes.AttributeModifier decoded=net.minecraft.world.entity.ai.attributes.AttributeModifier.load(mod);
    if(decoded!=null && Double.isFinite(decoded.getAmount()) && Nexus.preservesNbt(mod,decoded.save()) && ids.add(decoded.getId()))
     supported.add(mod);
   }
   if(!supported.isEmpty())projected.put("Modifiers",supported);
   net.minecraft.world.entity.ai.attributes.AttributeInstance fresh=new net.minecraft.world.entity.ai.attributes.AttributeInstance(net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.get(id),ignored->{});fresh.load(projected.copy());
   if(Nexus.preservesNbt(projected,fresh.save()))accepted.add(projected);
  }
  nativeTag.put("Attributes",accepted);return nativeTag;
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
  p.removeAllEffects();CompoundTag before=p.saveWithoutId(new CompoundTag());ListTag oldAttributes=before.getList("Attributes",10);
  for(int n=0;n<oldAttributes.size();n++){
   CompoundTag attr=oldAttributes.getCompound(n);net.minecraft.world.entity.ai.attributes.Attribute type=net.minecraft.core.registries.BuiltInRegistries.ATTRIBUTE.get(new ResourceLocation(attr.getString("Name")));
   if(type==null||p.getAttribute(type)==null)continue;p.getAttribute(type).setBaseValue(type.getDefaultValue());
   ListTag mods=attr.getList("Modifiers",10);for(int m=0;m<mods.size();m++)if(mods.getCompound(m).hasUUID("UUID"))p.getAttribute(type).removePermanentModifier(mods.getCompound(m).getUUID("UUID"));
  }
  p.setGameMode(mode);
  if(p.gameMode.getGameModeForPlayer()!=mode)throw new IOException("Native game mode change rejected: "+mode);
  CompoundTag merged=p.saveWithoutId(new CompoundTag());
  if (extension!=null) {
   for (String key:new ArrayList<String>(merged.getAllKeys())) if (PlayerCompatibility.extension(key)) merged.remove(key);
   for (String key:extension.getAllKeys()) if (PlayerCompatibility.extension(key)) merged.put(key,extension.get(key).copy());
  }
  PlayerCompatibility.overlay(player::contains,key->merged.put(key,player.get(key).copy()),merged::remove);
  Optional<GlobalPos> lastDeath=lastDeathLocation(merged);
  p.setLastDeathLocation(Optional.empty());
  p.setRespawnPosition(net.minecraft.world.level.Level.OVERWORLD,null,0,false,false);p.load(merged);p.getAbilities().loadSaveData(merged);p.onUpdateAbilities();
  if(!lastDeath.equals(p.getLastDeathLocation()))throw new IOException("Native player did not load the last death location");
  p.connection.send(new ClientboundSetHealthPacket(p.getHealth(),p.getFoodData().getFoodLevel(),p.getFoodData().getSaturationLevel()));
  p.connection.send(new ClientboundSetExperiencePacket(p.experienceProgress,p.totalExperience,p.experienceLevel));
  for(MobEffectInstance effect:p.getActiveEffects())p.connection.send(new ClientboundUpdateMobEffectPacket(p.getId(),effect));
  p.connection.send(new ClientboundSetEntityMotionPacket(p));
 }
}
