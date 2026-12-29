package com.nobodiiiii.nexus;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.Uninterruptibles;
import net.minecraft.client.Minecraft;
import net.minecraft.util.SoundCategory;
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
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraftforge.common.ForgeChunkManager;

final class LegacyBindings {
    static final String VERSION = "1.12.2";
    private LegacyBindings() {}

    static String loader(boolean lwjgl3) { return lwjgl3 ? "Cleanroom" : "Forge"; }
    static void validate(boolean lwjgl3) throws IOException {
        // Both launchers expose the Forge 1.12 API. Select by the GL implementation actually present.
        if (!lwjgl3) RenderGl.api = new ClassicGl();
        if (!lwjgl3 && !org.lwjgl.opengl.GLContext.getCapabilities().OpenGL32)
            throw new IOException("The LWJGL 2 renderer needs OpenGL 3.2");
    }
    static final String VEHICLE = "RootVehicle";
    static String playerName(EntityPlayerMP player) { return player.getName(); }
    static MinecraftServer server(EntityPlayerMP player) { return player.getServer(); }
    static int dimension(WorldServer level) { return level.provider.getDimension(); }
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
    static Path home(Minecraft mc) { return mc.gameDir.toPath(); }
    static boolean hasLevel(Minecraft mc) { return mc.world != null; }
    static boolean inOverworld(Minecraft mc) { return hasLevel(mc) && mc.world.provider.getDimension() == 0; }
    static ZoneMapSurface.Column mapColumn(Minecraft mc, int cx, int cz) {
        if (!inOverworld(mc)) return null;
        net.minecraft.client.multiplayer.WorldClient world = mc.world;
        net.minecraft.world.chunk.Chunk chunk = world.getChunkProvider().getLoadedChunk(cx,cz);
        if (chunk == null) return null;
        return new ZoneMapSurface.Column(0) {
            private final net.minecraft.util.math.BlockPos.MutableBlockPos pos = new net.minecraft.util.math.BlockPos.MutableBlockPos();
            @Override int top(int x, int z) { return Math.min(255,chunk.getHeightValue(x & 15,z & 15)); }
            @Override int color(int x, int y, int z) {
                net.minecraft.world.chunk.storage.ExtendedBlockStorage section = chunk.getBlockStorageArray()[y >> 4];
                if (section == null || section.isEmpty()) return CLEAR;
                net.minecraft.block.state.IBlockState state = section.get(x & 15,y & 15,z & 15);
                if (state.getBlock() == LegacyContent.PROXY) return UNKNOWN;
                net.minecraft.block.material.MapColor color = state.getMapColor(world,pos.setPos(x,y,z));
                return color == net.minecraft.block.material.MapColor.AIR ? CLEAR : color.colorValue;
            }
        };
    }
    static boolean modelMatches(Minecraft mc, int x, int y, int z, Object state) {
        net.minecraft.util.math.BlockPos pos = new net.minecraft.util.math.BlockPos(x,y,z);
        return mc.world != null && mc.world.isBlockLoaded(pos) && mc.world.getBlockState(pos) == state;
    }
    static boolean replaced(Minecraft mc, int x, int y, int z) {
        net.minecraft.util.math.BlockPos pos = new net.minecraft.util.math.BlockPos(x, y, z);
        if (!mc.world.isBlockLoaded(pos)) return false;
        net.minecraft.block.Block block = mc.world.getBlockState(pos).getBlock();
        return block != LegacyBlocks.AIR && block != LegacyContent.PROXY;
    }
    static EntityPlayer clientPlayer(Minecraft mc) { return mc.player; }
    static void executeInput(Minecraft mc, Runnable work) { mc.addScheduledTask(work); }
    static void displaySlot(net.minecraft.entity.player.InventoryPlayer inventory, int slot, net.minecraft.item.ItemStack item) {
        inventory.mainInventory.set(slot, item);
    }
    static void disconnect(Minecraft mc) {
        if (!hasLevel(mc)) return;
        MinecraftServer server = mc.getIntegratedServer();
        // The client lacks getServerThread(). Capture the startup binding before
        // disconnecting, since logout can clear it on the server thread.
        LegacyWorld local = LegacyHooks.integrated();
        mc.world.sendQuittingDisconnectingPacket();
        if (server == null || local == null || local.server != server) return;
        if (!server.isAnvilFileSet() || !server.isServerRunning() || server.isServerStopped()) return;

        // In 1.12, loadWorld(null) calls IntegratedServer.initiateShutdown, which waits
        // for a queued logout task. The disconnect above can end the tick loop first.
        // Run that native shutdown on its own thread so the logout task runs inline.
        Thread owner = local.thread;
        Future<?> shutdown = server.addScheduledTask(() -> {
            if (server.isServerRunning() && !server.isServerStopped()) server.initiateShutdown();
        });
        // If logout won the race, this task may never run. Only the original server
        // thread's termination substitutes for its completion, never a timeout.
        while (!shutdown.isDone() && owner.isAlive())
            Uninterruptibles.joinUninterruptibly(owner, 10, TimeUnit.MILLISECONDS);
        if (shutdown.isDone()) Futures.getUnchecked(shutdown);
    }
    static World world(Entity entity) { return entity.world; }
    static Entity rootVehicle(Entity entity) { return entity.getLowestRidingEntity(); }
    static boolean drawBlockActor(Minecraft mc, net.minecraft.tileentity.TileEntity tile,
                                  com.nobodiiiii.nexus.zone.ZoneBounds bounds, boolean special) {
        if (tile.getWorld() != mc.world) return true;
        net.minecraft.util.math.BlockPos pos = tile.getPos();
        return special == bounds.ownsBlock(pos.getX(), pos.getY(), pos.getZ());
    }
    static WorldServer overworld(MinecraftServer server) { return server.getWorld(0); }
    static EntityPlayerMP player(MinecraftServer server) {
        List<?> list = server.getPlayerList().getPlayers();
        return list.size() == 1 ? (EntityPlayerMP) list.get(0) : null;
    }
    // Forge removes forced keys from the unload queue every tick. Unforcing a
    // ticket does not restore that queue. Do not evict a pre-existing resident
    // merely because its column also had a temporary peer ticket.
    private static final java.util.Map<ForgeChunkManager.Ticket,java.util.Set<ChunkKey>> temporary =
        new java.util.WeakHashMap<>();
    static void pin(ForgeChunkManager.Ticket ticket, ChunkKey column, boolean keep) {
        net.minecraft.util.math.ChunkPos pos = new net.minecraft.util.math.ChunkPos(column.x, column.z);
        WorldServer world=(WorldServer)ticket.world;
        long key=net.minecraft.util.math.ChunkPos.asLong(column.x,column.z);
        if (keep) {
            LegacyBox box=LegacyHooks.box(world);
            if (box!=null && box.peerTicket(column)) {
                net.minecraft.world.chunk.Chunk chunk=world.getChunkProvider().loadedChunks.get(key);
                if (chunk==null || chunk.unloadQueued || world.getPlayerChunkMap().getEntry(column.x,column.z)!=null)
                    temporary.computeIfAbsent(ticket,t->new java.util.HashSet<>()).add(column);
            }
            ForgeChunkManager.forceChunk(ticket, pos);
            if (!world.getPersistentChunks().containsEntry(pos,ticket))
                throw new IllegalStateException("Forge 未确认区块加载票 " + column);
            return;
        }
        ForgeChunkManager.unforceChunk(ticket, pos);
        if (world.getPersistentChunks().containsEntry(pos,ticket))
            throw new IllegalStateException("Forge 未撤销区块加载票 " + column);
        java.util.Set<ChunkKey> held=temporary.get(ticket);
        if (held==null || !held.remove(column) || world.getPlayerChunkMap().getEntry(column.x,column.z)!=null
                || world.getPersistentChunks().containsKey(pos)) return;
        net.minecraft.world.chunk.Chunk chunk=world.getChunkProvider().loadedChunks.get(key);
        if (chunk!=null) world.getChunkProvider().queueUnload(chunk);
    }

