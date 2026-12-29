package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ArchaeologyPayloads;
import com.nobodiiiii.nexus.bridge.BookMetadata;
import com.nobodiiiii.nexus.bridge.ItemMetadata;
import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.LegacyItemVariants;
import com.nobodiiiii.nexus.bridge.MapStackIds;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.bridge.PotionMetadata;
import com.nobodiiiii.nexus.bridge.ShulkerPayloads;
import java.util.function.Predicate;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.WritableBookItem;
import net.minecraft.world.item.WrittenBookItem;
import net.minecraft.world.level.Level;
import net.minecraftforge.registries.ForgeRegistries;

/** Lossless transport for carried items that this registry cannot represent. */
public final class ItemTransfer {
  private ItemTransfer() {}

  static final String ID = ModIdentity.STORED_ITEM;
  static final ItemIcons<ItemStack> ICONS = new ItemIcons<>(Nexus.VERSION);
  static final String PAYLOAD = PortableItem.PAYLOAD;
  static final String PAYLOAD_PARTS = PortableItem.PARTS;
  record Destination(Level level, Predicate<ResourceLocation> registeredLoot) {}
  private static final Destination DETACHED = new Destination(null, id -> false);

  static Destination destination(Level level) {
    return level == null ? DETACHED : new Destination(level,
        id -> level.getServer() != null && ForgeWorldAdapter.hasLootTable(level.getServer(), id));
  }

  static boolean requiresPlacementValidation(CompoundTag item) {
    String id = item.getString("id");
    if (ID.equals(id)) id = item.getCompound("tag").getString("NexusOriginalId");
    return ShulkerPayloads.isBox(id) || ArchaeologyPayloads.isBlockItem(id);
  }

  static PortableItem captureTag(CompoundTag source) throws Exception {
    // Sealed data is already portable. Do not interpret its private tags in this registry.
    return ModernItems.read(ID.equals(source.getString("id")) ? source : canonicalMetadata(source));
  }

  static PortableItem captureStack(ItemStack stack, Destination context) throws Exception {
    return captureTag(stack.save(new CompoundTag()));
  }

  static CompoundTag original(CompoundTag source) throws Exception {
    return ModernItems.original(captureTag(source));
  }

  static CompoundTag decode(CompoundTag source) throws Exception {
    return decode(source, DETACHED);
  }

  static CompoundTag decode(CompoundTag source, Destination destination) throws Exception {
    return ModernItems.project(source, destination).value();
  }

  static String inventory(net.minecraft.world.entity.player.Inventory inventory) {
    return ModernItems.inventory(inventory, DETACHED, true).toString();
  }

  static CompoundTag nativeView(CompoundTag canonical, Destination destination) throws Exception {
    try {
      CompoundTag item = nativeItem(canonical, destination);
      return ForgeWorldAdapter.itemEnabled(ItemStack.of(item.copy()), destination.level()) ? item : null;
    } catch (IllegalArgumentException unavailable) {
      return null;
    }
  }

  static CompoundTag sealedView(PortableItem item, Destination destination) throws Exception {
    return nativeItem(ModernItems.tag(item.sealed()), destination);
  }

  private static CompoundTag nativeItem(CompoundTag source, Destination destination) throws Exception {
    if (source.contains(LegacyItemVariants.SOURCE_VERSION))
      throw new IllegalArgumentException("Legacy stack requires its original version");
    if (MapStackIds.ID.equals(source.getString("id"))) MapStackIds.validateModern(source.toString());
    CompoundTag projected = ID.equals(source.getString("id")) ? source : projectMetadata(source);
    if (ShulkerPayloads.isBox(source.getString("id"))) {
      try {
        projected = NativeShulker.projectItem(projected, destination);
      } catch (Exception incompatible) {
        throw new IllegalArgumentException("Shulker box cannot be placed without losing its payload", incompatible);
      }
    }
    if (ArchaeologyPayloads.isBlockItem(source.getString("id"))) {
      try {
        projected = NativeArchaeology.projectItem(projected, destination);
      } catch (Exception incompatible) {
        throw new IllegalArgumentException("Archaeology block item cannot be placed without losing its payload", incompatible);
      }
    }
    CompoundTag expected = projected.copy();
    expected.remove("Slot");
    ItemStack stack = ItemStack.of(expected.copy());
    if (stack.isEmpty()) throw new IllegalArgumentException("Item cannot load: " + source.getString("id"));
    verifyNativeMetadata(stack);
    if (PotionMetadata.isPotion(source.getString("id"))) PotionItemTransfer.verify(stack);
    if (!Nexus.preservesNbt(expected, stack.save(new CompoundTag())))
      throw new IllegalArgumentException("Item cannot roundtrip: " + source.getString("id"));
    return projected.copy();
  }

