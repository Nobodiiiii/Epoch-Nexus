package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.CommonItemMetadataFixture;
import com.nobodiiiii.nexus.bridge.ItemMetadata;
import com.nobodiiiii.nexus.bridge.MapStackFixture;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraftforge.registries.ForgeRegistries;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;

public final class ItemMetadataTest {
    private static final String SWIFT_SNEAK = "minecraft:swift_sneak";

    public static void main(String[] args) throws Exception {
        RegistryAudit.bootstrap();
        UnknownNbtPlatform.registerUnavailableItem();
        capturedEnchantments();
        legacyText();
        versionOnlyEnchantment();
        opaqueMetadata();
        CommonItemMetadataFixture.verify(Nexus.VERSION, ItemMetadataTest::nativeCommonMetadata);
        MapStackFixture.verify(Nexus.VERSION, source -> {
            ItemStack stack = ItemStack.of(ItemTransfer.decode(TagParser.parseTag(source)));
            CompoundTag nativeStack = stack.save(new CompoundTag());
            return new MapStackFixture.Result(nativeStack.toString(), ItemTransfer.original(nativeStack).toString(),
                    stack.getItem() == Nexus.UNAVAILABLE_ITEM.get());
        });
        newerEnvelopeRecovery();
        System.out.println("PASS " + Nexus.VERSION + " native item display and enchantment metadata");
    }

    private static CommonItemMetadataFixture.Result nativeCommonMetadata(String source, String clear, int count) throws Exception {
        ItemStack stack = ItemStack.of(ItemTransfer.decode(TagParser.parseTag(source)));
        check(!stack.isEmpty() && stack.getTag() != null, "Missing native fixture stack or tag");
        String nativeTag = stack.getTag().toString();
        if (!clear.isEmpty()) stack.getTag().remove(clear);
        stack.setCount(count);
        return new CommonItemMetadataFixture.Result(nativeTag, ItemTransfer.original(stack.save(new CompoundTag())).toString(),
                stack.getItem() == Nexus.UNAVAILABLE_ITEM.get());
    }

    private static void newerEnvelopeRecovery() throws Exception {
        recoveredTag("minecraft:crossbow", "ChargedProjectiles", "[{id:'minecraft:arrow',Count:1b}]");
        recoveredTag("minecraft:tropical_fish_bucket", "BucketVariantTag", "0");
        if ("1.20.1".equals(Nexus.VERSION))
            recoveredTag("minecraft:diamond_chestplate", "Trim", "{material:'minecraft:iron',pattern:'minecraft:sentry'}");
    }

    private static void recoveredTag(String id, String name, String value) throws Exception {
        CompoundTag source = item(id);
        source.put("tag", TagParser.parseTag("{" + name + ":" + value + "}"));
        CompoundTag envelope = historicalEnvelope(source);
        envelope.putByte("Count", (byte) 2);
        ItemStack restored = load(envelope);
        check(restored.getCount() == 2 && source.getCompound("tag").get(name).equals(restored.getTag().get(name)),
                "Source tag or live envelope count did not recover: " + name);
        restored.getTag().remove(name);
        CompoundTag edited = ItemTransfer.original(restored.save(new CompoundTag()));
        check(!load(edited).getOrCreateTag().contains(name), "Removed recovered metadata was restored from its envelope: " + name);
    }

    private static void capturedEnchantments() throws Exception {
        CompoundTag weapon = item("minecraft:diamond_sword");
        putEnchantment(weapon, "ench", legacyEnchantment(16, 2));
        weapon.put("tag", TagParser.parseTag(ItemMetadata.captureLegacy(weapon.getCompound("tag").toString(), "1.12.2")));
        ItemStack sword = load(weapon);
        check(EnchantmentHelper.getItemEnchantmentLevel(Enchantments.SHARPNESS, sword) == 2,
                "Legacy sharpness was archived as an inactive NBT tag");
        check(!sword.getTag().contains("ench"), "Legacy and modern enchantment lists were both written");

        CompoundTag bookItem = item("minecraft:enchanted_book");
        putEnchantment(bookItem, "StoredEnchantments", legacyEnchantment(34, 3));
        bookItem.put("tag", TagParser.parseTag(ItemMetadata.captureLegacy(bookItem.getCompound("tag").toString(), "1.12.2")));
        ItemStack book = load(bookItem);
        check(EnchantmentHelper.getEnchantments(book).getOrDefault(Enchantments.UNBREAKING, 0) == 3,
                "Stored legacy enchantment is inactive");
        check(!book.getTag().contains("Enchantments"), "Stored enchantments were copied into the ordinary list");
    }

    private static void legacyText() throws Exception {
        String literalName = "{\"text\":\"Legacy literal\",\"bold\":true}";
        String literalLore = "{\"text\":\"Markdown is literal\"}";
        CompoundTag source = item("minecraft:stick");
        CompoundTag tag = source.getCompound("tag");
        CompoundTag display = new CompoundTag();
        display.putString("Name", literalName);
        ListTag lore = new ListTag();
        lore.add(StringTag.valueOf(literalLore));
        display.put("Lore", lore);
        tag.put("display", display);
        source.put("tag", TagParser.parseTag(ItemMetadata.captureLegacy(tag.toString(), "1.12.2")));

        ItemStack stack = load(source);
        Component name = stack.getHoverName();
        check(literalName.equals(name.getString()) && !name.getStyle().isBold(),
                "JSON-shaped legacy item text did not stay literal");
        String line = stack.getTag().getCompound("display").getList("Lore", Tag.TAG_STRING).getString(0);
        check(literalLore.equals(Component.Serializer.fromJson(line).getString()), "Legacy lore text was not retained");
    }

