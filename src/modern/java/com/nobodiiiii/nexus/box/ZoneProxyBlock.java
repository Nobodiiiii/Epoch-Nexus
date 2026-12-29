package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.MovingPlots;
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

public final class ZoneProxyBlock extends BoxPlatform.PickTarget implements EntityBlock {
    public enum Shape implements StringRepresentable {
        EMPTY(Shapes.empty()), FULL(Shapes.block()), SLAB_BOTTOM(Block.box(0, 0, 0, 16, 8, 16)),
        SLAB_TOP(Block.box(0, 8, 0, 16, 16, 16)), PASSABLE(Shapes.empty()),
        WET_EMPTY(EMPTY), WET_FULL(FULL), WET_SLAB_BOTTOM(SLAB_BOTTOM), WET_SLAB_TOP(SLAB_TOP), WET_PASSABLE(PASSABLE),
        WATER(EMPTY), LAVA(EMPTY);

        final VoxelShape collision;
        final Shape base;
        private final String serialized = name().toLowerCase(Locale.ROOT);
        Shape(VoxelShape collision) { this.collision = collision; base = this; }
        Shape(Shape base) { this.collision = base.collision; this.base = base; }
        public VoxelShape collision() { return collision; }
        @Override public String getSerializedName() { return serialized; }
    }

    public static final EnumProperty<Shape> SHAPE = EnumProperty.create("shape", Shape.class);
    public static final BooleanProperty OPAQUE = BooleanProperty.create("opaque");
    // Liquid-only cells have fixed emission, so the existing four-bit property can
    // hold the native level without multiplying every block state by nine.
    public static final IntegerProperty LIGHT = IntegerProperty.create("light", 0, 15);
    public static final BooleanProperty HAS_CAP = BooleanProperty.create("has_cap");
    public static final BooleanProperty DORMANT = BooleanProperty.create("dormant");

    public ZoneProxyBlock() {
        super(BoxPlatform.proxyProperties().strength(-1, 3_600_000).noOcclusion().dynamicShape()
            .isViewBlocking((state, level, pos) -> false).isSuffocating((state, level, pos) -> false)
            .lightLevel(state -> switch (state.getValue(SHAPE)) {
                case WATER -> 0;
                case LAVA -> 15;
                default -> state.getValue(LIGHT);
            }));
        registerDefaultState(stateDefinition.any().setValue(SHAPE, Shape.FULL).setValue(OPAQUE, false)
            .setValue(LIGHT, 0).setValue(HAS_CAP, false).setValue(DORMANT, true));
    }

    // This registration has no single material name. An unpositioned query
    // identifies the proxy itself. Positioned picks are resolved by its owner.
    @Override public net.minecraft.network.chat.MutableComponent getName() {
        return net.minecraft.locale.Language.getInstance().has(getDescriptionId()) ? super.getName()
            : BoxPlatform.translate("epoch_nexus.proxy.name");
    }

    public BlockState projection(ProxyBlockFlags flags, boolean boundary, boolean dormant) {
        if (flags.presence() != ProxyBlockFlags.Presence.PROXY) throw new IllegalArgumentException("空气不用占位方块");
        Shape shape = switch (flags.fluid()) {
            case WATER -> Shape.WATER;
            case LAVA -> Shape.LAVA;
            case WATERLOGGED -> Shape.valueOf("WET_" + flags.collisionShape().name());
            case NONE -> Shape.valueOf(flags.collisionShape().name());
        };
        int value = shape == Shape.WATER || shape == Shape.LAVA ? flags.level() : flags.lightLevel();
        return defaultBlockState().setValue(SHAPE, shape).setValue(OPAQUE, flags.opaque())
            .setValue(LIGHT, value).setValue(HAS_CAP, flags.needsBlockEntity(boundary)).setValue(DORMANT, dormant);
    }

    static ProxyBlockFlags flags(BlockState state, int capabilities) {
        Shape shape = state.getValue(SHAPE);
        if (shape == Shape.WATER || shape == Shape.LAVA)
            return ProxyBlockFlags.liquid(shape == Shape.LAVA, state.getValue(LIGHT));
        return new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY,
            ProxyBlockFlags.CollisionShape.valueOf(shape.base.name()), state.getValue(OPAQUE), state.getValue(LIGHT),
            capabilities, shape == shape.base ? ProxyBlockFlags.Fluid.NONE : ProxyBlockFlags.Fluid.WATERLOGGED, 0);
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

    @Override public VoxelShape getBlockSupportShape(BlockState state, BlockGetter level, BlockPos pos) {
        // The receiver can be a neighbouring state queried at the placement position.
        // Only refine its shape with terrain that actually represents this state.
        if (level.getBlockState(pos) != state) return state.getValue(SHAPE).collision;
        return super.getBlockSupportShape(state, level, pos);
    }

    @Override public VoxelShape getCollisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        var collision=com.nobodiiiii.nexus.ModernTerrain.proxyCollision(level,pos);
        return collision!=null ? collision : state.getValue(SHAPE).collision;
    }

    @Override public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        var outline=MovingPlots.shape(level,pos,true);
        if (outline!=null) return outline;
        var collision=com.nobodiiiii.nexus.ModernTerrain.proxyCollision(level,pos);
        if (collision!=null && !collision.isEmpty()) return collision;
        Shape shape = state.getValue(SHAPE);
        return shape.base == Shape.PASSABLE ? Shapes.block() : shape.collision;
    }

    @Override public PushReaction getPistonPushReaction(BlockState state) { return PushReaction.BLOCK; }

    @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return state.getValue(HAS_CAP) ? new ZoneProxyBlockEntity(pos, state) : null;
    }
}
