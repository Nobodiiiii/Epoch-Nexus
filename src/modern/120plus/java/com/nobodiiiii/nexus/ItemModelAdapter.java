package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemTransform;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.model.BakedModelWrapper;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.util.RandomSource;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

abstract class ItemModelAdapter extends BakedModelWrapper<BakedModel> {
    final ItemMesh mesh;

    ItemModelAdapter(BakedModel original, ItemMesh mesh) {
        super(original);
        this.mesh = mesh;
    }

    static ItemTransform ground(float scale) {
        return new ItemTransform(new Vector3f(),new Vector3f(),new Vector3f(scale,scale,scale));
    }

    static BakedModel capturePose(ItemMesh.Builder builder, BakedModel model, ItemMesh.Context context) {
        var pose = new PoseStack();
        BakedModel selected = ForgeBindings.transform(pose, model, ItemDisplayContext.valueOf(context.name()));
        float[] values = new float[16];
        pose.last().pose().get(values);
        builder.transform(context,values);
        return selected;
    }

    static Iterable<BakedModel> passes(BakedModel model, ItemStack stack) {
        return model.getRenderPasses(stack,true);
    }

    static Iterable<BakedQuad> quads(BakedModel model, Direction side) {
        return model.getQuads(null,side,RandomSource.create(42));
    }

    static int sprite(ItemMesh.Builder builder, TextureAtlasSprite sprite) {
        return builder.sprite(sprite,sprite.contents().width(),sprite.contents().height(),(x,y) -> sprite.getPixelRGBA(0,x,y));
    }

    @Override public BakedModel applyTransform(ItemDisplayContext type, PoseStack pose, boolean left) {
        var context = ItemMesh.Context.of(type.name());
        if (mesh == null || context == null) return super.applyTransform(type,pose,left);
        var matrix = new Matrix4f().set(mesh.transform(context));
        var normal = new Matrix3f().set(mesh.normal(context));
        if (left) {
            matrix.scaleLocal(-1,1,1).scale(-1,1,1);
            normal.scaleLocal(-1,1,1).scale(-1,1,1);
        }
        pose.last().pose().mul(matrix);
        pose.last().normal().mul(normal);
        return this;
    }
}
