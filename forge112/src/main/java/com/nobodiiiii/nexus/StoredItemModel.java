package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderItem;
import net.minecraft.client.renderer.block.model.*;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms.TransformType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.registry.IRegistry;
import net.minecraft.world.World;
import net.minecraftforge.client.model.BakedModelWrapper;
import org.apache.commons.lang3.tuple.Pair;
import org.lwjgl.util.vector.Vector3f;

import javax.vecmath.Matrix4f;
import java.util.Collections;

final class StoredItemModel extends BakedModelWrapper<IBakedModel> {
    private static final ItemOverrideList OVERRIDES = new ItemOverrideList(Collections.emptyList()) {
        @Override public IBakedModel handleItemState(IBakedModel model, ItemStack stack, World world, EntityLivingBase entity) {
            ItemModels.View view = LegacyItems.ICONS.models.peek(LegacyItemIcons.key(stack));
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
        ItemCameraTransforms t = original.getItemCameraTransforms();
        if (mesh == null) display = t;
        else {
            float size = mesh.groundScale();
            ItemTransformVec3f ground = new ItemTransformVec3f(new Vector3f(),new Vector3f(),new Vector3f(size,size,size));
            display = new ItemCameraTransforms(t.thirdperson_left,t.thirdperson_right,t.firstperson_left,
                t.firstperson_right,t.head,t.gui,ground,t.fixed);
        }
    }

    static void install(IRegistry<ModelResourceLocation,IBakedModel> models) {
        ModelResourceLocation key = new ModelResourceLocation(ModIdentity.STORED_ITEM,"inventory");
        IBakedModel original = models.getObject(key);
        if (original != null) models.putObject(key,new StoredItemModel(original,null));
    }

    @Override public ItemOverrideList getOverrides() { return OVERRIDES; }
    @Override public boolean isBuiltInRenderer() { return true; }
    @Override public boolean isGui3d() { return mesh != null && mesh.gui3d; }
    @Override public ItemCameraTransforms getItemCameraTransforms() { return display; }

    @Override public Pair<? extends IBakedModel,Matrix4f> handlePerspective(TransformType type) {
        ItemMesh.Context context = ItemMesh.Context.of(type.name());
        LegacyIconRenderer.perspective(context);
        if (mesh == null || context == null) return super.handlePerspective(type);
        Matrix4f matrix = new Matrix4f(mesh.transform(context));
        matrix.transpose();
        return Pair.of(this,matrix);
    }

    static ItemMesh.Snapshot capture(ItemStack stack) {
        Minecraft mc = Minecraft.getMinecraft();
        RenderItem renderer = mc.getRenderItem();
        IBakedModel base = renderer.getItemModelWithOverrides(stack,mc.world,mc.player);
        if (base.isBuiltInRenderer() || base == renderer.getItemModelMesher().getModelManager().getMissingModel()) return null;
        ItemMesh.Builder builder = new ItemMesh.Builder(base.isGui3d());
        IBakedModel selected = null;
        for (ItemMesh.Context context : ItemMesh.Context.values()) {
            Pair<? extends IBakedModel,Matrix4f> pair = base.handlePerspective(TransformType.valueOf(context.name()));
            IBakedModel model = pair.getLeft();
            if (model.isBuiltInRenderer() || selected != null && selected != model) return null;
            selected = model;
            Matrix4f pose = pair.getRight();
            if (pose != null) {
                float[] matrix = new float[16];
                for (int col=0; col<4; col++) for (int row=0; row<4; row++)
                    matrix[4*col+row] = pose.getElement(row,col);
                builder.transform(context,matrix);
            }
        }
        EnumFacing[] sides = EnumFacing.values();
        for (int side=0; side<=sides.length; side++) {
            for (BakedQuad quad : selected.getQuads(null,side == sides.length ? null : sides[side],42L)) {
                VertexFormat format = quad.getFormat();
                if (!format.hasColor() || format.getColorOffset()!=12 || !format.hasUvOffset(0)
                        || format.getUvOffsetById(0)!=16) return null;
                TextureAtlasSprite s = quad.getSprite();
                int index = LegacyItemIcons.sprite(builder,s,"");
                int color = quad.hasTintIndex() ? mc.getItemColors().colorMultiplier(stack,quad.getTintIndex()) : -1;
                builder.baked(index,quad.getVertexData(),s.getMinU(),s.getMaxU(),s.getMinV(),s.getMaxV(),color);
            }
        }
        return builder.build();
    }
}
