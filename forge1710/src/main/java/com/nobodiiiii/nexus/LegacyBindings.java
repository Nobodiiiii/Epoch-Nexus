package com.nobodiiiii.nexus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.SoundCategory;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.World;
import net.minecraft.world.EnumDifficulty;
import net.minecraft.world.GameRules;
import net.minecraft.world.WorldServer;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import net.minecraftforge.common.ForgeChunkManager;

final class LegacyBindings {
    static final String VERSION = "1.7.10";
    private LegacyBindings() {}

    static String loader(boolean lwjgl3) { return "Forge"; }
    static void validate(boolean lwjgl3) throws IOException {
        if (!lwjgl3) throw new IOException("Minecraft 1.7.10 requires LWJGL3ify and the GTNH OpenGL environment");
        // The SDL event thread owns the HWND. A synchronous SetWindowPos on the render
        // thread would wait for an event pump that only runs on the next frame.
        try {
            RenderGl.api = new AngelicaGl();
            Class<?> owner = Class.forName("me.eigenraven.lwjgl3ify.client.MainThreadExec");
            java.lang.reflect.Method run = owner.getMethod("runOnMainThread", Runnable.class);
            NativeGpuBridge.windowThread(action -> {
                try { run.invoke(null, action); }
                catch (ReflectiveOperationException failed) {
                    throw new IllegalStateException("Cannot dispatch to the LWJGL3ify window thread", failed);
                }
            });
        } catch (ReflectiveOperationException missing) {
            throw new IOException("LWJGL3ify with OpenGL and the SDL event thread is required", missing);
        }
    }
    static final String VEHICLE = "Riding";
    static String playerName(EntityPlayerMP player) { return player.getCommandSenderName(); }
    static MinecraftServer server(EntityPlayerMP player) { return player.mcServer; }
    static int dimension(WorldServer level) { return level.provider.dimensionId; }
    static void observerHome(EntityPlayerMP player,WorldServer level,net.minecraft.nbt.NBTTagCompound observer,
                             com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point home) {
        observer.removeTag(VEHICLE);
        if (player.dimension!=dimension(level)) {
            player.dimension=dimension(level);
            player.setPosition(home.x,home.y,home.z);
            observer.setInteger("Dimension",player.dimension);
            net.minecraft.nbt.NBTTagList pos=new net.minecraft.nbt.NBTTagList();
            pos.appendTag(new net.minecraft.nbt.NBTTagDouble(home.x));
            pos.appendTag(new net.minecraft.nbt.NBTTagDouble(home.y));
            pos.appendTag(new net.minecraft.nbt.NBTTagDouble(home.z));
            observer.setTag("Pos",pos);
        }
    }
    static Path home(Minecraft mc) { return mc.mcDataDir.toPath(); }
    static boolean hasLevel(Minecraft mc) { return mc.theWorld != null; }
    static boolean inOverworld(Minecraft mc) { return hasLevel(mc) && mc.theWorld.provider.dimensionId == 0; }
    static ZoneMapSurface.Column mapColumn(Minecraft mc, int cx, int cz) {
        if (!inOverworld(mc)) return null;
        net.minecraft.world.chunk.Chunk chunk=mc.theWorld.getChunkProvider().provideChunk(cx,cz);
        if (chunk==null || chunk instanceof net.minecraft.world.chunk.EmptyChunk) return null;
        return new ZoneMapSurface.Column(0) {
            @Override int top(int x,int z) { return Math.min(255,chunk.getHeightValue(x & 15,z & 15)); }
            @Override int color(int x,int y,int z) {
                net.minecraft.world.chunk.storage.ExtendedBlockStorage section=chunk.getBlockStorageArray()[y >> 4];
                if (section==null || section.isEmpty()) return CLEAR;
                net.minecraft.block.Block block=section.getBlockByExtId(x&15,y&15,z&15);
                if (block==LegacyContent.PROXY) return UNKNOWN;
                net.minecraft.block.material.MapColor color=block.getMapColor(section.getExtBlockMetadata(x&15,y&15,z&15));
                return color==net.minecraft.block.material.MapColor.airColor ? CLEAR : color.colorValue;
            }
        };
    }
    static boolean modelMatches(Minecraft mc, int x, int y, int z, Object state) {
        return mc.theWorld != null && mc.theWorld.blockExists(x,y,z)
            && net.minecraft.block.Block.getIdFromBlock(mc.theWorld.getBlock(x,y,z)) == ((Integer)state >> 4)
            && mc.theWorld.getBlockMetadata(x,y,z) == ((Integer)state & 15);
    }
    static boolean replaced(Minecraft mc, int x, int y, int z) {
        if (!mc.theWorld.blockExists(x, y, z)) return false;
        net.minecraft.block.Block block = mc.theWorld.getBlock(x, y, z);
        return block != LegacyBlocks.AIR && block != LegacyContent.PROXY;
    }
    static final java.util.concurrent.ConcurrentLinkedQueue<Runnable> INPUT_TASKS = new java.util.concurrent.ConcurrentLinkedQueue<>();
    static EntityPlayer clientPlayer(Minecraft mc) { return mc.thePlayer; }
    static void executeInput(Minecraft mc, Runnable work) { INPUT_TASKS.offer(work); }
    static void displaySlot(net.minecraft.entity.player.InventoryPlayer inventory, int slot, net.minecraft.item.ItemStack item) {
        inventory.mainInventory[slot] = item;
    }
    static void disconnect(Minecraft mc) { if (hasLevel(mc)) mc.theWorld.sendQuittingDisconnectingPacket(); }
    static World world(Entity entity) { return entity.worldObj; }
    static Entity rootVehicle(Entity entity) {
        while (entity.ridingEntity != null) entity = entity.ridingEntity;
        return entity;
    }
    static boolean drawBlockActor(Minecraft mc, net.minecraft.tileentity.TileEntity tile,
                                  com.nobodiiiii.nexus.zone.ZoneBounds bounds, boolean special) {
        return tile.getWorldObj() != mc.theWorld || special == bounds.ownsBlock(tile.xCoord, tile.yCoord, tile.zCoord);
    }
    static WorldServer overworld(MinecraftServer server) { return server.worldServerForDimension(0); }
    static EntityPlayerMP player(MinecraftServer server) {
        List<?> list = server.getConfigurationManager().playerEntityList;
        return list.size() == 1 ? (EntityPlayerMP) list.get(0) : null;
    }
    private static final java.util.Map<ForgeChunkManager.Ticket,java.util.Set<ChunkKey>> temporary =
        new java.util.WeakHashMap<>();
    private static final class Unloads {
        static final java.lang.reflect.Field QUEUE=cpw.mods.fml.relauncher.ReflectionHelper.findField(
            net.minecraft.world.gen.ChunkProviderServer.class,"chunksToUnload","field_73248_b");
        static boolean queued(WorldServer world,net.minecraft.world.ChunkCoordIntPair pos) {
            try {
                return ((java.util.Set<?>)QUEUE.get(world.theChunkProviderServer)).contains(
                    net.minecraft.world.ChunkCoordIntPair.chunkXZ2Int(pos.chunkXPos,pos.chunkZPos));
            } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot read native unload queue",failure); }
        }
    }
    static void pin(ForgeChunkManager.Ticket ticket, ChunkKey column, boolean keep) {
        net.minecraft.world.ChunkCoordIntPair pos = new net.minecraft.world.ChunkCoordIntPair(column.x, column.z);
        WorldServer world=(WorldServer)ticket.world;
        boolean watched=world.getPlayerManager().func_152621_a(column.x,column.z);
        if (keep) {
            LegacyBox box=LegacyHooks.box(world);
            if (box!=null && box.peerTicket(column) && (watched || !LegacyBlocks.loaded(world,column.x,column.z)
                    || Unloads.queued(world,pos)))
                temporary.computeIfAbsent(ticket,t->new java.util.HashSet<>()).add(column);
            ForgeChunkManager.forceChunk(ticket,pos);
            if (!world.getPersistentChunks().containsEntry(pos,ticket))
                throw new IllegalStateException("Forge 未确认区块加载票 " + column);
            return;
        }
        ForgeChunkManager.unforceChunk(ticket,pos);
        if (world.getPersistentChunks().containsEntry(pos,ticket))
            throw new IllegalStateException("Forge 未撤销区块加载票 " + column);
        java.util.Set<ChunkKey> held=temporary.get(ticket);
        if (held==null || !held.remove(column) || watched || world.getPersistentChunks().containsKey(pos)) return;
        if (LegacyBlocks.loaded(world,column.x,column.z))
            world.theChunkProviderServer.unloadChunksIfNotNearSpawn(column.x,column.z);
    }