    private static void versionOnlyEnchantment() throws Exception {
        CompoundTag modern = item("minecraft:diamond_leggings");
        CompoundTag tag = modern.getCompound("tag");
        tag.putInt("Damage", 0);
        CompoundTag display = new CompoundTag();
        display.putString("Name", "{\"bold\":true,\"text\":\"Archive\"}");
        tag.put("display", display);
        CompoundTag enchantment = new CompoundTag();
        enchantment.putString("id", SWIFT_SNEAK);
        enchantment.putShort("lvl", (short) 2);
        putEnchantment(modern, "Enchantments", enchantment);

        if (!Nexus.VERSION.equals("1.20.1")) {
            CompoundTag unavailable = ItemTransfer.decode(modern);
            check(ItemTransfer.ID.equals(unavailable.getString("id")), "Newer enchantment became a usable inactive item");
            check(modern.equals(ItemTransfer.original(unavailable)), "Newer native name/enchantment did not stay exact");
            return;
        }
        ItemStack stack = load(historicalEnvelope(modern));
        Enchantment swiftSneak = ForgeRegistries.ENCHANTMENTS.getValue(new ResourceLocation(SWIFT_SNEAK));
        check(swiftSneak != null && EnchantmentHelper.getItemEnchantmentLevel(swiftSneak, stack) == 2,
                "Swift Sneak did not restore to the native item effect");
        check(stack.getHoverName().getStyle().isBold(), "Styled native name did not recover");
        stack.setHoverName(Component.Serializer.fromJson("{\"text\":\"Edited\"}"));
        stack.getTag().getList("Enchantments", Tag.TAG_COMPOUND).getCompound(0).putShort("lvl", (short) 3);
        ItemStack recovered = load(ItemTransfer.original(stack.save(new CompoundTag())));
        check("Edited".equals(recovered.getHoverName().getString())
                && EnchantmentHelper.getItemEnchantmentLevel(swiftSneak, recovered) == 3
                && !recovered.getTag().contains("ench"), "Stale display/enchantment reappeared after recapture");
    }

    private static void opaqueMetadata() throws Exception {
        CompoundTag ambiguous = item("minecraft:stick");
        CompoundTag display = new CompoundTag();
        display.putString("Name", "Ambiguous historical text");
        ambiguous.getCompound("tag").put("display", display);
        verifyOpaque(ambiguous);

        CompoundTag unknown = item("minecraft:book");
        putEnchantment(unknown, "ench", legacyEnchantment(120, 2));
        verifyOpaque(unknown);

        CompoundTag invalidName = item("minecraft:stick");
        CompoundTag invalidDisplay = new CompoundTag();
        invalidDisplay.putString("Name", "{\"unsupported\":\"format\"}");
        invalidName.getCompound("tag").put("display", invalidDisplay);
        verifyOpaque(invalidName);

        CompoundTag invalidLore = item("minecraft:stick");
        CompoundTag loreDisplay = new CompoundTag();
        ListTag lore = new ListTag();
        lore.add(StringTag.valueOf("[{\"unsupported\":\"format\"}]"));
        loreDisplay.put("Lore", lore);
        invalidLore.getCompound("tag").put("display", loreDisplay);
        verifyOpaque(invalidLore);
    }

    private static void verifyOpaque(CompoundTag source) throws Exception {
        CompoundTag archived = ItemTransfer.decode(source);
        check(ItemTransfer.ID.equals(archived.getString("id"))
                && source.equals(ItemTransfer.original(archived)), "Unrecognized item metadata was not retained exactly");
    }

    private static ItemStack load(CompoundTag item) throws Exception {
        ItemStack loaded = ItemStack.of(ItemTransfer.decode(item));
        check(!loaded.isEmpty() && loaded.getItem() != Nexus.UNAVAILABLE_ITEM.get(), "Item did not become native");
        return loaded;
    }

    private static CompoundTag item(String id) {
        CompoundTag item = new CompoundTag();
        item.putString("id", id);
        item.putByte("Count", (byte) 1);
        item.put("tag", new CompoundTag());
        return item;
    }

    private static CompoundTag legacyEnchantment(int id, int level) {
        CompoundTag ench = new CompoundTag();
        ench.putShort("id", (short) id);
        ench.putShort("lvl", (short) level);
        return ench;
    }

    private static void putEnchantment(CompoundTag item, String key, CompoundTag enchantment) {
        ListTag list = new ListTag();
        list.add(enchantment);
        item.getCompound("tag").put(key, list);
    }

    private static CompoundTag historicalEnvelope(CompoundTag source) {
        CompoundTag payload = source.copy();
        payload.remove("Count");
        CompoundTag envelope = item(ItemTransfer.ID);
        CompoundTag metadata = envelope.getCompound("tag");
        metadata.putInt("NexusItemFormat", 1);
        metadata.putString(ItemTransfer.PAYLOAD, payload.toString());
        return envelope;
    }
}