  private static boolean hasMetadata(CompoundTag tag) {
    return tag.getAllKeys().stream().anyMatch(ItemMetadata::handles);
  }

  private static CompoundTag canonicalMetadata(CompoundTag item) throws Exception {
    if (item.contains(LegacyItemVariants.SOURCE_VERSION)) return item;
    if (ShulkerPayloads.isBox(item.getString("id"))) {
      try {
        return canonicalOrdinaryMetadata(NativeShulker.captureItem(item));
      } catch (Exception malformed) {
        // Carry malformed or disallowed interiors in the outer item without opening them.
        return item;
      }
    }
    return canonicalOrdinaryMetadata(item);
  }

  private static CompoundTag canonicalOrdinaryMetadata(CompoundTag item) throws Exception {
    CompoundTag tag = item.getCompound("tag");
    boolean potion = PotionMetadata.isPotion(item.getString("id")) && item.contains("tag", Tag.TAG_COMPOUND);
    boolean book = BookMetadata.isBook(item.getString("id"));
    if (!potion && !book && !hasMetadata(tag)) return item;
    String encoded = tag.toString();
    if (hasMetadata(tag)) encoded = ItemMetadata.canonicalize(encoded);
    if (potion) encoded = PotionMetadata.canonicalize(encoded);
    if (book) encoded = BookMetadata.canonicalize(item.getString("id"), encoded);
    return withMetadata(item, tag, encoded);
  }

  private static CompoundTag projectMetadata(CompoundTag item) throws Exception {
    CompoundTag tag = item.getCompound("tag");
    boolean potion = PotionMetadata.isPotion(item.getString("id")) && item.contains("tag", Tag.TAG_COMPOUND);
    boolean book = BookMetadata.isBook(item.getString("id"));
    boolean shulker = ShulkerPayloads.isBox(item.getString("id")) && item.contains("tag", Tag.TAG_COMPOUND);
    if (!potion && !book && !shulker && !hasMetadata(tag)) return item;
    String encoded = tag.toString();
    if (shulker) {
      try {
        encoded = ShulkerPayloads.projectItem(encoded, Nexus.VERSION);
      } catch (Exception malformed) {
        throw new IllegalArgumentException("Unrepresentable shulker item tag", malformed);
      }
    }
    if (hasMetadata(tag)) encoded = ItemMetadata.project(encoded, Nexus.VERSION, item.getString("id"),
        block -> ForgeRegistries.BLOCKS.containsKey(new ResourceLocation(block)),
        attribute -> ForgeRegistries.ATTRIBUTES.containsKey(new ResourceLocation(attribute)));
    if (potion) encoded = PotionMetadata.project(encoded, Nexus.VERSION);
    if (book) encoded = BookMetadata.project(item.getString("id"), encoded, Nexus.VERSION);
    return withMetadata(item, tag, encoded);
  }

  private static CompoundTag withMetadata(CompoundTag item, CompoundTag prior, String encoded) throws Exception {
    if (encoded.equals(prior.toString())) return item;
    CompoundTag changed = TagParser.parseTag(encoded);
    if (prior.equals(changed)) return item;
    CompoundTag result = item.copy();
    result.put("tag", changed);
    return result;
  }

  private static void verifyNativeMetadata(ItemStack stack) {
    CompoundTag tag = stack.getTag();
    if (stack.is(Items.WRITTEN_BOOK)) {
      if (!WrittenBookItem.makeSureTagIsValid(tag)) throw new IllegalArgumentException("Native written book rejected its metadata");
      for (Tag page : tag.getList("pages", Tag.TAG_STRING)) verifyBookPage(page.getAsString());
      CompoundTag filtered = tag.getCompound("filtered_pages");
      for (String page : filtered.getAllKeys()) verifyBookPage(filtered.getString(page));
    } else if (stack.is(Items.WRITABLE_BOOK) && tag != null && tag.contains("pages") && !WritableBookItem.makeSureTagIsValid(tag)) {
      throw new IllegalArgumentException("Native writable book rejected its pages");
    }
    if (tag == null) return;
    CompoundTag display = tag.getCompound("display");
    if (display.contains("Name", Tag.TAG_STRING)) {
      stack.getHoverName();
      if (!stack.hasCustomHoverName()) throw new IllegalArgumentException("Native item rejected its name");
    }
    for (Tag line : display.getList("Lore", Tag.TAG_STRING)) {
      try {
        if (Component.Serializer.fromJson(line.getAsString()) != null) continue;
      } catch (RuntimeException invalid) {
        throw new IllegalArgumentException("Native item rejected its lore", invalid);
      }
      throw new IllegalArgumentException("Native item rejected its lore");
    }
    verifyEnchantments(tag, "Enchantments");
    verifyEnchantments(tag, "StoredEnchantments");
  }

