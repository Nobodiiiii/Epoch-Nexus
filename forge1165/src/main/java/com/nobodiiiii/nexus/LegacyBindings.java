package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.FrameWorker;
import com.nobodiiiii.nexus.gpu.WglWorker;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.*;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.server.ServerWorld;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

final class LegacyBindings {
    static final String VERSION = "1.16.5";
    private LegacyBindings() {}

    static String loader(boolean lwjgl3) { return "Forge"; }
    static void validate(boolean lwjgl3) throws IOException {
        if (!lwjgl3 || !org.lwjgl.opengl.GL.getCapabilities().OpenGL32)
            throw new IOException("Epoch Nexus requires LWJGL 3 and OpenGL 3.2");
    }
    static Path home(Minecraft mc) { return mc.gameDirectory.toPath(); }
    static boolean hasLevel(Minecraft mc) { return mc.level != null; }
    static boolean inOverworld(Minecraft mc) { return hasLevel(mc) && mc.level.dimension() == World.OVERWORLD; }
    static String playerName(ServerPlayerEntity player) { return player.getGameProfile().getName(); }
    static MinecraftServer server(ServerPlayerEntity player) { return player.getServer(); }
    static void observerHome(ServerPlayerEntity player, ServerWorld level, net.minecraft.nbt.CompoundNBT observer,
                             com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point home) {
        observer.remove("RootVehicle");
        String dimension=level.dimension().location().toString();
        if (dimension.equals(observer.getString("Dimension"))) return;
        observer.putString("Dimension",dimension);
        net.minecraft.nbt.ListNBT position=new net.minecraft.nbt.ListNBT();
        position.add(net.minecraft.nbt.DoubleNBT.valueOf(home.x));
        position.add(net.minecraft.nbt.DoubleNBT.valueOf(home.y));
        position.add(net.minecraft.nbt.DoubleNBT.valueOf(home.z));
        observer.put("Pos",position);
        player.setPos(home.x,home.y,home.z);
    }
    static void executeInput(Minecraft mc,Runnable task) { mc.execute(task); }
    static boolean visible(Minecraft mc) {
        return org.lwjgl.glfw.GLFW.glfwGetWindowAttrib(mc.getWindow().getWindow(),org.lwjgl.glfw.GLFW.GLFW_VISIBLE)!=0;
    }
    static List<String> lines(net.minecraft.client.gui.FontRenderer font,String text,int width) {
        List<String> lines=new java.util.ArrayList<>();
        for (net.minecraft.util.IReorderingProcessor line : font.split(new net.minecraft.util.text.StringTextComponent(text),width)) {
            StringBuilder value=new StringBuilder();
            line.accept((i,style,code) -> { value.appendCodePoint(code); return true; });
            lines.add(value.toString());
        }
        return lines;
    }
    static void stopBackground(Minecraft mc) {
        for (SoundCategory category:new SoundCategory[]{SoundCategory.MUSIC,SoundCategory.WEATHER,SoundCategory.AMBIENT})
            mc.getSoundManager().stop(null,category);
    }
    static void listen(Object handler,Object entity,float partial) {
        Minecraft mc=Minecraft.getInstance();
        if (entity instanceof Entity) mc.gameRenderer.getMainCamera().setup(mc.level,(Entity)entity,false,false,partial);
        ((net.minecraft.client.audio.SoundHandler)handler).updateSource(mc.gameRenderer.getMainCamera());
    }
    static ZoneMapSurface.Column mapColumn(Minecraft mc,int cx,int cz) {
        if (!inOverworld(mc)) return null;
        net.minecraft.world.chunk.Chunk chunk=mc.level.getChunkSource().getChunk(cx,cz,
            net.minecraft.world.chunk.ChunkStatus.FULL,false);
        if (chunk==null) return null;
        return new ZoneMapSurface.Column(0) {
            private final BlockPos.Mutable pos=new BlockPos.Mutable();
            @Override int top(int x,int z) {
                return Math.min(255,chunk.getHeight(net.minecraft.world.gen.Heightmap.Type.WORLD_SURFACE,x&15,z&15));
            }
            @Override int color(int x,int y,int z) {
                net.minecraft.block.BlockState state=chunk.getBlockState(pos.set(x,y,z));
                if (state.getBlock()==LegacyContent.PROXY) return UNKNOWN;
                net.minecraft.block.material.MaterialColor color=state.getMapColor(mc.level,pos);
                return color==net.minecraft.block.material.MaterialColor.NONE ? CLEAR : color.col;
            }
        };
    }
    static boolean modelMatches(Minecraft mc, int x, int y, int z, Object state) {
        if (mc.level == null) return false;
        net.minecraft.world.chunk.Chunk chunk = mc.level.getChunkSource().getChunk(x >> 4,z >> 4,
            net.minecraft.world.chunk.ChunkStatus.FULL,false);
        return chunk != null && chunk.getBlockState(new BlockPos(x,y,z)) == state;
    }
    static boolean replaced(Minecraft mc, int x, int y, int z) {
        BlockPos pos = new BlockPos(x,y,z);
        if (!mc.level.hasChunkAt(pos)) return false;
        net.minecraft.block.BlockState state = mc.level.getBlockState(pos);
        return !state.isAir() && state.getBlock() != LegacyContent.PROXY;
    }
    static PlayerEntity clientPlayer(Minecraft mc) { return mc.player; }
    static void displaySlot(PlayerInventory inventory, int slot, ItemStack stack) { inventory.items.set(slot, stack); }
    static void disconnect(Minecraft mc) { if (mc.level != null) mc.level.disconnect(); }
    static World world(Entity e) { return e.level; }
    static Entity rootVehicle(Entity e) { return e.getRootVehicle(); }
    static boolean drawBlockActor(Minecraft mc, TileEntity tile, ZoneBounds bounds, boolean special) {
        BlockPos pos = tile.getBlockPos();
        return tile.getLevel() != mc.level || special == bounds.ownsBlock(pos.getX(),pos.getY(),pos.getZ());
    }
    static ServerWorld overworld(MinecraftServer server) { return server.overworld(); }
    static ServerPlayerEntity player(MinecraftServer server) {
        List<ServerPlayerEntity> players = server.getPlayerList().getPlayers();
        return players.size() == 1 ? players.get(0) : null;
    }
    static FrameWorker worker(boolean lwjgl3) { return new WglWorker(); }
    static float master(Minecraft mc) { return mc.options.getSoundSourceVolume(SoundCategory.MASTER); }
    static void master(Minecraft mc, float value) { mc.getSoundManager().updateSourceVolume(SoundCategory.MASTER,value); }
    static double eyeOffset(Entity e) { return e.getEyeHeight(); }
    static void projectBody(Entity player,ZoneFrameSync.Sample sample) {
        player.setPosRaw(sample.playerX(),sample.playerY(),sample.playerZ());
        player.xo=player.xOld=sample.player().oldX();
        player.yo=player.yOld=sample.player().oldY();
        player.zo=player.zOld=sample.player().oldZ();
    }
    static Entity view(Minecraft mc) { return mc.getCameraEntity(); }
}
