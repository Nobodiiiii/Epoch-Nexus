package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.block.model.ItemTransform;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.world.item.ItemDisplayContext;
import org.joml.Vector3f;

final class ItemMeshFixture {
    static TextureAtlasSprite sprite(NativeImage pixels) {
        var id = new ResourceLocation(ModIdentity.ID,"audit_item");
        var data = new SpriteContents(id,new FrameSize(2,2),pixels,AnimationMetadataSection.EMPTY);
        return new TextureAtlasSprite(id,data,16,16,4,6) {};
    }

    static ItemTransform hand() {
        return new ItemTransform(new Vector3f(15,20,35),new Vector3f(.17f,.25f,-.35f),new Vector3f(.5f,.5f,.5f));
    }

    static float[] pose(BakedModel model, String name, boolean left) {
        PoseStack poses = new PoseStack();
        ForgeHooksClient.handleCameraTransforms(poses,model,ItemDisplayContext.valueOf(name),left);
        float[] result = new float[16];
        poses.last().pose().get(result);
        return result;
    }
}
