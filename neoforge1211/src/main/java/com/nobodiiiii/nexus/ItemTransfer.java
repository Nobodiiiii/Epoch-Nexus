package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.LegacyItemVariants;
import com.nobodiiiii.nexus.bridge.PortableItem;
import java.util.Set;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;

/** Component patches, including removals, are decoded only by the originating game.
 * The shared transport always owns Count and Slot independently of any sealed data. */
public final class ItemTransfer {
  private ItemTransfer() {}
  static final String ID = ModIdentity.STORED_ITEM;
  static final ItemIcons<ItemStack> ICONS = new ItemIcons<>(Nexus.VERSION);
  private static final String SOURCE = LegacyItemVariants.SOURCE_VERSION;
  private static final String PATCH = "NexusComponents";
  private static final Set<String> NATIVE_FIELDS = Set.of("id", "count", "Slot", "components");
  private static final Set<String> PORTABLE_FIELDS = Set.of("id", "Count", "Slot", "tag");
  private static final Set<String> SIMPLE_PATCH = Set.of("minecraft:damage", "minecraft:repair_cost");
  private static final Set<String> SIMPLE_TAG = Set.of("Damage", "RepairCost");
  private static final Set<String> FIELDS = Set.of("id", "Count", "Slot", SOURCE, PATCH);
  record Destination(Level level, HolderLookup.Provider registries) {}

  static Destination destination(Level level) {
    return new Destination(level, level == null ? ModernPlatform.registries() : level.registryAccess());
  }

  static boolean requiresPlacementValidation(CompoundTag item) {
    return item.contains("components") || item.contains(PATCH) || ID.equals(item.getString("id"));
  }

  /** Check the live patch as well as the encoded form. Transient components are not
   * encoded by the persistent codec and must prevent a destructive handoff. */
  public static CompoundTag portable(ItemStack stack) {
    try { return ModernItems.original(captureStack(stack,destination(null))); }
    catch (IllegalArgumentException bad) { throw bad; }
    catch (Exception invalid) { throw new IllegalArgumentException("Invalid stack",invalid); }
  }

  static PortableItem captureStack(ItemStack stack, Destination context) throws Exception {
    var registries=context.registries();
    var saved = (CompoundTag) stack.save(registries);
    var decoded = parse(saved, registries);
    if (!ItemStack.matches(stack, decoded) || !stack.getComponentsPatch().equals(decoded.getComponentsPatch()))
      throw new IllegalArgumentException("Cannot persist all components of " + stack.getItem());
    return captureTag(saved);
  }

  private static ItemStack parse(CompoundTag tag, HolderLookup.Provider registries) {
    var stack = ItemStack.CODEC.parse(registries.createSerializationContext(NbtOps.INSTANCE), tag).getOrThrow(IllegalArgumentException::new);
    if (!tag.equals(stack.save(registries))) throw new IllegalArgumentException("Native stack lost data");
    return stack;
  }

  static CompoundTag original(CompoundTag source) throws Exception {
    return ModernItems.original(captureTag(source));
  }

  static PortableItem captureTag(CompoundTag source) throws Exception {
    if (source.contains("Count")) return ModernItems.read(source);
    if (!source.contains("count", Tag.TAG_INT) || source.getInt("count") < 1 || source.getInt("count") > 99
        || !NATIVE_FIELDS.containsAll(source.getAllKeys())
        || source.contains("components") && !source.contains("components", Tag.TAG_COMPOUND))
      throw new IllegalArgumentException("Invalid native stack");
    var result = new CompoundTag();
    result.putString("id", source.getString("id"));
    result.putByte("Count", (byte)source.getInt("count"));
    if (source.contains("Slot")) result.put("Slot", source.get("Slot").copy());
    if (source.contains("Slot") && !source.contains("Slot", Tag.TAG_BYTE)) throw new IllegalArgumentException("Invalid slot");
    var patch = source.getCompound("components");
    if (ID.equals(result.getString("id"))) {
      if (!patch.contains("minecraft:custom_data", Tag.TAG_COMPOUND)
          || !Set.of("minecraft:custom_data","minecraft:max_stack_size").containsAll(patch.getAllKeys()))
        throw new IllegalArgumentException("Sealed item has additional components");
      result.put("tag", patch.getCompound("minecraft:custom_data").copy());
      var item=ModernItems.read(result);
      if (patch.contains("minecraft:max_stack_size")
          ? !patch.contains("minecraft:max_stack_size",Tag.TAG_INT) || patch.getInt("minecraft:max_stack_size")!=item.limit()
          : item.limit()!=0 && item.limit()!=64)
        throw new IllegalArgumentException("Sealed item stack limit changed");
      return item;
    }
    if (source.getString("id").startsWith("minecraft:") && SIMPLE_PATCH.containsAll(patch.getAllKeys())) {
      // Older loaders persist an explicit zero on undamaged tools. Keep that identity
      // in resource transactions even when a zero is implicit in the native prototype.
      var item = BuiltInRegistries.ITEM.get(ResourceLocation.parse(source.getString("id")));
      var legacy = new CompoundTag();
      if (patch.contains("minecraft:damage") || item.components().has(DataComponents.DAMAGE))
        legacy.putInt("Damage", patch.getInt("minecraft:damage"));
      if (patch.contains("minecraft:repair_cost")) legacy.putInt("RepairCost", patch.getInt("minecraft:repair_cost"));
      if (!legacy.isEmpty()) result.put("tag", legacy);
    } else if (!patch.isEmpty() || !ItemIdentity.sharedRegistryName(result.getString("id"))) {
      result.putString(SOURCE, Nexus.VERSION);
      if (!patch.isEmpty()) {
        if (!TagParser.parseTag(patch.toString()).equals(patch))
          throw new IllegalArgumentException("Component patch cannot round-trip through transport NBT");
        result.put(PATCH, patch.copy());
      }
    }
    return ModernItems.read(result);
  }

