package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.block.model.ItemTransform;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.ForgeHooksClient;
import com.mojang.math.Vector3f;
import net.minecraft.client.renderer.block.model.ItemTransforms.TransformType;
import java.nio.FloatBuffer;

final class ItemMeshFixture {
    static TextureAtlasSprite sprite(NativeImage pixels) {
        var id = new ResourceLocation(ModIdentity.ID,"audit_item");
        var info = new TextureAtlasSprite.Info(id,2,2,AnimationMetadataSection.EMPTY);
        return new TextureAtlasSprite(null,info,0,16,16,4,6,pixels) {};
    }

    static ItemTransform hand() {
        return new ItemTransform(new Vector3f(15,20,35),new Vector3f(.17f,.25f,-.35f),new Vector3f(.5f,.5f,.5f));
    }

    static float[] pose(BakedModel model, String name, boolean left) {
        PoseStack poses = new PoseStack();
        ForgeHooksClient.handleCameraTransforms(poses,model,TransformType.valueOf(name),left);
        float[] result = new float[16];
        poses.last().pose().store(FloatBuffer.wrap(result));
        return result;
    }
}
