package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemMesh;
import com.nobodiiiii.nexus.bridge.ItemMesh.Context;
import net.minecraft.block.Block;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.IIcon;
import net.minecraftforge.client.MinecraftForgeClient;
import org.lwjgl.BufferUtils;
import java.nio.FloatBuffer;

import static net.minecraftforge.client.IItemRenderer.ItemRenderType.*;
import static org.lwjgl.opengl.GL11.*;

/** Record the bounds, sprite and transform supplied by the native inventory block renderer. */
final class StoredItemModel extends RenderBlocks {
    private final ItemMesh.Builder builder = new ItemMesh.Builder(true);
    private final FloatBuffer state = BufferUtils.createFloatBuffer(16);
    private boolean unsupported;

    static ItemMesh.Snapshot capture(ItemStack stack) {
        if (MinecraftForgeClient.getItemRenderer(stack,ENTITY) != null
                || MinecraftForgeClient.getItemRenderer(stack,EQUIPPED) != null
                || MinecraftForgeClient.getItemRenderer(stack,EQUIPPED_FIRST_PERSON) != null) return null;
        if (stack.getItemSpriteNumber() == 0 && stack.getItem() instanceof ItemBlock) {
            Block block = Block.getBlockFromItem(stack.getItem());
            if (block != null && RenderBlocks.renderItemIn3d(block.getRenderType()))
                return LegacyItemIcons.isolated(() -> new StoredItemModel().block(block,stack.getItemDamage()));
        }
        ItemMesh.Builder builder = new ItemMesh.Builder(false);
        int passes = stack.getItem().requiresMultipleRenderPasses() ? stack.getItem().getRenderPasses(stack.getItemDamage()) : 1;
        if (passes > ItemMesh.MAX_SPRITES) return null;
        for (int i=0; i<passes; i++) {
            IIcon icon = stack.getItem().getIcon(stack,i);
            if (!(icon instanceof TextureAtlasSprite)) return null;
            TextureAtlasSprite sprite = (TextureAtlasSprite)icon;
            LegacyItemIcons.Frame frame = LegacyItemIcons.texels(sprite,stack.getItemSpriteNumber()==0 ? "blocks/" : "items/");
            int texture = frame.add(builder,sprite);
            extrude(builder,texture,frame.width,frame.height,frame.argb,stack.getItem().getColorFromItemStack(stack,i),i);
        }
        poses(builder,false);
        return builder.build();
    }

    private ItemMesh.Snapshot block(Block block, int damage) {
        int mode = glGetInteger(GL_MATRIX_MODE);
        glPushAttrib(GL_ENABLE_BIT | GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_TEXTURE_BIT | GL_CURRENT_BIT | GL_LIGHTING_BIT);
        glMatrixMode(GL_MODELVIEW);
        glPushMatrix();
        try {
            glLoadIdentity();
            glColor4f(1,1,1,1);
            renderBlockAsItem(block,damage,1);
            if (unsupported) return null;
            poses(builder,true);
            return builder.build();
        } finally {
            glMatrixMode(GL_MODELVIEW);
            glPopMatrix();
            glMatrixMode(mode);
            glPopAttrib();
        }
    }

    // Bits of each corner select the high X/Y/Z bound. Winding points outwards.
    private static final int[][] CORNERS = {
        {0,1,5,4}, {6,7,3,2}, {1,0,2,3}, {4,5,7,6}, {0,4,6,2}, {5,1,3,7}
    };

    private void face(int side, double x, double y, double z, IIcon icon) {
        if (unsupported) return;
        // Do not throw through an open Tessellator batch on an unsupported sprite.
        try {
            TextureAtlasSprite sprite = (TextureAtlasSprite)icon;
            int texture = LegacyItemIcons.sprite(builder,sprite,"blocks/");
            state.clear();
            RenderGl.api.getMatrix(GL_CURRENT_COLOR,state);
            int color = 0;
            for (int i=0; i<3; i++) color = (color << 8) | Math.max(0,Math.min(255,Math.round(state.get(i)*255)));
            state.clear();
            RenderGl.api.getMatrix(GL_MODELVIEW_MATRIX,state);
            float[] points = new float[20];
            for (int i=0; i<4; i++) {
                int corner = CORNERS[side][i];
                double a = (corner&1) == 0 ? renderMinX : renderMaxX;
                double b = (corner&2) == 0 ? renderMinY : renderMaxY;
                double c = (corner&4) == 0 ? renderMinZ : renderMaxZ;
                for (int row=0; row<3; row++) points[5*i+row] = (float)(.5 + state.get(row)*(x+a)
                    + state.get(4+row)*(y+b) + state.get(8+row)*(z+c) + state.get(12+row));
                if (renderMinX<0 || renderMaxX>1) a = corner&1;
                if (renderMinY<0 || renderMaxY>1) b = (corner>>1)&1;
                if (renderMinZ<0 || renderMaxZ>1) c = (corner>>2)&1;
                double u = side == 2 ? 1-a : side == 4 ? c : side == 5 ? 1-c : a;
                points[5*i+3] = (float)(flipTexture ? 1-u : u);
                points[5*i+4] = (float)(side < 2 ? c : 1-b);
            }
            builder.face(texture,points,color);
        } catch (RuntimeException | LinkageError failure) {
            unsupported = true;
        }
    }

