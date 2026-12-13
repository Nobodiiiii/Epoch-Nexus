package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ArchaeologyPayloads;
import com.nobodiiiii.nexus.bridge.BookMetadata;
import com.nobodiiiii.nexus.bridge.ItemMetadata;
import com.nobodiiiii.nexus.bridge.LegacyItemVariants;
import com.nobodiiiii.nexus.bridge.MapStackIds;
import com.nobodiiiii.nexus.bridge.NbtStringParts;
import com.nobodiiiii.nexus.bridge.PotionMetadata;
import com.nobodiiiii.nexus.bridge.ShulkerPayloads;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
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
final class ItemTransfer {
  static final String ID = ModIdentity.STORED_ITEM;
  static final String PAYLOAD = "NexusUnavailableItem";
  static final String PAYLOAD_PARTS = "NexusUnavailableItemParts";
  private static final Pattern ITEM_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
  record Destination(Level level, Predicate<ResourceLocation> registeredLoot) {}
  private static final Destination DETACHED = new Destination(null, id -> false);

  static Destination destination(Level level) {
    return level == null ? DETACHED : new Destination(level,
        id -> level.getServer() != null && NativeStates.hasLootTable(level.getServer(), id));
  }

  static boolean requiresPlacementValidation(CompoundTag item) {
    String id = item.getString("id");
    if (ID.equals(id)) id = item.getCompound("tag").getString("NexusOriginalId");
    return ShulkerPayloads.isBox(id) || ArchaeologyPayloads.isBlockItem(id);
  }

  static CompoundTag original(CompoundTag source) throws Exception {
    return original(source, true);
  }

  private static CompoundTag original(CompoundTag source, boolean allowShulker) throws Exception {
    validate(source);
    CompoundTag item = ID.equals(source.getString("id")) ? unwrap(source) : source.copy();
    if (!allowShulker && ShulkerPayloads.isBox(item.getString("id")))
      throw new IllegalArgumentException("A shulker box cannot contain another shulker box");
    return canonicalMetadata(item);
  }

  private static CompoundTag unwrap(CompoundTag source) throws Exception {
    CompoundTag tag = source.getCompound("tag");
    if (tag.getInt("NexusItemFormat") != 1)
      throw new IllegalArgumentException("Invalid Epoch Nexus item envelope");
    CompoundTag result = TagParser.parseTag(envelopePayload(tag));
    if (ID.equals(result.getString("id")) || result.contains("Count") || result.contains("Slot"))
      throw new IllegalArgumentException("Invalid nested Epoch Nexus item envelope");
    result.putByte("Count", source.getByte("Count"));
    if (source.contains("Slot")) result.putByte("Slot", source.getByte("Slot"));
    validate(result);
    return result;
  }

  private static String envelopePayload(CompoundTag tag) {
    if (!tag.contains(PAYLOAD_PARTS) && tag.contains(PAYLOAD, Tag.TAG_STRING)) return tag.getString(PAYLOAD);
    ListTag encoded = tag.getList(PAYLOAD_PARTS, Tag.TAG_STRING);
    if (tag.contains(PAYLOAD) || encoded.size() < 2)
      throw new IllegalArgumentException("Invalid Epoch Nexus item envelope payload");
    List<String> parts = new ArrayList<>(encoded.size());
    for (int index = 0; index < encoded.size(); index++) parts.add(encoded.getString(index));
    return NbtStringParts.join(parts);
  }

  private static void validate(CompoundTag item) {
    if (!item.contains("id", 8) || !ITEM_ID.matcher(item.getString("id")).matches()
        || "minecraft:air".equals(item.getString("id"))
        || !item.contains("Count", 1) || item.getByte("Count") <= 0
        || (item.contains("Slot") && !item.contains("Slot", 1)))
      throw new IllegalArgumentException("Invalid carried item ID, count or slot");
  }

  static CompoundTag decode(CompoundTag source) throws Exception {
    return decode(source, DETACHED);
  }

  static CompoundTag decode(CompoundTag source, Destination destination) throws Exception {
    return projectItem(original(source), destination, false);
  }

  private static CompoundTag projectItem(CompoundTag canonical, Destination destination, boolean checkFeature) throws Exception {
    try {
      CompoundTag item = nativeItem(canonical, destination);
      if (checkFeature && !NativeStates.itemEnabled(ItemStack.of(item), destination.level()))
        throw new IllegalArgumentException("Item is disabled by destination feature flags");
      return item;
    } catch (IllegalArgumentException unavailable) {
      // Count and Slot belong to the live stack, never to its immutable payload.
      // Splitting, moving or discarding the envelope must not duplicate the original.
      CompoundTag payload = canonical.copy();
      payload.remove("Count");
      payload.remove("Slot");
      CompoundTag tag = new CompoundTag();
      tag.putInt("NexusItemFormat", 1);
      List<String> parts = NbtStringParts.split(payload.toString());
      if (parts.size() == 1) {
        tag.putString(PAYLOAD, parts.get(0));
      } else {
        ListTag encoded = new ListTag();
        for (String part : parts) encoded.add(StringTag.valueOf(part));
        tag.put(PAYLOAD_PARTS, encoded);
      }
      tag.putString("NexusOriginalId", canonical.getString("id"));
      CompoundTag envelope = new CompoundTag();
      envelope.putString("id", ID);
      envelope.putByte("Count", canonical.getByte("Count"));
      if (canonical.contains("Slot")) envelope.putByte("Slot", canonical.getByte("Slot"));
      envelope.put("tag", tag);
      return nativeItem(envelope, destination);
    }
  }

  static CompoundTag nativeItem(CompoundTag source) throws Exception {
    return nativeItem(source, DETACHED);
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
    ListTag result = new ListTag();
    for (int n = 0; n < source.size(); n++) {
      if (!(source.get(n) instanceof CompoundTag))
        throw new IllegalArgumentException("Inventory entries must be compounds");
      result.add(decode(source.getCompound(n), destination));
    }
    return result;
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
      validate(item);
      CompoundTag portable = shulkerInterior || ID.equals(item.getString("id"))
          ? original(item, !shulkerInterior) : canonicalMetadata(item);
      slots[slot] = portable;
      changed |= portable != item || slot < previous;
      previous = slot;
    }
    if (changed) {
      ListTag canonical = new ListTag();
      for (CompoundTag item : slots) if (item != null) canonical.add(item);
      tag.put("Items", canonical);
    }
  }

  static CompoundTag decodeContainerItems(CompoundTag canonical) throws Exception {
    return decodeContainerItems(canonical, DETACHED);
  }

  static CompoundTag decodeContainerItems(CompoundTag canonical, Destination destination) throws Exception {
    return decodeContainerItems(canonical, destination, false);
  }

  static CompoundTag decodeContainerItems(CompoundTag canonical, Destination destination, boolean checkFeature) throws Exception {
    if (!canonical.contains("Items")) return canonical.copy();
    ListTag projected = new ListTag();
    for (Tag item : canonical.getList("Items", Tag.TAG_COMPOUND))
      projected.add(projectItem((CompoundTag) item, destination, checkFeature));
    CompoundTag tag = canonical.copy();
    tag.put("Items", projected);
    return tag;
  }
}
