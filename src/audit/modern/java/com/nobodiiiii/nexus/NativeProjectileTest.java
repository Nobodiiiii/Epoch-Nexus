package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ActorArrowAnchor;
import com.nobodiiiii.nexus.bridge.ActorNbt;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.SnbtFields;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ItemParticleOption;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.projectile.Fireball;
import net.minecraft.world.entity.projectile.LargeFireball;
import net.minecraft.world.entity.projectile.SmallFireball;
import net.minecraft.world.entity.projectile.ThrownPotion;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.event.AttachCapabilitiesEvent;
import net.minecraftforge.event.entity.EntityEvent;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;

/** Native entity readers and writers against an inert level allocation. */
public final class NativeProjectileTest {
    private static final String AIRBORNE = "xTile:-1,yTile:-1,zTile:-1,inTile:\"minecraft:air\",shake:0b,inGround:0b";
    private static final String EFFECT = "{Id:1b,Duration:75,Amplifier:1b,Ambient:0b,ShowParticles:1b}";
    private static final String OWNER = "243959e7-ce83-48f8-aef9-ac5cfd2e4bcd";

    public static void main(String[] args) throws Exception {
        RegistryAudit.bootstrap();
        ProjectileFixturePlatform.registerEntityDependencies();
        seedEvents();
        ServerLevel level = allocate(ServerLevel.class);
        ProjectileFixturePlatform.initLevel(level);
        NativeTerrainAudit.verify(level);
        NativeAttackAudit.verify();
        NativeCombatAudit.verify();
        verifyThrownPotion(level);
        verifyArrow(level);
        verifyEmbeddedArrow(level);
        verifyCloud(level);
        verifyCloudParticles(level);
        verifyOrdinaryFireballs(level);
        System.out.println("PASS " + Nexus.VERSION + " native airborne potion, embedded and tipped arrows, and area effect cloud");
    }

    static void seedEvents() {
        // The standalone process does not run Forge's event bytecode transformer.
        new EntityEvent(null).getListenerList();
        new EntityEvent.EntityConstructing(null).getListenerList();
        new EntityEvent.Size(null, Pose.STANDING, EntityDimensions.fixed(1, 1), 0).getListenerList();
        new AttachCapabilitiesEvent<>(Entity.class, null).getListenerList();
    }

