package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemOverrides;
import net.minecraft.client.renderer.block.model.ItemTransforms;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import java.util.Map;
import java.util.function.IntUnaryOperator;

/** Resolve the envelope before the ground renderer chooses its height and scatter pattern. */
final class StoredItemModel extends ItemModelAdapter {
    private static final ItemOverrides OVERRIDES = new ItemOverrides() {
        @Override public BakedModel resolve(BakedModel model, ItemStack stack, ClientLevel level, LivingEntity entity, int seed) {
            var tag = ModernPlatform.data(stack);
            var view = tag == null ? null : ItemTransfer.ICONS.models.peek(tag.getString(ItemIconStore.TAG));
            return model instanceof StoredItemModel base ? base.forView(view) : model;
        }
    };

    private final ItemTransforms display;

    private StoredItemModel(BakedModel original, ItemMesh mesh) {
        super(original,mesh);
        var t = original.getTransforms();
        display = mesh == null ? t : new ItemTransforms(t.thirdPersonLeftHand,t.thirdPersonRightHand,
            t.firstPersonLeftHand,t.firstPersonRightHand,t.head,t.gui,ground(mesh.groundScale()),t.fixed);
    }

    static void install(Map<ModelResourceLocation,BakedModel> models) {
        var key = new ModelResourceLocation(ResourceLocation.parse(ModIdentity.STORED_ITEM),"inventory");
        models.computeIfPresent(key,(id,original) -> new StoredItemModel(original,null));
    }

    BakedModel forView(ItemModels.View view) {
        if (view == null) return this;
        if (!(view.nativeModel instanceof StoredItemModel cached) || cached.originalModel != originalModel)
            view.nativeModel = new StoredItemModel(originalModel,view.mesh);
        return (StoredItemModel)view.nativeModel;
    }

    @Override public ItemOverrides getOverrides() { return OVERRIDES; }
    @Override public boolean isCustomRenderer() { return true; }
    @Override public boolean isGui3d() { return mesh != null && mesh.gui3d; }
    @Override public ItemTransforms getTransforms() { return display; }

    static ItemMesh.Snapshot capture(ItemStack stack) {
        Minecraft mc = Minecraft.getInstance();
        BakedModel base = mc.getItemRenderer().getModel(stack,mc.level,mc.player,0);
        if (base == mc.getModelManager().getMissingModel()) return null;
        return capture(base,stack,index -> mc.getItemColors().getColor(stack,index));
    }

    static ItemMesh.Snapshot capture(BakedModel base, ItemStack stack, IntUnaryOperator tint) {
        if (base.isCustomRenderer()) return null;
        var builder = new ItemMesh.Builder(base.isGui3d());
        BakedModel selected = null;
        for (var context : ItemMesh.Context.values()) {
            BakedModel model = capturePose(builder,base,context);
            if (model.isCustomRenderer() || selected != null && selected != model) return null;
            selected = model;
        }
        for (BakedModel pass : passes(selected,stack)) {
            if (pass.isCustomRenderer()) return null;
            // Vanilla uses seed 42 separately for each culled side and the unculled list.
            for (Direction side : Direction.values()) add(builder,tint,quads(pass,side));
            add(builder,tint,quads(pass,null));
        }
        return builder.build();
    }

    private static void add(ItemMesh.Builder builder, IntUnaryOperator tint, Iterable<BakedQuad> quads) {
        for (BakedQuad quad : quads) {
            var sprite = quad.getSprite();
            int color = quad.isTinted() ? tint.applyAsInt(quad.getTintIndex()) : -1;
            builder.baked(sprite(builder,sprite),quad.getVertices(),sprite.getU0(),sprite.getU1(),
                sprite.getV0(),sprite.getV1(),color);
        }
    }
}