    @Override public void renderFaceYNeg(Block block,double x,double y,double z,IIcon icon) { face(0,x,y,z,icon); }
    @Override public void renderFaceYPos(Block block,double x,double y,double z,IIcon icon) { face(1,x,y,z,icon); }
    @Override public void renderFaceZNeg(Block block,double x,double y,double z,IIcon icon) { face(2,x,y,z,icon); }
    @Override public void renderFaceZPos(Block block,double x,double y,double z,IIcon icon) { face(3,x,y,z,icon); }
    @Override public void renderFaceXNeg(Block block,double x,double y,double z,IIcon icon) { face(4,x,y,z,icon); }
    @Override public void renderFaceXPos(Block block,double x,double y,double z,IIcon icon) { face(5,x,y,z,icon); }

    // Build a single strip for each uninterrupted run along an exposed sprite edge.
    private static void extrude(ItemMesh.Builder builder, int texture, int w, int h, int[] data, int color, int pass) {
        int width = Math.min(w,ItemMesh.MAX_EDGE), height = Math.min(h,ItemMesh.MAX_EDGE);
        float front = .53125f+pass*.0001f, back = 1-front;
        builder.face(texture,new float[]{0,0,front,0,1, 1,0,front,1,1, 1,1,front,1,0, 0,1,front,0,0},color);
        builder.face(texture,new float[]{1,0,back,1,1, 0,0,back,0,1, 0,1,back,0,0, 1,1,back,1,0},color);
        boolean[][] solid = new boolean[height+2][width+2];
        for (int y=0; y<height; y++) for (int x=0; x<width; x++)
            solid[y+1][x+1] = (data[(2*y+1)*h/(2*height)*w + (2*x+1)*w/(2*width)] >>> 24) != 0;
        for (int side=0; side<4; side++) {
            boolean vertical = side < 2;
            int direction = (side&1)==0 ? -1 : 1;
            int rows = vertical ? width : height, cols = vertical ? height : width;
            for (int row=0; row<rows; row++) {
                int start = -1;
                for (int col=0; col<=cols; col++) {
                    int x = (vertical ? row : col)+1, y = (vertical ? col : row)+1;
                    boolean edge = solid[y][x] && !(vertical ? solid[y][x+direction] : solid[y+direction][x]);
                    if (edge && start == -1) start = col;
                    if (!edge && start != -1) {
                        float plane = (row+(direction>0 ? 1 : 0))/(float)rows, uv = (row+.5f)/rows;
                        float a = start/(float)cols, b = col/(float)cols;
                        if (side == 0 || side == 3) { float t=a; a=b; b=t; }
                        builder.face(texture,vertical
                            ? new float[]{plane,1-a,front,uv,a, plane,1-b,front,uv,b, plane,1-b,back,uv,b, plane,1-a,back,uv,a}
                            : new float[]{a,1-plane,front,a,uv, b,1-plane,front,b,uv, b,1-plane,back,b,uv, a,1-plane,back,a,uv},color);
                        start = -1;
                    }
                }
            }
        }
    }

    // Classic has no display JSON. Supply neutral block / generated-item poses for later engines.
    private static void poses(ItemMesh.Builder builder, boolean block) {
        builder.transform(Context.GROUND,pose(0,0,0, 0,block ? .1875f : .125f,0, block ? .25f : .5f));
        builder.transform(Context.FIXED,pose(0,block ? 0 : 180,0,0,0,0,block ? .5f : 1));
        float[] third = block ? pose(75,45,0,0,.15625f,0,.375f) : pose(0,0,0,0,.1875f,.0625f,.55f);
        builder.transform(Context.THIRD_PERSON_LEFT_HAND,third);
        builder.transform(Context.THIRD_PERSON_RIGHT_HAND,third);
        builder.transform(Context.FIRST_PERSON_LEFT_HAND,block ? pose(0,225,0,0,0,0,.4f) : pose(0,-90,25,.07f,.2f,.07f,.68f));
        builder.transform(Context.FIRST_PERSON_RIGHT_HAND,block ? pose(0,45,0,0,0,0,.4f) : pose(0,-90,25,.07f,.2f,.07f,.68f));
    }

    private static float[] pose(int x, int y, int z, float tx, float ty, float tz, float s) {
        float a = (float)Math.cos(Math.toRadians(x)), b = (float)Math.sin(Math.toRadians(x));
        float c = (float)Math.cos(Math.toRadians(y)), d = (float)Math.sin(Math.toRadians(y));
        float e = (float)Math.cos(Math.toRadians(z)), f = (float)Math.sin(Math.toRadians(z));
        return new float[]{s*c*e,s*(a*f+b*d*e),s*(b*f-a*d*e),0, -s*c*f,s*(a*e-b*d*f),s*(b*e+a*d*f),0,
            s*d,-s*b*c,s*a*c,0, tx,ty,tz,1};
    }
}
