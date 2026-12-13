package com.nobodiiiii.nexus.box;

import net.minecraft.core.BlockPos;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Locale;

public final class ZoneProxyBlock extends Block implements EntityBlock {
    public enum Shape implements StringRepresentable {
        EMPTY(Shapes.empty()), FULL(Shapes.block()), SLAB_BOTTOM(Block.box(0, 0, 0, 16, 8, 16)),
        SLAB_TOP(Block.box(0, 8, 0, 16, 16, 16)), PASSABLE(Shapes.empty());

        final VoxelShape collision;
        private final String serialized = name().toLowerCase(Locale.ROOT);
        Shape(VoxelShape collision) { this.collision = collision; }
        @Override public String getSerializedName() { return serialized; }
    }

    public static final EnumProperty<Shape> SHAPE = EnumProperty.create("shape", Shape.class);
    public static final BooleanProperty OPAQUE = BooleanProperty.create("opaque");
    public static final IntegerProperty LIGHT = IntegerProperty.create("light", 0, 15);
    public static final BooleanProperty HAS_CAP = BooleanProperty.create("has_cap");
    public static final BooleanProperty DORMANT = BooleanProperty.create("dormant");

    public ZoneProxyBlock() {
        super(BoxPlatform.proxyProperties().strength(-1, 3_600_000).noOcclusion()
            .isViewBlocking((state, level, pos) -> false).isSuffocating((state, level, pos) -> false)
            .lightLevel(state -> state.getValue(LIGHT)));
        registerDefaultState(stateDefinition.any().setValue(SHAPE, Shape.FULL).setValue(OPAQUE, false)
            .setValue(LIGHT, 0).setValue(HAS_CAP, false).setValue(DORMANT, true));
    }

    public BlockState projection(ProxyBlockFlags flags, boolean boundary, boolean dormant) {
        if (flags.presence() != ProxyBlockFlags.Presence.PROXY) throw new IllegalArgumentException("空气不用占位方块");
        return defaultBlockState().setValue(SHAPE, Shape.valueOf(flags.collisionShape().name())).setValue(OPAQUE, flags.opaque())
            .setValue(LIGHT, flags.lightLevel()).setValue(HAS_CAP, flags.needsBlockEntity(boundary)).setValue(DORMANT, dormant);
    }

    @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(SHAPE, OPAQUE, LIGHT, HAS_CAP, DORMANT);
    }

    @Override public RenderShape getRenderShape(BlockState state) {
        return state.getValue(DORMANT) ? RenderShape.MODEL : RenderShape.INVISIBLE;
    }

    @Override public VoxelShape getOcclusionShape(BlockState state, BlockGetter level, BlockPos pos) { return Shapes.empty(); }

    @Override public int getLightBlock(BlockState state, BlockGetter level, BlockPos pos) {
        return state.getValue(OPAQUE) ? 15 : 0;
    }

    @Override public VoxelShape getCollisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        return state.getValue(SHAPE).collision;
    }

    @Override public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        Shape shape = state.getValue(SHAPE);
        return shape == Shape.PASSABLE ? Shapes.block() : shape.collision;
    }

    @Override public PushReaction getPistonPushReaction(BlockState state) { return PushReaction.BLOCK; }

    @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return state.getValue(HAS_CAP) ? new ZoneProxyBlockEntity(pos, state) : null;
    }
}