    static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
        // The fixture supplies only what the serializer reads, without starting a world or server.
        Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static void verifyOrdinaryFireballs(ServerLevel level) throws Exception {
        String power = "power:[0.125d,-0.03125d,0.0625d]";
        String display = "Item:{id:'minecraft:blaze_powder',Count:1b,tag:{display:{Name:'{\"text\":\"Marked flame\"}'}}}";
        Field strength;
        try {
            strength = LargeFireball.class.getDeclaredField("explosionPower");
        } catch (NoSuchFieldException mappedNameUnavailable) {
            strength = LargeFireball.class.getDeclaredField("f_37197_");
        }
        strength.setAccessible(true);
        WorldObjects.Actor largeSource = legacy("fireball", power + ",ExplosionPower:127," + display);
        largeSource.version = "1.16.5";
        LargeFireball large = (LargeFireball) ProjectileFixturePlatform.project(level, largeSource);
        check(large != null && large.getUUID().toString().equals(largeSource.uuid), "Native large fireball lost its identity");
        CompoundTag saved = TagParser.parseTag(NativeDynamics.capture(large).payload);
        check(strength.getInt(large) == 127 && saved.contains("ExplosionPower", Tag.TAG_BYTE)
                && saved.getByte("ExplosionPower") == 127 && saved.getBoolean("HasBeenShot"),
                "1.16 blast strength or prior launch did not become the exact native state");
        verifyFireballDisplay(large);

        WorldObjects.Actor minimum = legacy("fireball", power + ",ExplosionPower:-128");
        minimum.version = "1.16.5";
        LargeFireball low = (LargeFireball) ProjectileFixturePlatform.project(level, minimum);
        check(low != null, "Native signed minimum fireball was rejected");
        CompoundTag lowSave = TagParser.parseTag(NativeDynamics.capture(low).payload);
        check(strength.getInt(low) == -128 && lowSave.contains("ExplosionPower", Tag.TAG_BYTE)
                && lowSave.getByte("ExplosionPower") == -128, "Native fireball byte lost its sign");
        WorldObjects.Actor overflow = legacy("fireball", power + ",ExplosionPower:128");
        overflow.version = "1.16.5";
        rejectFireball(level, overflow);

        large.setItem(ItemStack.EMPTY);
        WorldObjects.Actor cleared = NativeDynamics.capture(large);
        CompoundTag back = TagParser.parseTag(new ActorNbt(cleared, "1.16.5").input());
        check(back.contains("ExplosionPower", Tag.TAG_INT) && back.getInt("ExplosionPower") == 127 && !back.contains("Item"),
                "Edited render slot restored an older item or changed the returning native INT strength");
        LargeFireball defaultView = (LargeFireball) ProjectileFixturePlatform.project(level, cleared);
        CompoundTag defaultTag = new CompoundTag();
        check(defaultView != null && defaultView.getItem().getItem() == Items.FIRE_CHARGE && defaultView.getItem().getCount() == 1
                && ProjectileFixturePlatform.save(defaultView, defaultTag) && !defaultTag.contains("Item"),
                "Native clear did not restore the implicit singleton Fire Charge");

        // The modern native serializer truncates this live int. Portable capture must still keep it.
        strength.setInt(large, 200);
        WorldObjects.Actor wide = NativeDynamics.capture(large);
        CompoundTag nativeWide = TagParser.parseTag(wide.payload);
        CompoundTag witness = TagParser.parseTag(wide.fireballState);
        CompoundTag wideOld = TagParser.parseTag(new ActorNbt(wide, "1.16.5").input());
        check(nativeWide.contains("ExplosionPower", Tag.TAG_BYTE) && nativeWide.getByte("ExplosionPower") == (byte) 200
                && witness.contains("ExplosionPower", Tag.TAG_INT) && witness.getInt("ExplosionPower") == 200
                && wideOld.contains("ExplosionPower", Tag.TAG_INT) && wideOld.getInt("ExplosionPower") == 200,
                "Native int strength was replaced by its truncated byte instead of getting retained");
        rejectFireball(level, wide);

        WorldObjects.Actor smallSource = legacy("small_fireball", power + "," + display + ",HasBeenShot:0b");
        smallSource.version = "1.18.2".equals(Nexus.VERSION) ? "1.20.1" : "1.18.2";
        SmallFireball small = (SmallFireball) ProjectileFixturePlatform.project(level, smallSource);
        check(small != null, "Native small fireball was rejected");
        verifyFireballDisplay(small);
        CompoundTag smallTag = TagParser.parseTag(NativeDynamics.capture(small).payload);
        check(smallTag.contains("HasBeenShot", Tag.TAG_BYTE) && !smallTag.getBoolean("HasBeenShot")
                && !smallTag.contains("ExplosionPower"), "Unlaunched small fireball acquired an activation or large-only field");

        WorldObjects.Actor older = legacy("fireball", power + ",direction:[0.0d,0.0d,0.0d],life:17,ExplosionPower:5");
        older.fireballState = "{OwnerKnown:1b,Owner:'" + OWNER + "',TicksInAir:31,Life:17}";
        LargeFireball retained = (LargeFireball) ProjectileFixturePlatform.project(level, older);
        check(retained != null, "Verified 1.12 fireball was rejected");
        WorldObjects.Actor recaptured = NativeDynamics.capture(retained);
        CompoundTag ownerTag = TagParser.parseTag(recaptured.payload);
        CompoundTag historical = TagParser.parseTag(recaptured.fireballState);
        CompoundTag legacyTag = TagParser.parseTag(new ActorNbt(recaptured, "1.12.2").input());
        check(ownerTag.getUUID("Owner").toString().equals(OWNER) && ownerTag.getBoolean("LeftOwner")
                && ownerTag.getBoolean("HasBeenShot") && historical.getInt("TicksInAir") == 31
                && historical.getInt("Life") == 17 && legacyTag.contains("life", Tag.TAG_INT)
                && legacyTag.getInt("life") == 17 && !legacyTag.contains("Owner"),
                "Legacy owner/grace evidence or typed inactive life failed its native round trip");
        older.fireballState = null;
        rejectFireball(level, older);
        System.out.println("PASS " + Nexus.VERSION + " native large/small fireball strength, render slot and flight witness");
    }