  private static void verifyBookPage(String page) {
    try {
      if (Component.Serializer.fromJson(page) != null) return;
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("Native written book rejected a page", invalid);
    }
    throw new IllegalArgumentException("Native written book rejected a page");
  }

  private static void verifyEnchantments(CompoundTag tag, String key) {
    for (Tag entry : tag.getList(key, Tag.TAG_COMPOUND)) {
      ResourceLocation id = ResourceLocation.tryParse(((CompoundTag) entry).getString("id"));
      if (id == null || !ForgeRegistries.ENCHANTMENTS.containsKey(id))
        throw new IllegalArgumentException("Unregistered item enchantment: " + id);
    }
  }

  static ListTag decodeList(ListTag source) throws Exception {
    return decodeList(source, DETACHED);
  }

  static ListTag decodeList(ListTag source, Destination destination) throws Exception {
    return ModernItems.decodeList(source, destination);
  }

  /** Unwrap live stacks in slot order, committing the new list only after every entry passes. */
  static void normalizeContainerItems(CompoundTag tag, int capacity) throws Exception {
    normalizeContainerItems(tag, capacity, false);
  }

  static void normalizeContainerItems(CompoundTag tag, int capacity, boolean shulkerInterior) throws Exception {
    Tag raw = tag.get("Items");
    if (raw == null) return;
    if (!(raw instanceof ListTag)) throw new IllegalArgumentException("Container Items must be a list");
    ListTag items = (ListTag) raw;
    if (items.getElementType() != Tag.TAG_END && items.getElementType() != Tag.TAG_COMPOUND)
      throw new IllegalArgumentException("Container item entries must be compounds");
    CompoundTag[] slots = new CompoundTag[capacity];
    boolean changed = false;
    int previous = -1;
    for (Tag entry : items) {
      if (!(entry instanceof CompoundTag)) throw new IllegalArgumentException("Container item entries must be compounds");
      CompoundTag item = (CompoundTag) entry;
      int slot = item.getByte("Slot");
      if (!item.contains("Slot", Tag.TAG_BYTE) || slot < 0 || slot >= slots.length || slots[slot] != null)
        throw new IllegalArgumentException("Invalid or duplicate container slot");
      var captured = captureTag(item);
      if (shulkerInterior && ShulkerPayloads.isBox(captured.identity().id()))
        throw new IllegalArgumentException("A shulker box cannot contain another shulker box");
      CompoundTag portable = ModernItems.original(captured);
      // Items embedded in containers have no live ItemStack at the transfer boundary.
      // Keep the stack limit across later splits without making a texture part of the parent item.
      int limit = captured.limit();
      if (limit == 0 && !item.contains(LegacyItemVariants.SOURCE_VERSION) && !ID.equals(item.getString("id"))) {
        var key = ResourceLocation.tryParse(item.getString("id"));
        if (key != null && ForgeRegistries.ITEMS.containsKey(key)) {
          var local = ItemStack.of(item.copy());
          if (!local.isEmpty()) limit = local.getMaxStackSize();
        }
      }
      if (limit != 0 && limit != 64) portable.putInt(PortableItem.LIMIT, limit);
      slots[slot] = portable;
      changed |= !portable.equals(item) || slot < previous;
      previous = slot;
    }
    if (changed) {
      ListTag canonical = new ListTag();
      for (CompoundTag item : slots) if (item != null) canonical.add(item);
      tag.put("Items", canonical);
    }
  }

  static CompoundTag decodeContainerItems(CompoundTag canonical, Destination destination) throws Exception {
    return decodeContainerItems(canonical,destination,false);
  }

  static CompoundTag decodeContainerItems(CompoundTag canonical, Destination destination, boolean requireNative) throws Exception {
    if (!canonical.contains("Items")) return canonical.copy();
    ListTag projected = ModernItems.decodeList(canonical.getList("Items",Tag.TAG_COMPOUND),destination,requireNative);
    CompoundTag tag = canonical.copy();
    tag.put("Items", projected);
    return tag;
  }
}
