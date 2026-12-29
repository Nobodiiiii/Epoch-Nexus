package com.nobodiiiii.nexus;

import com.mojang.blaze3d.matrix.MatrixStack;
import com.mojang.datafixers.util.Pair;
import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.model.*;
import net.minecraft.client.renderer.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Direction;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.vector.Matrix4f;
import net.minecraft.util.math.vector.Vector3f;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.model.BakedModelWrapper;
import java.nio.FloatBuffer;
import java.util.Map;
import java.util.Random;

final class StoredItemModel extends BakedModelWrapper<IBakedModel> {
    private static final ItemOverrideList OVERRIDES = new ItemOverrideList() {
        @Override public IBakedModel resolve(IBakedModel model, ItemStack stack, ClientWorld level, LivingEntity entity) {
            ItemModels.View view = stack.hasTag() ? LegacyItems.ICONS.models.peek(stack.getTag().getString(ItemIconStore.TAG)) : null;
            if (view == null || !(model instanceof StoredItemModel)) return model;
            StoredItemModel base = (StoredItemModel)model;
            if (view.nativeModel == null || ((StoredItemModel)view.nativeModel).originalModel != base.originalModel)
                view.nativeModel = new StoredItemModel(base.originalModel,view.mesh);
            return (StoredItemModel)view.nativeModel;
        }
    };

    private final ItemMesh mesh;
    private final ItemCameraTransforms display;

    private StoredItemModel(IBakedModel original, ItemMesh mesh) {
        super(original);
        this.mesh = mesh;
        ItemCameraTransforms t = original.getTransforms();
        if (mesh == null) display = t;
        else {
            float size = mesh.groundScale();
            ItemTransformVec3f ground = new ItemTransformVec3f(new Vector3f(),new Vector3f(),new Vector3f(size,size,size));
            display = new ItemCameraTransforms(t.thirdPersonLeftHand,t.thirdPersonRightHand,t.firstPersonLeftHand,
                t.firstPersonRightHand,t.head,t.gui,ground,t.fixed);
        }
    }

    static void install(Map<ResourceLocation,IBakedModel> models) {
        ModelResourceLocation key = new ModelResourceLocation(ModIdentity.STORED_ITEM,"inventory");
        models.computeIfPresent(key,(id,original) -> new StoredItemModel(original,null));
    }

    @Override public ItemOverrideList getOverrides() { return OVERRIDES; }
    @Override public boolean isCustomRenderer() { return true; }
    @Override public boolean isGui3d() { return mesh != null && mesh.gui3d; }
    @Override public ItemCameraTransforms getTransforms() { return display; }
    @Override public boolean doesHandlePerspectives() { return true; }

    @Override public IBakedModel handlePerspective(TransformType type, MatrixStack pose) {
        ItemMesh.Context context = ItemMesh.Context.of(type.name());
        if (mesh == null || context == null) return super.handlePerspective(type,pose);
        pose.pushPose();
        Matrix4f matrix = new Matrix4f(mesh.transform(context));
        matrix.transpose(); // 1.16 constructor takes row-major data, store() uses column-major.
        pose.last().pose().set(matrix);
        float[] normal = mesh.normal(context);
        for (int row=0; row<3; row++) for (int col=0; col<3; col++)
            pose.last().normal().set(row,col,normal[3*col+row]);
        return this;
    }

    static ItemMesh.Snapshot capture(ItemStack stack) {
        Minecraft mc = Minecraft.getInstance();
        IBakedModel base = mc.getItemRenderer().getModel(stack,mc.level,mc.player);
        if (base.isCustomRenderer() || base == mc.getModelManager().getMissingModel()) return null;
        ItemMesh.Builder builder = new ItemMesh.Builder(base.isGui3d());
        IBakedModel selected = null;
        for (ItemMesh.Context context : ItemMesh.Context.values()) {
            MatrixStack pose = new MatrixStack();
            IBakedModel model = ForgeHooksClient.handleCameraTransforms(pose,base,TransformType.valueOf(context.name()),false);
            if (model.isCustomRenderer() || selected != null && selected != model) return null;
            selected = model;
            float[] matrix = new float[16];
            pose.last().pose().store(FloatBuffer.wrap(matrix));
            builder.transform(context,matrix);
        }
        if (selected.isLayered()) {
            for (Pair<IBakedModel,RenderType> pass : selected.getLayerModels(stack,true))
                add(builder,mc,stack,pass.getFirst());
        } else add(builder,mc,stack,selected);
        return builder.build();
    }

    private static void add(ItemMesh.Builder builder, Minecraft mc, ItemStack stack, IBakedModel model) {
        Direction[] sides = Direction.values();
        for (int side=0; side<=sides.length; side++) {
            for (BakedQuad quad : model.getQuads(null,side == sides.length ? null : sides[side],new Random(42))) {
                TextureAtlasSprite s = quad.getSprite();
                int index = builder.sprite(s,s.getWidth(),s.getHeight(),(x,y) -> s.getPixelRGBA(0,x,y));
                int color = quad.isTinted() ? mc.getItemColors().getColor(stack,quad.getTintIndex()) : -1;
                builder.baked(index,quad.getVertices(),s.getU0(),s.getU1(),s.getV0(),s.getV1(),color);
            }
        }
    }
}
