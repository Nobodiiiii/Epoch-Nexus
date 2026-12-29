package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
import com.nobodiiiii.nexus.box.BlockBoxGuards;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.joml.Vector3f;

import java.util.Map;
import java.util.UUID;

/** No world, launcher or graphics context. The optional main also checks the actual Sable jars. */
final class NeoPlotAudit {
    private static final int X = 20_480_016, Z = 20_551_200;
    private static final UUID ID = UUID.randomUUID();
    private static final Vec3 CENTER = new Vec3(X+.5,64.5,Z+.5);
    private static final Vec3 WORLD = new Vec3(-3.125,88.25,10.75);

    static void verify() throws Exception {
        assert !MovingPlots.enabled();
        com.nobodiiiii.nexus.box.PlotResidencyAudit.verify(MovingPlots::install);
        var area = ZoneBounds.blockBox(X,64,Z,X+2,65,Z+3);
        assert MovingPlots.bind(null,area) == area;
        var pose = new MovingPlots.Pose() {
            public Vec3 local(Vec3 p) { return CENTER.add(p.subtract(WORLD).yRot(-(float)Math.PI/2)); }
            public Vec3 global(Vec3 p) { return WORLD.add(p.subtract(CENTER).yRot((float)Math.PI/2)); }
            public void rotate(PoseStack stack) { stack.mulPose(new org.joml.Quaternionf().rotationY((float)Math.PI/2)); }
        };
        verify(pose);
        var state = PlotModels.description(new TerrainCell.State("minecraft:oak_stairs", Map.of("facing","west")));
        assert TagParser.parseTag(state).getCompound("Properties").getString("facing").equals("west");
    }

    private static void verify(MovingPlots.Pose pose) {
        MovingPlots.install(new MovingPlots.Provider() {
            public boolean reserved(Level level, ChunkPos c) { return c.x >= (X>>4)-1; }
            public UUID id(Level level, ChunkPos c) { return reserved(level,c) && c.x < (X>>4)+2 ? ID : null; }
            public MovingPlots.Pose pose(Level level, ChunkPos c) { return id(level,c) == null ? null : pose; }
            public boolean ensure(ServerLevel level, ChunkPos c, UUID expected) { return expected.equals(id(level,c)); }
            public void ticket(ServerLevel level, UUID id, UUID zone, boolean add) { throw new AssertionError(); }
        });
        try {
            // A guest assembles outside its two overworld columns. A reserved but unallocated
            // plot, ordinary exterior terrain, and the host's explicit masks stay protected.
            var base = ZoneBounds.blockBox(-144,-64,176,-129,319,207);
            var plotCell = new BlockPos(X,64,Z);
            assert !BlockBoxGuards.owns(base, true, plotCell);
            assert BlockBoxGuards.owns(null, base, true, plotCell);
            assert BlockBoxGuards.owns(null, base, true, new BlockPos(-144,70,186));
            assert !BlockBoxGuards.owns(null, base, true, BlockPos.ZERO);
            assert !BlockBoxGuards.owns(null, base, true, plotCell.offset(32,0,0));
            var area = MovingPlots.bind(null, ZoneBounds.blockBox(X,64,Z,X+2,65,Z+3));
            assert area.plotId().equals(ID);
            assert !BlockBoxGuards.owns(null, area, false, plotCell);
            assert !BlockBoxGuards.owns(null, area, true, plotCell.below());
            var support = new BlockPos(X,64,Z);
            assert MovingPlots.allowPlacement(null,ID,support,support.above());
            assert !MovingPlots.allowPlacement(null,UUID.randomUUID(),support,support.above());
            assert !MovingPlots.allowPlacement(null,ID,support,BlockPos.ZERO);
            try {
                MovingPlots.bind(null,ZoneBounds.blockBox(X,64,Z,X+31,65,Z));
                throw new AssertionError("Crossed the plot's outer collar");
            } catch (IllegalArgumentException expected) { }
            var eye = pose.global(CENTER.add(0,0,-3));
            var look = WORLD.subtract(eye).normalize();
            var ray = ZoneCrossInteraction.localRay(pose,eye,look,1.62,5,3,6);
            assert ray.reaches(area,false) && Math.abs(ray.look().z()-1) < 1e-6;
            assert Math.abs(ray.eye().z()-Z+2.5) < 1e-5 && Math.abs(ray.eye().x()-X-.5) < 1e-5;
            assert ZoneTunerClient.pick(null,area,eye,look,4) == area;
            assert ZoneTunerClient.pick(null,area,eye,look,1) == null;
            assert MovingPlots.pickupPosition(null,area,WORLD).distanceTo(CENTER) < 1e-5;
            assert MovingPlots.pickupPosition(null,area,Vec3.ZERO).equals(Vec3.ZERO);
            var stack = new PoseStack();
            pose.rotate(stack);
            var delta = stack.last().pose().transformDirection(new Vector3f(0,0,3));
            assert new Vec3(delta.x,delta.y,delta.z).distanceTo(WORLD.subtract(eye)) < 1e-5;
        } finally { MovingPlots.install(null); }
        assert !BlockBoxGuards.owns(null, ZoneBounds.emptyBox(0,64,0), true, new BlockPos(X,64,Z));
    }

    public static void main(String[] args) throws Exception {
        try {
            RegistryAudit.bootstrap();
            verify();
            var provider = new SablePlots();
            var type = Class.forName("dev.ryanhcode.sable.companion.math.Pose3d");
            var pose = type.getConstructor(Vector3d.class,Quaterniond.class,Vector3d.class,Vector3d.class)
                .newInstance(new Vector3d(WORLD.x,WORLD.y,WORLD.z),new Quaterniond().rotateXYZ(.35,1.21,-.8),
                    new Vector3d(CENTER.x,CENTER.y,CENTER.z),new Vector3d(1));
            verify(provider.transform(pose));
            System.out.println("PASS Sable API, translated and rotated plot picks and camera precision");
            NeoTerrainConsumerAudit.verify();
        } finally { net.minecraft.Util.shutdownExecutors(); }
    }
}
