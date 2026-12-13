package com.nobodiiiii.nexus;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UTFDataFormatException;
import java.lang.reflect.Field;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.registries.RegistryObject;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.*;

public final class UnknownNbtTest {
    private static final BlockPos POS = new BlockPos(2, 64, 3);

    public static void main(String[] args) throws Exception {
        RegistryAudit.bootstrap();
        Nexus.UnknownBlock block = UnknownNbtPlatform.registerUnknown();
        BlockState state = block.defaultBlockState();
        BlockState torch=Nexus.UnknownBlock.physical(state,com.nobodiiiii.nexus.bridge.UnknownPhysics.source("{Name:'minecraft:soul_torch'}"));
        check(state.getLightEmission()==0 && !block.getCollisionShape(state,net.minecraft.world.level.EmptyBlockGetter.INSTANCE,POS,net.minecraft.world.phys.shapes.CollisionContext.empty()).isEmpty(),
                "Historical placeholder is not solid/dark");
        check(torch.getLightEmission()==10 && block.getCollisionShape(torch,net.minecraft.world.level.EmptyBlockGetter.INSTANCE,POS,net.minecraft.world.phys.shapes.CollisionContext.empty()).isEmpty(),
                "The native torch placeholder blocks passage or has lost light");
        expectUnsplitFailure();

        for (String payload : PAYLOADS) {
            boolean fits = fitsString(payload);
            Nexus.UnknownEntity tile = (Nexus.UnknownEntity) block.newBlockEntity(POS, state);
            tile.load(binary(singleStringTag(fits && !payload.isEmpty() ? payload : null)));
            if (!fits) tile.originalNbt = payload;
            verifyFields(payload, tile);

            CompoundTag saved = binary(tile.saveWithFullMetadata());
            verifyEncoding(payload, saved);
            Nexus.UnknownEntity restored = (Nexus.UnknownEntity) BlockEntity.loadStatic(POS, state, saved);
            verifyFields(payload, restored);

            ItemStack copied = block.getCloneItemStack(view(restored, state), POS, state);
            ItemStack loaded = ItemStack.of(binary(copied.save(new CompoundTag())));
            check(loaded.getItem() == Nexus.UNKNOWN_ITEM.get(), "Cloned item identity changed");
            CompoundTag itemTag = loaded.getTagElement("BlockEntityTag");
            verifyEncoding(payload, itemTag);
            Nexus.UnknownEntity placed = (Nexus.UnknownEntity) block.newBlockEntity(POS, state);
            placed.load(itemTag);
            verifyFields(payload, placed);
            if (!fits) {
                ChestBlockEntity chest = (ChestBlockEntity) BlockEntity.loadStatic(POS, Blocks.CHEST.defaultBlockState(),
                        TagParser.parseTag(placed.originalNbt));
                check(chest != null, "Could not restore the original chest");
                ListTag pages = chest.getItem(0).getTag().getList("pages", 8);
                check(pages.size() == 8 && pages.getString(7).contains("Page 7 汉字𠮷🙂"),
                        "Nested book pages did not survive the item clone");
            }
        }
        System.out.println("PASS " + Nexus.VERSION + " native unknown block NBT and item clone");
    }

    private static void expectUnsplitFailure() throws IOException {
        try {
            check(binary(singleStringTag(LARGE)).getString("OriginalNbt").isEmpty(),
                    "The unsplit oversized string unexpectedly passed native binary serialization");
        } catch (UTFDataFormatException expected) {
            // 1.18.2 throws, while 1.20.1 logs the exception and writes an empty string.
        }
    }

    // Bootstrap does not dispatch mod-loading events in the standalone test process.
    static <T> void bind(RegistryObject<T> reference, T value) throws ReflectiveOperationException {
        Field field = RegistryObject.class.getDeclaredField("value");
        field.setAccessible(true);
        field.set(reference, value);
    }

    private static BlockGetter view(BlockEntity entity, BlockState state) {
        return new BlockGetter() {
            @Override public BlockEntity getBlockEntity(BlockPos pos) { return POS.equals(pos) ? entity : null; }
            @Override public BlockState getBlockState(BlockPos pos) { return state; }
            @Override public FluidState getFluidState(BlockPos pos) { return state.getFluidState(); }
            @Override public int getHeight() { return 256; }
            @Override public int getMinBuildHeight() { return 0; }
        };
    }

    private static CompoundTag singleStringTag(String payload) {
        CompoundTag tag = new CompoundTag();
        tag.putString("id", ID);
        tag.putString("OriginalState", STATE);
        tag.putString("SourceVersion", VERSION);
        tag.putString("SourceInstance", INSTANCE);
        if (payload != null) tag.putString("OriginalNbt", payload);
        return tag;
    }

    private static void verifyFields(String payload, Nexus.UnknownEntity tile) {
        check(tile != null, "Could not restore the unknown block entity");
        checkFields(payload, tile.originalState, tile.originalNbt, tile.sourceVersion, tile.sourceInstance);
    }

    private static void verifyEncoding(String payload, CompoundTag tag) throws IOException {
        check(tag != null && ID.equals(tag.getString("id")), "Unknown block entity ID changed");
        if (fitsString(payload)) {
            check(tag.contains("OriginalNbt", 8) && payload.equals(tag.getString("OriginalNbt"))
                    && !tag.contains("OriginalNbtParts"), "Short data should use a single string");
        } else {
            ListTag parts = tag.getList("OriginalNbtParts", 8);
            check(!tag.contains("OriginalNbt") && parts.size() > 1, "Large data should be split into strings");
        }
    }

    private static CompoundTag binary(CompoundTag tag) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        NbtIo.write(tag, new DataOutputStream(bytes));
        return NbtIo.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
    }
}