  static CompoundTag decode(CompoundTag source) throws Exception {
    return decode(source, destination(null));
  }

  static CompoundTag decode(CompoundTag source, Destination destination) throws Exception {
    return ModernItems.project(source, destination).value();
  }

  static CompoundTag nativeView(CompoundTag canonical, Destination destination) throws Exception {
    int count = canonical.getByte("Count");
    if (count > 99) throw new IllegalArgumentException("Stack exceeds native codec count limit");
    var key = ResourceLocation.tryParse(canonical.getString("id"));
    boolean own = Nexus.VERSION.equals(canonical.getString(SOURCE));
    if (key != null && key.getNamespace().equals("minecraft") && BuiltInRegistries.ITEM.containsKey(key)
        && PORTABLE_FIELDS.containsAll(canonical.getAllKeys()) && canonical.contains("tag", Tag.TAG_COMPOUND)) {
      var tag = canonical.getCompound("tag");
      var local = new ItemStack(BuiltInRegistries.ITEM.get(key), count);
      if (SIMPLE_TAG.containsAll(tag.getAllKeys()) && ForgeWorldAdapter.itemEnabled(local, destination.level())
          && (!tag.contains("Damage") || tag.contains("Damage", Tag.TAG_INT) && local.isDamageableItem()
              && tag.getInt("Damage") >= 0 && tag.getInt("Damage") <= local.getMaxDamage())
          && (!tag.contains("RepairCost") || tag.contains("RepairCost", Tag.TAG_INT) && tag.getInt("RepairCost") >= 0)) {
        if (tag.contains("Damage")) local.set(DataComponents.DAMAGE, tag.getInt("Damage"));
        if (tag.contains("RepairCost")) local.set(DataComponents.REPAIR_COST, tag.getInt("RepairCost"));
        var nativeTag = (CompoundTag)local.save(destination.registries());
        parse(nativeTag, destination.registries());
        if (canonical.contains("Slot")) nativeTag.putByte("Slot", canonical.getByte("Slot"));
        return nativeTag;
      }
    }
    if (key != null && BuiltInRegistries.ITEM.containsKey(key)
        && FIELDS.containsAll(canonical.getAllKeys()) && (own || !canonical.contains(SOURCE) && !canonical.contains(PATCH))) {
      var nativeTag = new CompoundTag();
      nativeTag.putString("id", key.toString());
      nativeTag.putInt("count", count);
      if (canonical.contains(PATCH)) nativeTag.put("components", canonical.get(PATCH).copy());
      var stack = parse(nativeTag, destination.registries());
      if (ForgeWorldAdapter.itemEnabled(stack, destination.level())) {
        if (canonical.contains("Slot")) nativeTag.putByte("Slot", canonical.getByte("Slot"));
        return nativeTag;
      }
    }
    return null;
  }

  static CompoundTag sealedView(PortableItem item, Destination destination) throws Exception {
    if (item.limit()>99) throw new IllegalArgumentException("Stack limit exceeds the component codec range");
    var envelope=ModernItems.tag(item.sealed());
    var sealed=new ItemStack(Nexus.UNAVAILABLE_ITEM.get(),item.count());
    sealed.set(DataComponents.CUSTOM_DATA,CustomData.of(envelope.getCompound("tag")));
    if (item.limit()!=0 && item.limit()!=64) sealed.set(DataComponents.MAX_STACK_SIZE,item.limit());
    var nativeTag=(CompoundTag)sealed.save(destination.registries());
    parse(nativeTag,destination.registries());
    if (item.slot()!=null) nativeTag.putByte("Slot", item.slot().byteValue());
    return nativeTag;
  }

  static ListTag capture(net.minecraft.world.Container inventory, HolderLookup.Provider registries, boolean player) {
    return ModernItems.inventory(inventory,new Destination(null,registries),player);
  }

  static String inventory(net.minecraft.world.entity.player.Inventory inventory) {
    return capture(inventory,inventory.player.registryAccess(),true).toString();
  }

  static ListTag decodeList(ListTag source, Destination destination) throws Exception {
    return ModernItems.decodeList(source,destination);
  }
}