    static boolean rule(GameRules rules, String key) { return rules.getGameRuleBooleanValue(key); }
    static int intRule(GameRules rules, String key) {
        try { return Integer.parseInt(rules.getGameRuleStringValue(key)); }
        catch (NumberFormatException ignored) { return 0; }
    }
    static int randomTicks(GameRules rules) { return 3; }
    static int clearWeather(net.minecraft.world.storage.WorldInfo info) { return 0; }
    static void clearWeather(net.minecraft.world.storage.WorldInfo info, int ticks) {}
    static void defaultMode(net.minecraft.world.storage.WorldInfo info, int id) {
        info.setGameType(net.minecraft.world.WorldSettings.GameType.getByID(id));
    }
    static int difficulty(WorldServer level) { return level.difficultySetting.ordinal(); }
    static boolean locked(WorldServer level) { return false; }
    static void difficulty(WorldServer level, int id, boolean locked) { level.difficultySetting = EnumDifficulty.values()[id]; }
    static float thunder(WorldServer level) { return level.getWeightedThunderStrength(1); }
    static void syncWeather(WorldServer level, boolean wasRaining, float oldRain, float oldThunder,
                            float newRain, float newThunder) {
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) return;
        int dim = dimension(level);
        net.minecraft.server.management.ServerConfigurationManager players = server.getConfigurationManager();
        boolean isRaining = level.isRaining();
        boolean rainChanged = Math.abs(newRain - oldRain) > 1.0E-4F;
        boolean thunderChanged = Math.abs(newThunder - oldThunder) > 1.0E-4F;
        if (rainChanged) {
            players.sendPacketToAllPlayersInDimension(
                new net.minecraft.network.play.server.S2BPacketChangeGameState(7, newRain), dim);
        }
        if (thunderChanged) {
            players.sendPacketToAllPlayersInDimension(
                new net.minecraft.network.play.server.S2BPacketChangeGameState(8, newThunder), dim);
        }
        if (wasRaining != isRaining) {
            players.sendPacketToAllPlayersInDimension(
                new net.minecraft.network.play.server.S2BPacketChangeGameState(wasRaining ? 2 : 1, 0.0F), dim);
            if (!rainChanged) {
                players.sendPacketToAllPlayersInDimension(
                    new net.minecraft.network.play.server.S2BPacketChangeGameState(7, newRain), dim);
            }
            if (!thunderChanged) {
                players.sendPacketToAllPlayersInDimension(
                    new net.minecraft.network.play.server.S2BPacketChangeGameState(8, newThunder), dim);
            }
        }
    }
    static com.nobodiiiii.nexus.gpu.FrameWorker worker(boolean lwjgl3) throws Exception {
        return new com.nobodiiiii.nexus.gpu.AngelicaWorker();
    }
    static net.minecraft.client.gui.ScaledResolution scale(Minecraft mc) {
        return new net.minecraft.client.gui.ScaledResolution(mc, mc.displayWidth, mc.displayHeight);
    }
    static boolean background(net.minecraft.client.audio.ISound sound) {
        net.minecraft.client.audio.SoundEventAccessorComposite event=Minecraft.getMinecraft().getSoundHandler()
            .getSound(sound.getPositionedSoundLocation());
        if (event==null) return false;
        SoundCategory category=event.getSoundCategory();
        return category==SoundCategory.MUSIC || category==SoundCategory.WEATHER || category==SoundCategory.AMBIENT;
    }
    static void stopBackground(Minecraft mc) {
        net.minecraft.client.audio.SoundHandler handler=mc.getSoundHandler();
        java.lang.reflect.Field manager=com.nobodiiiii.nexus.bridge.NativeField.find("sound manager",
            net.minecraft.client.audio.SoundHandler.class,"sndManager","field_147694_f");
        java.lang.reflect.Field playing=com.nobodiiiii.nexus.bridge.NativeField.find("playing sounds",
            net.minecraft.client.audio.SoundManager.class,"playingSounds","field_148629_h");
        if (manager==null || playing==null) return;
        try {
            for (Object value:((java.util.Map<?,?>)playing.get(manager.get(handler))).values().toArray()) {
                net.minecraft.client.audio.ISound sound=(net.minecraft.client.audio.ISound)value;
                if (background(sound)) handler.stopSound(sound);
            }
        } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot inspect playing sounds",failure); }
    }
    static void listen(Object handler,Object entity,float partial) {
        ((net.minecraft.client.audio.SoundHandler)handler).setListener((EntityPlayer)entity,partial);
    }
    static void projectBody(Entity player,ZoneFrameSync.Sample sample) {
        double offset=(double)player.yOffset-player.ySize;
        player.posX=sample.playerX();
        player.posY=sample.playerY()+offset;
        player.posZ=sample.playerZ();
        player.prevPosX=player.lastTickPosX=sample.player().oldX();
        player.prevPosY=player.lastTickPosY=sample.player().oldY()+offset;
        player.prevPosZ=player.lastTickPosZ=sample.player().oldZ();
    }
    static double eyeOffset(Entity entity) { return 1.62 - entity.yOffset; }
    static Entity view(Minecraft mc) { return mc.renderViewEntity; }
    static void flush(WorldServer level) throws InterruptedException {
        // Retain Anvil's open region handles. The full vanilla unload also closes unrelated worlds' caches.
        net.minecraft.world.storage.ThreadedFileIOBase.threadedIOInstance.waitForFinish();
    }
}
