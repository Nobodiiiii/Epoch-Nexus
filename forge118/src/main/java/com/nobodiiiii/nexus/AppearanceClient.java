package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.Appearance;
import com.nobodiiiii.nexus.bridge.AppearanceQueue;
import com.nobodiiiii.nexus.bridge.AppearanceTexture;
import com.nobodiiiii.nexus.bridge.AppearanceTint;
import com.google.gson.JsonObject;
import net.minecraft.server.packs.metadata.MetadataSectionSerializer;
import net.minecraft.server.packs.resources.Resource;
import com.mojang.blaze3d.vertex.*;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.blockentity.*;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.client.IItemRenderProperties;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import java.util.*;
import java.io.*;

/** All native model/texture access stays on the client render thread. */
@Mod.EventBusSubscriber(modid=ModIdentity.ID, bus=Mod.EventBusSubscriber.Bus.MOD, value=Dist.CLIENT)
public final class AppearanceClient {
    private static final Map<ResourceLocation,String> exported = new HashMap<>();
    private static final Map<String,Material> textures = new HashMap<>();
    private static Material fallbackMaterial;
    private static boolean worldWasOpen;
    static final AppearanceQueue<RenderType> ALPHA=new AppearanceQueue<>();
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final net.minecraft.core.BlockPos.MutableBlockPos NEIGHBOR = new net.minecraft.core.BlockPos.MutableBlockPos();
    private static final Map<Nexus.UnknownEntity, LocalModel> nativeModels = new WeakHashMap<>();
    private static final Map<Appearance.Mesh, RenderMeshes> renderMeshes =
            new LinkedHashMap<Appearance.Mesh, RenderMeshes>(64,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Appearance.Mesh,RenderMeshes> entry) {
            return size()>256;
        }
    };
    private static long meshGeneration=-1;

    private static final class LocalModel {
        String source, state;
        Appearance.Layer hint;
        Appearance.Mesh mesh;
        long generation=-1, retryAt;
    }

    private static LocalModel model(Nexus.UnknownEntity tile) {
        LocalModel cached=nativeModels.computeIfAbsent(tile, ignored->new LocalModel());
        long now=System.nanoTime(), generation=Appearance.generation();
        if(cached.generation!=generation || !Objects.equals(cached.source,tile.sourceInstance)
                || !Objects.equals(cached.state,tile.originalState)) {
            cached.source=tile.sourceInstance;cached.state=tile.originalState;
            cached.hint=Appearance.layerHint(cached.state);
            cached.generation=generation;cached.retryAt=0;
        }
        if(now>=cached.retryAt) {
            cached.mesh=Appearance.get(cached.source,cached.state);
            cached.retryAt=now+1_000_000_000L+(System.identityHashCode(tile)&255)*1_000_000L;
        }
        return cached;
    }

    private static final class Batch {
        final RenderType type;
        final Appearance.Layer layer;
        final List<Appearance.Face> faces=new ArrayList<>();
        Batch(RenderType type,Appearance.Layer layer) { this.type=type; this.layer=layer; }
    }

    private static final class RenderMeshes {
        final Map<Integer,List<Batch>> masks=new LinkedHashMap<Integer,List<Batch>>(8,.75f,true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Integer,List<Batch>> entry) { return size()>12; }
        };
        long retryAt=Long.MAX_VALUE;
    }

    private static List<Batch> batches(String source,Appearance.Mesh mesh,Appearance.Layer hint,int hidden) {
        long generation=Appearance.generation(), now=System.nanoTime();
        if(meshGeneration!=generation) { renderMeshes.clear(); meshGeneration=generation; }
        RenderMeshes cached=renderMeshes.computeIfAbsent(mesh,ignored->new RenderMeshes());
        if(now>=cached.retryAt) { cached.masks.clear(); cached.retryAt=Long.MAX_VALUE; }
        List<Batch> result=cached.masks.get(hidden);
        if(result!=null) return result;
        Map<RenderType,Batch> groups=new LinkedHashMap<>();
        for(Appearance.Face face:mesh.visibleFaces(hidden)) {
            Material selected=material(source,face.texture);
            if(selected==null || face.texture!=null && selected==fallbackMaterial)
                cached.retryAt=Math.min(cached.retryAt,now+2_000_000_000L);
            if(selected==null) continue;
            Appearance.Layer layer=Appearance.layer(mesh,face,hint,selected.pixels.translucent,selected.pixels.cutout);
            RenderType type=selected.layers.computeIfAbsent(layer,key->PlaceholderLayers.type(selected.location,key));
            groups.computeIfAbsent(type,key->new Batch(key,layer)).faces.add(face);
        }
        result=new ArrayList<>(groups.values());
        result.sort(java.util.Comparator.comparing(batch->batch.layer));
        cached.masks.put(hidden,result);
        return result;
    }

    private static final class Material {
        final ResourceLocation location;
        final DynamicTexture texture;
        final AppearanceTexture pixels;
        final Map<Appearance.Layer,RenderType> layers=new EnumMap<>(Appearance.Layer.class);
        Material(byte[] png) throws IOException {
            pixels = new AppearanceTexture(png);
            NativeImage image = new NativeImage(pixels.width, pixels.height, false);
            for (int y = 0; y < pixels.height; y++) for (int x = 0; x < pixels.width; x++)
                image.setPixelRGBA(x, y, pixels.abgr(x, y));
            try(PlaceholderLayers.State state=PlaceholderLayers.capture()) {
                texture = new DynamicTexture(image);
                location = Minecraft.getInstance().getTextureManager().register("nexus_appearance", texture);
            }
        }
    }
    private static final ResourceLocation FALLBACK = new ResourceLocation(ModIdentity.ID, "textures/block/unknown_block.png");
    public static void itemModels(net.minecraftforge.client.event.ModelBakeEvent event) {
        StoredItemModel.install(event.getModelRegistry());
    }
    @SubscribeEvent public static void renderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(Nexus.UNKNOWN_ENTITY.get(), context -> new Blocks());
    }
    @SubscribeEvent public static void reloadSetup(net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            ((net.minecraft.server.packs.resources.ReloadableResourceManager)Minecraft.getInstance().getResourceManager()).registerReloadListener((net.minecraft.server.packs.resources.ResourceManagerReloadListener) manager -> reset());
        });
    }
    private static void reset() {
        if (Features.ITEM_APPEARANCE) ModernItemIcons.reload();
        clearWorldRender();
        exported.clear();
        Appearance.reload();
    }

    static void releaseTexture(ResourceLocation location, DynamicTexture texture) {
        Minecraft.getInstance().getTextureManager().release(location);
        // This version's texture manager deletes the GL name but leaves NativeImage owned by the texture.
        texture.setPixels(null);
    }

    private static void clearWorldRender() {
        ALPHA.clear();
        renderMeshes.clear();
        nativeModels.clear();
        for (Material material : textures.values()) releaseTexture(material.location,material.texture);
        if (fallbackMaterial != null) releaseTexture(fallbackMaterial.location,fallbackMaterial.texture);
        fallbackMaterial = null;
        textures.clear();
    }
    static void tick() {
        Minecraft mc = Minecraft.getInstance();
        if (worldWasOpen && mc.level==null) clearWorldRender();
        worldWasOpen=mc.level!=null;
        if (mc.level != null || (com.nobodiiiii.nexus.bridge.WorldAccess.idle()
                && mc.screen instanceof net.minecraft.client.gui.screens.TitleScreen && mc.getOverlay() == null))
            Appearance.tick(AppearanceClient::bake);
    }
    private static final MetadataSectionSerializer<JsonObject> ANIMATION=new MetadataSectionSerializer<JsonObject>() {
        public String getMetadataSectionName() { return "animation"; }
        public JsonObject fromJson(JsonObject json) { return json; }
    };
    private static Appearance.TextureData resource(String namespace,String path) throws IOException {
        try(Resource resource=Minecraft.getInstance().getResourceManager().getResource(new ResourceLocation(namespace,path))) {
            JsonObject animation=null;
            try { animation=resource.getMetadata(ANIMATION); }
            catch(RuntimeException invalid) { /* retain the PNG */ }
            return new Appearance.TextureData(Appearance.bytes(resource.getInputStream()),animation);
        }
    }
    private static Appearance.Mesh bake(String text) throws Exception {
        Appearance.Resources assets=path -> resource("minecraft",path);
        Appearance.Mesh fluid=com.nobodiiiii.nexus.bridge.PortalFluid.bake(text,false,assets);
        if (fluid != null) return fluid;
        Appearance.Mesh special=com.nobodiiiii.nexus.bridge.PortalSpecial.bake(text,"1.18.2",assets);
        if(special!=null) return special;
        Minecraft mc = Minecraft.getInstance();
        BlockState state = NativeStates.context().decode(text, null, 0);
        if (state == null || state.isAir() || state.getBlock() == Nexus.UNKNOWN.get()) return null;
        BakedModel model = mc.getBlockRenderer().getBlockModel(state);
        Appearance.Mesh mesh = new Appearance.Mesh();
        int biomeTint = AppearanceTint.forState(text);
        List<Direction> sides = new ArrayList<>(Arrays.asList(Direction.values())); sides.add(null);
        RenderType previous=net.minecraftforge.client.MinecraftForgeClient.getRenderType();
        try {
            for(RenderType layer:RenderType.chunkBufferLayers()) {
                if(!ItemBlockRenderTypes.canRenderInLayer(state,layer)) continue;
                net.minecraftforge.client.ForgeHooksClient.setRenderType(layer);
                Appearance.Layer exportedLayer=layer==RenderType.translucent() || layer==RenderType.tripwire()
                        ? Appearance.Layer.TRANSLUCENT : layer==RenderType.solid() ? Appearance.Layer.SOLID : Appearance.Layer.CUTOUT;
                for (Direction side : sides) for (BakedQuad quad : model.getQuads(state, side, new Random(42))) {
                    TextureAtlasSprite sprite = quad.getSprite(); ResourceLocation name = sprite.getName();
                    String texture = exported.get(name);
                    if (texture == null) {
                        texture=Appearance.exportTexture(Appearance.instance(),"textures/"+name.getPath()+".png",false,
                                file -> resource(name.getNamespace(),file));
                        if(!Appearance.isMissingTexture(texture)) exported.put(name, texture);
                    }
                    Appearance.Face face = new Appearance.Face(); face.texture = texture; face.layer=exportedLayer;
                    Direction normal = quad.getDirection(); face.nx = normal.getStepX(); face.ny = normal.getStepY(); face.nz = normal.getStepZ();
                    face.directionalShade = quad.isShade();
                    face.ambientOcclusion = model.useAmbientOcclusion();
                    if (quad.isTinted()) {
                        int tint=quad.getTintIndex(), color=0xffffff;
                        if (biomeTint==0) {
                            try { color=mc.getBlockColors().getColor(state,null,null,tint); }
                            catch (RuntimeException needsWorld) { color=0xffffff; }
                        }
                        AppearanceTint.apply(face,tint,biomeTint,color);
                    }
                    int[] data = quad.getVertices(); int stride = data.length / 4;
                    for (int i=0;i<4;i++) {
                        for(int j=0;j<3;j++) face.vertices[i*5+j] = Float.intBitsToFloat(data[i*stride+j]);
                        face.vertices[i*5+3] = (Float.intBitsToFloat(data[i*stride+4])-sprite.getU0())/(sprite.getU1()-sprite.getU0());
                        face.vertices[i*5+4] = (Float.intBitsToFloat(data[i*stride+5])-sprite.getV0())/(sprite.getV1()-sprite.getV0());
                    }
                    mesh.faces.add(face);
                }
            }
        } finally { net.minecraftforge.client.ForgeHooksClient.setRenderType(previous); }
        mesh.occludes = state.isSolidRender(mc.level == null ? net.minecraft.world.level.EmptyBlockGetter.INSTANCE : mc.level,
                mc.player == null ? net.minecraft.core.BlockPos.ZERO : mc.player.blockPosition());
        return mesh;
    }
    private static Material material(String source, String id) {
        Material found = id == null ? fallbackMaterial : textures.get(id);
        if (found != null) return found;
        try {
            if (id == null) {
                fallbackMaterial = new Material(Appearance.bytes(Minecraft.getInstance().getResourceManager().getResource(FALLBACK).getInputStream()));
                return fallbackMaterial;
            }
            byte[] png = Appearance.image(source,id);
            if (png == null) return material(source,null);
            Material result = new Material(png); textures.put(id,result); return result;
        } catch (IOException error) { return null; }
    }
    static void draw(String source,String state,PoseStack pose,MultiBufferSource buffers,int light,int overlay,int hidden) {
        AppearanceQueue<RenderType> alpha=new AppearanceQueue<>();
        draw(source,Appearance.get(source,state),Appearance.layerHint(state),pose,buffers,light,hidden,0,alpha,0,0,0);
        VertexConsumer[] active=new VertexConsumer[1];
        alpha.draw(type->active[0]=buffers.getBuffer(type),
                (type,face)->vertex(active[0],pose.last().pose(),face.vertices,face.color,face.alpha,face.light),()->{});
    }

    private static void draw(String source,Appearance.Mesh mesh,Appearance.Layer hint,PoseStack pose,MultiBufferSource buffers,
                             int light,int hidden,long biomeColors,AppearanceQueue<RenderType> alpha,double x,double y,double z) {
        if(mesh==null) mesh=CUBE;
        for(Batch batch:batches(source,mesh,hint,hidden)) {
            if(batch.layer==Appearance.Layer.TRANSLUCENT) {
                for(Appearance.Face face:batch.faces)
                    alpha.add(batch.type,face.vertices,x,y,z,Appearance.shaded(mesh,face,biomeColors),255,light);
            } else {
                VertexConsumer out=buffers.getBuffer(batch.type);
                for(Appearance.Face face:batch.faces)
                    vertex(out,pose.last().pose(),face.vertices,Appearance.shaded(mesh,face,biomeColors),255,light);
            }
        }
    }

    private static final class AlphaBuffer {
        static final BufferBuilder INSTANCE=new BufferBuilder(256);
    }

    static void flushAlpha(PoseStack pose) {
        if(ALPHA.isEmpty()) return;
        BufferBuilder out=AlphaBuffer.INSTANCE;
        RenderType[] active=new RenderType[1];
        ALPHA.draw(type->{ active[0]=type; out.begin(type.mode(),type.format()); },
                (type,face)->vertex(out,pose.last().pose(),face.vertices,face.color,face.alpha,face.light),
                ()->endTwitchBuffer(active[0],out));
    }

    private static void vertex(VertexConsumer out,com.mojang.math.Matrix4f pose,float[] points,int color,int alpha,int light) {
        for(int i=0;i<20;i+=5) {
            VertexConsumer vertex=out.vertex(pose,points[i],points[i+1],points[i+2])
                    .color(color>>16&255,color>>8&255,color&255,alpha).uv(points[i+3],points[i+4]).uv2(light);
        vertex.normal(0,1,0);
            vertex.endVertex();
        }
    }
    private static final Appearance.Mesh CUBE = makeFallback();
    private static Appearance.Mesh fallback() { return CUBE; }
    private static Appearance.Mesh makeFallback() {
        Appearance.Mesh mesh = new Appearance.Mesh();
        mesh.layer=Appearance.Layer.SOLID;
        float[][] faces={{0,0,0, 0,0,1, 0,1,1, 0,1,0},{1,0,1, 1,0,0, 1,1,0, 1,1,1},{0,0,1, 0,0,0, 1,0,0, 1,0,1},{0,1,0, 0,1,1, 1,1,1, 1,1,0},{1,0,0, 0,0,0, 0,1,0, 1,1,0},{0,0,1, 1,0,1, 1,1,1, 0,1,1}};
        int[][] normals={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
        for(int n=0;n<6;n++){Appearance.Face f=new Appearance.Face();f.nx=normals[n][0];f.ny=normals[n][1];f.nz=normals[n][2];for(int i=0;i<4;i++){for(int j=0;j<3;j++)f.vertices[i*5+j]=faces[n][i*3+j];f.vertices[i*5+3]=(i==1||i==2)?1:0;f.vertices[i*5+4]=i<2?1:0;}mesh.faces.add(f);}return mesh;
    }
    private static int hidden(Nexus.UnknownEntity tile) {
        if(tile.getLevel()==null)return 0;int mask=0;
        for(Direction side:DIRECTIONS){
            net.minecraft.core.BlockPos pos=NEIGHBOR.set(tile.getBlockPos().getX()+side.getStepX(),tile.getBlockPos().getY()+side.getStepY(),tile.getBlockPos().getZ()+side.getStepZ());
            if(tile.getLevel().getBlockState(pos).isSolidRender(tile.getLevel(),pos))mask|=1<<side.get3DDataValue();
            else { net.minecraft.world.level.block.entity.BlockEntity neighbor=tile.getLevel().getBlockEntity(pos);
                if(neighbor instanceof Nexus.UnknownEntity){Nexus.UnknownEntity other=(Nexus.UnknownEntity)neighbor;
                    Appearance.Mesh mesh=model(other).mesh;
                    if(mesh!=null&&mesh.occludes)mask|=1<<side.get3DDataValue();
                }
            }
        }return mask;
    }
    static boolean flushTwitchAt(net.minecraftforge.client.event.RenderLevelStageEvent.Stage stage) {
        return stage == net.minecraftforge.client.event.RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS;
    }
    static void endTwitchBuffer(RenderType type, BufferBuilder buffer) {
        type.end(buffer, 0, 0, 0);
    }
    private static long biomeColors(Nexus.UnknownEntity tile, Appearance.Mesh mesh) {
        int mask = mesh == null ? 0 : mesh.biomeTints();
        if (mask == 0 || tile.getLevel() == null) return 0;
        int grass = (mask & AppearanceTint.GRASS) == 0 ? 0 : BiomeColors.getAverageGrassColor(tile.getLevel(), tile.getBlockPos());
        int foliage = (mask & AppearanceTint.FOLIAGE) == 0 ? 0 : BiomeColors.getAverageFoliageColor(tile.getLevel(), tile.getBlockPos());
        return AppearanceTint.pack(grass, foliage);
    }
    public static final class Blocks implements BlockEntityRenderer<Nexus.UnknownEntity> {
        public void render(Nexus.UnknownEntity tile, float partial, PoseStack pose, MultiBufferSource buffers, int light, int overlay) {
            LocalModel model = model(tile);
            int mask = hidden(tile);
            long biomeColors = biomeColors(tile, model.mesh);
            net.minecraft.world.phys.Vec3 eye=Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
            draw(model.source,model.mesh,model.hint,pose,buffers,light,mask,biomeColors,ALPHA,
                    tile.getBlockPos().getX()-eye.x,tile.getBlockPos().getY()-eye.y,tile.getBlockPos().getZ()-eye.z);
        }
    }
    public static final class UnknownItem extends BlockItem {
        public UnknownItem() { super(Nexus.UNKNOWN.get(), new Item.Properties()); }
        @Override public void initializeClient(java.util.function.Consumer<IItemRenderProperties> consumer) {
            consumer.accept(new IItemRenderProperties() { public BlockEntityWithoutLevelRenderer getCustomRenderer() { return Items.INSTANCE; } });
        }
    }
    public static final class Items extends BlockEntityWithoutLevelRenderer {
        static final Items INSTANCE = new Items();
        Items() { super(Minecraft.getInstance().getBlockEntityRenderDispatcher(), Minecraft.getInstance().getEntityModels()); }
        @Override public void renderByItem(ItemStack stack, net.minecraft.client.renderer.block.model.ItemTransforms.TransformType context, PoseStack pose, MultiBufferSource buffers, int light, int overlay) {
            CompoundTag tag = stack.getTagElement("BlockEntityTag");
            draw(tag == null ? "" : tag.getString("SourceInstance"), tag == null ? "" : tag.getString("OriginalState"), pose,buffers,light,overlay,0);
        }
    }
}