    private static void verifyFireballDisplay(Fireball fireball) {
        ItemStack item = fireball.getItem();
        check(item.getItem() == Items.BLAZE_POWDER && item.getCount() == 1 && "Marked flame".equals(item.getHoverName().getString())
                && fireball.xPower == .125 && fireball.yPower == -.03125 && fireball.zPower == .0625,
                "Native fireball render item or acceleration changed");
    }

    private static void rejectFireball(ServerLevel level, WorldObjects.Actor actor) throws Exception {
        try {
            check(ProjectileFixturePlatform.project(level, actor) == null, "Unsupported fireball reached native simulation");
        } catch (IOException expected) {
            // Rejected actors retain the original authority payload.
        }
    }

    private static void verifyThrownPotion(ServerLevel level) throws Exception {
        String item = "{id:\"minecraft:lingering_potion\",Count:1b,tag:{Potion:\"minecraft:strong_healing\","
                + "CustomPotionEffects:[" + EFFECT + "]}}";
        WorldObjects.Actor actor = legacy("potion", AIRBORNE + ",ownerName:\"\",Potion:" + item);
        // Runtime capture of modern roots retains the original native item and one portable item view.
        ThrownPotion potion = new ThrownPotion(EntityType.POTION, level);
        CompoundTag saved = read(actor, potion);
        check(potion.getItem().getItem() == Items.LINGERING_POTION
                && PotionUtils.getPotion(potion.getItem()) == Potions.STRONG_HEALING
                && PotionUtils.getCustomEffects(potion.getItem()).get(0).getEffect() == MobEffects.MOVEMENT_SPEED,
                "Thrown potion did not restore the native item, base and custom effect");
        check(!saved.contains("Owner"), "Ownerless legacy potion acquired an owner");
        check(saved.getBoolean("HasBeenShot"), "Imported potion would emit a new shot event");
        WorldObjects.Actor captured = NativeDynamics.capture(potion);
        check(captured != null && captured.item != null && TagParser.parseTag(captured.item)
                .getCompound("tag").getList("CustomPotionEffects", Tag.TAG_COMPOUND)
                .getCompound(0).getString("Id").equals("minecraft:speed"), "Portable potion item was not recaptured");

        WorldObjects.Actor vanilla = legacy("potion", AIRBORNE + ",ownerName:\"\",Potion:{id:\"minecraft:splash_potion\",Count:1b}");
        CompoundTag implicit = read(vanilla, new ThrownPotion(EntityType.POTION, level));
        check(!implicit.contains("Item"), "Exact vanilla splash potion did not use its implicit item");

        CompoundTag corruptTag = saved.copy();
        corruptTag.getCompound("Item").putString("id", ItemTransfer.ID);
        actor.version = Nexus.VERSION;
        actor.payload = corruptTag.toString();
        try {
            read(actor, new ThrownPotion(EntityType.POTION, level));
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("A thrown potion accepted an unavailable-item envelope");
    }

    private static void verifyArrow(ServerLevel level) throws Exception {
        WorldObjects.Actor source = legacy("arrow", AIRBORNE + ",inData:0b,life:0s,pickup:1b,damage:2.0d,crit:1b,"
                + "Potion:\"minecraft:long_swiftness\",Color:7351234,CustomPotionEffects:[" + EFFECT + "]");
        Arrow arrow = new Arrow(EntityType.ARROW, level);
        CompoundTag saved = read(source, arrow);
        check(saved.getBoolean("HasBeenShot"), "Imported arrow would emit a new shot event");
        Method getter = Arrow.class.getDeclaredMethod("getPickupItem");
        getter.setAccessible(true);
        ItemStack pickup = (ItemStack) getter.invoke(arrow);
        check(arrow.isCritArrow() && arrow.getColor() == 7351234 && pickup.getItem() == Items.TIPPED_ARROW
                && PotionUtils.getPotion(pickup) == Potions.LONG_SWIFTNESS
                && PotionUtils.getCustomEffects(pickup).get(0).getEffect() == MobEffects.MOVEMENT_SPEED,
                "Arrow's original potion payload did not reach its native pickup item");
    }

    private static void verifyEmbeddedArrow(ServerLevel level) throws Exception {
        String state = "{Name:\"minecraft:oak_log\",Properties:{axis:\"x\"}}";
        WorldObjects.Actor source=legacy("arrow", "xTile:4,yTile:64,zTile:2,inTile:\"minecraft:log\",inData:4b,"
                + "shake:1b,inGround:1b,life:12s,pickup:1b,damage:2.0d,crit:0b");
        source.payload=source.payload.replace("[0.0d,64.0d,0.0d]", "[3.95d,64.5d,2.5d]");
        source.arrowAnchor=ActorArrowAnchor.witness(ActorArrowAnchor.read(source.payload,source.version),state);
        BlockState oakX=Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS,Direction.Axis.X);
        ActorArrowAnchor.Terrain terrain=terrain(oakX);
        check(terrain.at(source,ActorArrowAnchor.fromWitness(source.arrowAnchor))!=null,"Opaque native cube should be admitted");

        NativeArrowAnchors.Deferred deferred=new NativeArrowAnchors.Deferred();
        check(deferred.project(source,new ChunkKey(0,0),key->null,(actor,cell)->{
            throw new AssertionError("Deferred arrow reached native loader before terrain");
        })==null,"Missing terrain should defer an anchored arrow");

        Arrow arrow=new Arrow(EntityType.ARROW,level);
        CompoundTag untouched=new CompoundTag();
        NativeArrowAnchors.invalidate(arrow);
        check(ProjectileFixturePlatform.save(arrow,untouched) && !untouched.contains("ForgeData"),
                "Retiring a missing witness changed a pristine native arrow");
        CompoundTag saved=read(source,arrow,terrain);
        check(saved.getBoolean("inGround") && saved.getShort("life")==12
                && saved.getCompound("inBlockState").getCompound("Properties").getString("axis").equals("x")
                && arrow.pickup==AbstractArrow.Pickup.ALLOWED,"Native arrow lost its embedded runtime state");
        WorldObjects.Actor recaptured=recapture(arrow,terrain);
        check(recaptured.arrowAnchor!=null && !recaptured.payload.contains(ActorArrowAnchor.MARKER)
                && arrow.getPersistentData().contains(ActorArrowAnchor.MARKER),"Recapture must retain one owned witness");
        ActorNbt back=new ActorNbt(recaptured,"1.12.2",(actor,anchor)->new ActorArrowAnchor.Cell(state,"minecraft:log",17,4));
        CompoundTag old=TagParser.parseTag(back.input());
        check(old.getBoolean("inGround") && old.getInt("xTile")==4 && old.getByte("inData")==4
                && old.getString("inTile").equals("minecraft:log"),"Verified modern embedding did not recover legacy native fields");

        Arrow moved=new Arrow(EntityType.ARROW,level);
        read(source,moved,terrain);
        moved.setPos(3.96D,64.5D,2.5D);
        check(recapture(moved,terrain).arrowAnchor==null,"Displacement inside the collision margin revived a stale anchor");
        Arrow altered=new Arrow(EntityType.ARROW,level);
        read(source,altered,terrain);
        check(recapture(altered,terrain(oakX.setValue(RotatedPillarBlock.AXIS,Direction.Axis.Z))).arrowAnchor==null,
                "Different current block state revived a stale anchor");

        // The standalone fixture invokes the same invalidation callback as the transformed method.
        NativeArrowAnchors.invalidate(arrow);
        Method falling=AbstractArrow.class.getDeclaredMethod("startFalling");
        falling.setAccessible(true);
        falling.invoke(arrow);
        WorldObjects.Actor loose=recapture(arrow,terrain);
        CompoundTag looseSaved=TagParser.parseTag(loose.payload);
        check(loose.arrowAnchor==null && !looseSaved.getBoolean("inGround") && looseSaved.contains("inBlockState"),
                "Native fall should retire the witness even though the old lastState survives in NBT");
        CompoundTag looseLegacy=TagParser.parseTag(new ActorNbt(loose,"1.12.2").input());
        check(!looseLegacy.getBoolean("inGround") && looseLegacy.getInt("xTile")==-1,
                "Detached arrow replayed a stale embedded location");
        arrow.load(saved);
        check(recapture(arrow,terrain).arrowAnchor==null,"Re-embedding at the original location restored a retired witness");

        try {
            read(source,new Arrow(EntityType.ARROW,level),terrain(oakX.setValue(RotatedPillarBlock.AXIS,Direction.Axis.Z)));
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("An arrow was installed in a different native state");
    }

    private static ActorArrowAnchor.Terrain terrain(BlockState state) {
        BlockGetter getter=new BlockGetter() {
            public BlockEntity getBlockEntity(BlockPos pos) { return null; }
            public BlockState getBlockState(BlockPos pos) { return state; }
            public FluidState getFluidState(BlockPos pos) { return state.getFluidState(); }
            public int getHeight() { return 384; }
            public int getMinBuildHeight() { return -64; }
        };
        return (actor,anchor)->NativeArrowAnchors.cell(getter,anchor);
    }

    private static WorldObjects.Actor recapture(Arrow arrow,ActorArrowAnchor.Terrain terrain) throws Exception {
        CompoundTag saved=new CompoundTag();
        check(ProjectileFixturePlatform.save(arrow,saved),"Arrow refused to save");
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.uuid=arrow.getUUID().toString(); actor.version=Nexus.VERSION;
        actor.type="minecraft:arrow"; actor.payload=saved.toString();
        NativeArrowAnchors.capture(actor,arrow,saved,terrain);
        return actor;
    }

    private static void verifyCloud(ServerLevel level) throws Exception {
        UUID owner = UUID.fromString(OWNER);
        WorldObjects.Actor source = legacy("area_effect_cloud", "Age:6,Duration:112,WaitTime:9,ReapplicationDelay:7,"
                + "DurationOnUse:0,RadiusOnUse:0.0f,RadiusPerTick:0.0f,Radius:3.0f,Particle:\"mobSpell\","
                + "ParticleParam1:0,ParticleParam2:0,Color:227211,OwnerUUIDMost:" + owner.getMostSignificantBits()
                + "L,OwnerUUIDLeast:" + owner.getLeastSignificantBits()
                + "L,Potion:\"minecraft:strong_healing\",Effects:[" + EFFECT + "]");
        AreaEffectCloud cloud = new AreaEffectCloud(EntityType.AREA_EFFECT_CLOUD, level);
        CompoundTag saved = read(source, cloud);
        check(cloud.getDuration() == 112 && cloud.getRadius() == 3.0f && cloud.getColor() == 227211
                && cloud.getParticle().writeToString().equals("minecraft:entity_effect")
                && cloud.getPotion() == Potions.STRONG_HEALING
                && owner.equals(saved.getUUID("Owner"))
                && saved.getList("Effects", Tag.TAG_COMPOUND).getCompound(0).getInt("Duration") == 75,
                "Cloud potion, owner, particle or timing did not survive native load");
    }

    private static void verifyCloudParticles(ServerLevel level) throws Exception {
        String[][] direct = {
                {"explode", "poof"}, {"largeexplode", "explosion"},
                {"hugeexplosion", "explosion_emitter"}, {"fireworksSpark", "firework"},
                {"wake", "fishing"}, {"suspended", "underwater"},
                {"townaura", "mycelium"}, {"depthsuspend", "mycelium"},
                {"magicCrit", "enchanted_hit"}, {"largesmoke", "large_smoke"},
                {"spell", "effect"}, {"instantSpell", "instant_effect"},
                {"mobSpell", "entity_effect"}, {"mobSpellAmbient", "ambient_entity_effect"},
                {"witchMagic", "witch"}, {"dripWater", "dripping_water"},
                {"dripLava", "dripping_lava"}, {"angryVillager", "angry_villager"},
                {"happyVillager", "happy_villager"}, {"enchantmenttable", "enchant"},
                {"snowballpoof", "item_snowball"}, {"slime", "item_slime"},
                {"droplet", "rain"}, {"mobappearance", "elder_guardian"},
                {"dragonbreath", "dragon_breath"}, {"endRod", "end_rod"},
                {"damageIndicator", "damage_indicator"}, {"sweepAttack", "sweep_attack"},
                {"totem", "totem_of_undying"}, {"bubble", "bubble"},
                {"splash", "splash"}, {"crit", "crit"},
                {"smoke", "smoke"}, {"note", "note"},
                {"portal", "portal"}, {"flame", "flame"},
                {"lava", "lava"}, {"cloud", "cloud"},
                {"heart", "heart"}, {"barrier", "block_marker minecraft:barrier"},
                {"spit", "spit"}
        };
        for (String[] pair : direct) {
            AreaEffectCloud cloud = legacyParticle(level, pair[0], 0, 0, null);
            check(("minecraft:" + pair[1]).equals(cloud.getParticle().writeToString()), "Wrong native particle for " + pair[0]);
        }

        for (String unsupported : new String[] {"blockdust", "reddust", "take", "footstep", "snowshovel"}) {
            try {
                legacyParticle(level, unsupported, 0, 0, null);
                throw new AssertionError("Unavailable legacy cloud particle was applied: " + unsupported);
            } catch (IOException expected) {
                // No verified target behavior for this legacy particle.
            }
        }

        AreaEffectCloud stickCloud = legacyParticle(level, "iconcrack", 280, 0, "minecraft:item minecraft:stick");
        ParticleOptions item = stickCloud.getParticle();
        check(item instanceof ItemParticleOption option && option.getItem().getItem() == Items.STICK,
                "Legacy item particle did not load the native stick");
        CompoundTag vanillaItem = new CompoundTag();
        check(stickCloud.save(vanillaItem), "Vanilla item cloud did not save");
        String vanillaCommand = Nexus.VERSION.equals("1.18.2") ? "minecraft:item " : "minecraft:item minecraft:stick";
        check(vanillaCommand.equals(vanillaItem.getString("Particle")), "Unexpected native item serialization");
        check("minecraft:item minecraft:stick".equals(TagParser.parseTag(NativeDynamics.capture(stickCloud).payload)
                .getString("Particle")), "Epoch Nexus capture discarded live item identity");
        verifyItemTag(level);
        verifyMissingItemIdentity(level);

        ParticleOptions block = legacyParticle(level, "blockcrack", 5 | 1 << 12, 0,
                "minecraft:block minecraft:spruce_planks").getParticle();
        check(block instanceof BlockParticleOption option && option.getType() == ParticleTypes.BLOCK
                && option.getState() == Blocks.SPRUCE_PLANKS.defaultBlockState(),
                "Packed legacy block particle lost block metadata");

        AreaEffectCloud stairsCloud = legacyParticle(level, "blockcrack", 53, 19,
                "minecraft:block minecraft:oak_stairs[shape=straight,half=bottom,facing=east]");
        ParticleOptions stairs = stairsCloud.getParticle();
        check(stairs instanceof BlockParticleOption && stairs.writeToString().contains("waterlogged=false"),
                "Defaulted target state did not survive equivalent normalized particle formatting");
        check(legacyCloud(stairsCloud).getInt("ParticleParam2") == 19,
                "Native default expansion discarded the retained unused argument");

        ParticleOptions falling = legacyParticle(level, "fallingdust", 12, 0,
                "minecraft:falling_dust minecraft:sand").getParticle();
        check(falling instanceof BlockParticleOption option && option.getType() == ParticleTypes.FALLING_DUST
                && option.getState() == Blocks.SAND.defaultBlockState(), "Legacy falling dust changed family or block");

        String expectedDust = "minecraft:dust 0.50 0.25 0.75 1.50";
        WorldObjects.Actor nativeDust = legacy("area_effect_cloud", cloudFields(expectedDust));
        nativeDust.version = Nexus.VERSION;
        AreaEffectCloud dust = new AreaEffectCloud(EntityType.AREA_EFFECT_CLOUD, level);
        read(nativeDust, dust);
        check(dust.getParticle() instanceof DustParticleOptions options && options.getScale() == 1.5F
                && expectedDust.equals(options.writeToString()), "Native dust color or scale changed");
        assertDormantInLegacy(dust);

        AreaEffectCloud alias = legacyParticle(level, "depthsuspend", 11, 17, null);
        check("minecraft:mycelium".equals(alias.getParticle().writeToString()), "Legacy depth particle changed");
        CompoundTag restored = legacyCloud(alias);
        check("depthsuspend".equals(restored.getString("Particle")) && restored.getInt("ParticleParam1") == 11
                && restored.getInt("ParticleParam2") == 17, "Unedited source alias or parameters were lost");
        alias.setParticle(ParticleTypes.FLAME);
        CompoundTag edited = legacyCloud(alias);
        check("flame".equals(edited.getString("Particle")) && edited.getInt("ParticleParam1") == 0
                && edited.getInt("ParticleParam2") == 0, "Source alias or options overrode a live particle edit");
    }

    private static AreaEffectCloud legacyParticle(ServerLevel level, String type, int parameter1, int parameter2,
            String portable) throws Exception {
        WorldObjects.Actor source = legacy("area_effect_cloud", cloudFields(type)
                + ",ParticleParam1:" + parameter1 + ",ParticleParam2:" + parameter2);
        source.particle = portable;
        AreaEffectCloud cloud = new AreaEffectCloud(EntityType.AREA_EFFECT_CLOUD, level);
        read(source, cloud);
        return cloud;
    }

    private static CompoundTag legacyCloud(AreaEffectCloud cloud) throws Exception {
        return TagParser.parseTag(new ActorNbt(NativeDynamics.capture(cloud), "1.12.2").input());
    }

    private static void assertDormantInLegacy(AreaEffectCloud cloud) throws Exception {
        try {
            legacyCloud(cloud);
        } catch (IOException unsupported) {
            return;
        }
        throw new AssertionError("Fixed modern dust was projected to version without that option");
    }

    private static void verifyItemTag(ServerLevel level) throws Exception {
        WorldObjects.Actor tagged = legacy("area_effect_cloud",
                cloudFields("minecraft:item minecraft:stick{display:{Name:'{\"text\":\"Stick with spaces\"}'}}"));
        tagged.version = Nexus.VERSION;
        AreaEffectCloud cloud = new AreaEffectCloud(EntityType.AREA_EFFECT_CLOUD, level);
        read(tagged, cloud);
        WorldObjects.Actor captured = NativeDynamics.capture(cloud);
        AreaEffectCloud reloaded = new AreaEffectCloud(EntityType.AREA_EFFECT_CLOUD, level);
        read(captured, reloaded);
        check(reloaded.getParticle() instanceof ItemParticleOption item
                && "Stick with spaces".equals(item.getItem().getHoverName().getString()), "Item particle tag changed");
    }

    private static void verifyMissingItemIdentity(ServerLevel level) throws Exception {
        WorldObjects.Actor broken = legacy("area_effect_cloud", cloudFields("minecraft:item "));
        broken.version = "1.18.2";
        AreaEffectCloud cloud = new AreaEffectCloud(EntityType.AREA_EFFECT_CLOUD, level);
        try {
            read(broken, cloud);
        } catch (AssertionError rejected) {
            check(rejected.getMessage().contains("native entity lost fields"), "Unexpected item option verification error");
            return;
        }
        throw new AssertionError("Historical item particle without a registry identity was activated");
    }

    private static String cloudFields(String particle) {
        return "Age:6,Duration:112,WaitTime:9,ReapplicationDelay:7,DurationOnUse:0,RadiusOnUse:0.0f,"
                + "RadiusPerTick:0.0f,Radius:3.0f,Particle:" + SnbtFields.quote(particle);
    }

    private static CompoundTag read(WorldObjects.Actor actor, Entity entity) throws Exception {
        return read(actor,entity,null);
    }

    private static CompoundTag read(WorldObjects.Actor actor, Entity entity, ActorArrowAnchor.Terrain terrain) throws Exception {
        ActorNbt view = new ActorNbt(actor, Nexus.VERSION, terrain);
        CompoundTag expected = TagParser.parseTag(view.input());
        boolean potion = NativeProjectileItems.thrownPotion(actor);
        if (potion) NativeProjectileItems.apply(actor, view, expected);
        expected.remove("UUIDMost");
        expected.remove("UUIDLeast");
        expected.putUUID("UUID", UUID.fromString(actor.uuid));
        entity.load(expected);
        CompoundTag saved = new CompoundTag();
        check(ProjectileFixturePlatform.save(entity, saved), "Native entity refused to save its fixture");
        if (potion) NativeProjectileItems.verify(entity, expected);
        NativeDynamics.verifyCloudParticle(view, entity, expected, saved);
        if (!Nexus.preservesNbt(expected, saved)) {
            CompoundTag required = TagParser.parseTag(view.expected(expected.toString(), saved.toString()));
            check(Nexus.preservesNbt(required, saved), actor.type + " native entity lost fields: " + required + " -> " + saved);
        }
        NativeArrowAnchors.install(view,entity,expected,saved);
        String retained = view.remainder();
        if (retained != null) entity.getPersistentData().putString(ActorNbt.CARRY, retained);
        return saved;
    }

    private static WorldObjects.Actor legacy(String type, String fields) {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.uuid = UUID.randomUUID().toString();
        actor.version = "1.12.2";
        actor.type = "minecraft:" + type;
        actor.payload = "{id:\"" + actor.type + "\",Pos:[0.0d,64.0d,0.0d],Motion:[0.0d,0.0d,0.0d],"
                + "Rotation:[0.0f,0.0f]," + fields + "}";
        return actor;
    }
}