    static boolean rule(GameRules rules, String key) { return rules.getBoolean(key); }
    static int intRule(GameRules rules, String key) { return rules.getInt(key); }
    static int randomTicks(GameRules rules) { return rules.getInt("randomTickSpeed"); }
    static int clearWeather(net.minecraft.world.storage.WorldInfo info) { return info.getCleanWeatherTime(); }
    static void clearWeather(net.minecraft.world.storage.WorldInfo info, int ticks) { info.setCleanWeatherTime(ticks); }
    static void defaultMode(net.minecraft.world.storage.WorldInfo info, int id) {
        info.setGameType(net.minecraft.world.GameType.getByID(id));
    }
    static int difficulty(WorldServer level) { return level.getDifficulty().ordinal(); }
    static boolean locked(WorldServer level) { return level.getWorldInfo().isDifficultyLocked(); }
    static void difficulty(WorldServer level, int id, boolean locked) {
        level.getWorldInfo().setDifficulty(EnumDifficulty.values()[id]);
        level.getWorldInfo().setDifficultyLocked(locked);
    }
    static float thunder(WorldServer level) { return level.getThunderStrength(1); }
    static void syncWeather(WorldServer level, boolean wasRaining, float oldRain, float oldThunder,
                            float newRain, float newThunder) {
        MinecraftServer server = level.getMinecraftServer();
        if (server == null) return;
        int dim = level.provider.getDimension();
        net.minecraft.server.management.PlayerList players = server.getPlayerList();
        boolean isRaining = level.isRaining();
        boolean rainChanged = Math.abs(newRain - oldRain) > 1.0E-4F;
        boolean thunderChanged = Math.abs(newThunder - oldThunder) > 1.0E-4F;
        if (rainChanged) {
            players.sendPacketToAllPlayersInDimension(
                new net.minecraft.network.play.server.SPacketChangeGameState(7, newRain), dim);
        }
        if (thunderChanged) {
            players.sendPacketToAllPlayersInDimension(
                new net.minecraft.network.play.server.SPacketChangeGameState(8, newThunder), dim);
        }
        if (wasRaining != isRaining) {
            players.sendPacketToAllPlayersInDimension(
                new net.minecraft.network.play.server.SPacketChangeGameState(wasRaining ? 2 : 1, 0.0F), dim);
            if (!rainChanged) {
                players.sendPacketToAllPlayersInDimension(
                    new net.minecraft.network.play.server.SPacketChangeGameState(7, newRain), dim);
            }
            if (!thunderChanged) {
                players.sendPacketToAllPlayersInDimension(
                    new net.minecraft.network.play.server.SPacketChangeGameState(8, newThunder), dim);
            }
        }
    }
    static com.nobodiiiii.nexus.gpu.FrameWorker worker(boolean lwjgl3) throws Exception {
        if (!lwjgl3) return new com.nobodiiiii.nexus.gpu.Lwjgl2Worker(org.lwjgl.opengl.Display.getDrawable());
        return new com.nobodiiiii.nexus.gpu.WglWorker();
    }
    static net.minecraft.client.gui.ScaledResolution scale(Minecraft mc) {
        return new net.minecraft.client.gui.ScaledResolution(mc);
    }
    static void stopBackground(Minecraft mc) {
        mc.getSoundHandler().stop("", SoundCategory.MUSIC);
        mc.getSoundHandler().stop("", SoundCategory.WEATHER);
        mc.getSoundHandler().stop("", SoundCategory.AMBIENT);
    }
    static void listen(Object handler, Object entity, float partial) {
        ((net.minecraft.client.audio.SoundHandler) handler).setListener((Entity) entity, partial);
    }
    static void projectBody(Entity player,ZoneFrameSync.Sample sample) {
        player.posX=sample.playerX();
        player.posY=sample.playerY();
        player.posZ=sample.playerZ();
        player.prevPosX=player.lastTickPosX=sample.player().oldX();
        player.prevPosY=player.lastTickPosY=sample.player().oldY();
        player.prevPosZ=player.lastTickPosZ=sample.player().oldZ();
    }
    static double eyeOffset(Entity entity) { return entity.getEyeHeight(); }
    static Entity view(Minecraft mc) { return mc.getRenderViewEntity(); }
    static void flush(WorldServer level) throws InterruptedException {
        // Retain Anvil's open region handles. The full vanilla unload also closes unrelated worlds' caches.
        net.minecraft.world.storage.ThreadedFileIOBase.getThreadedIOInstance().waitForFinish();
    }
}
