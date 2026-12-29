package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.ItemTransform;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.model.BakedModelWrapper;
import net.minecraft.client.renderer.block.model.ItemTransforms.TransformType;
import com.mojang.math.Vector3f;
import java.nio.FloatBuffer;
import java.util.Random;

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
        BakedModel selected = ForgeHooksClient.handleCameraTransforms(pose,model,TransformType.valueOf(context.name()),false);
        float[] values = new float[16];
        pose.last().pose().store(FloatBuffer.wrap(values));
        builder.transform(context,values);
        return selected;
    }

    static Iterable<BakedModel> passes(BakedModel model, ItemStack stack) {
        if (!model.isLayered()) return java.util.Collections.singletonList(model);
        return model.getLayerModels(stack,true).stream().map(pair -> pair.getFirst()).toList();
    }

    static Iterable<BakedQuad> quads(BakedModel model, Direction side) {
        return model.getQuads(null,side,new Random(42));
    }

    static int sprite(ItemMesh.Builder builder, TextureAtlasSprite sprite) {
        return builder.sprite(sprite,sprite.getWidth(),sprite.getHeight(),(x,y) -> sprite.getPixelRGBA(0,x,y));
    }

    @Override public boolean doesHandlePerspectives() { return true; }

    @Override public BakedModel handlePerspective(TransformType type, PoseStack pose) {
        var context = ItemMesh.Context.of(type.name());
        if (mesh == null || context == null) return super.handlePerspective(type,pose);
        // Forge consumes this temporary stack and does the left-hand reflection itself.
        pose.pushPose();
        pose.last().pose().load(FloatBuffer.wrap(mesh.transform(context)));
        pose.last().normal().load(FloatBuffer.wrap(mesh.normal(context)));
        return this;
    }
}
