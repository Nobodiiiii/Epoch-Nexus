package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.CompatibilityRules;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.MigrationRules;
import com.nobodiiiii.nexus.bridge.MappingCatalog;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/** Define valid public states using this instance's live registry. No numeric state ID crosses the wire. */
public final class NativeTerrainRegistry implements MigrationRules.Registry<BlockState> {
    private final NativeStates.Context context;

    public NativeTerrainRegistry() throws IOException {
        context = new NativeStates.Context(CompatibilityRules.builtins(),Map.of());
    }

    public static MigrationRules.Environment environment() {
        var loader = GameVersion.loaders(Nexus.VERSION).get(0);
        var mods = NativeStates.mods();
        var names = new java.util.ArrayList<String>();
        for (var key : ForgeWorldAdapter.BLOCKS.keySet()) names.add(key.toString());
        return new MigrationRules.Environment(Nexus.VERSION,loader,mods,
            MappingCatalog.fingerprint(Nexus.VERSION,loader,mods,names));
    }

    static java.util.concurrent.CompletableFuture<String> export() {
        try {
            var result = new MappingCatalog(environment());
            var registry = new NativeTerrainRegistry();
            for (var block : ForgeWorldAdapter.BLOCKS) {
                var name = ForgeWorldAdapter.BLOCKS.getKey(block).toString();
                result.properties(name,registry.schema(name),block.getStateDefinition().getPossibleStates()
                    .stream().anyMatch(BlockState::hasBlockEntity));
            }
            return result.export();
        } catch (IOException failure) { return java.util.concurrent.CompletableFuture.failedFuture(failure); }
    }

    @Override public Map<String,Set<String>> schema(String name) { return context.schema(name); }

    @Override public BlockState construct(MigrationRules.State entry) {
        if (entry.meta() >= 0) return null;
        var registry = ForgeWorldAdapter.BLOCKS;
        var key = ResourceLocation.tryParse(entry.block());
        if (key == null || !registry.containsKey(key)) return null;
        var block = registry.get(key);
        if (block == null || block instanceof ZoneProxyBlock || !key.equals(registry.getKey(block))) return null;
        var state = block.defaultBlockState();
        if (state.getProperties().size() != entry.properties().size()) return null;
        for (var attr : entry.properties().entrySet()) {
            var property = block.getStateDefinition().getProperty(attr.getKey());
            if (property == null) return null;
            state = apply(state,property,attr.getValue());
            if (state == null) return null;
        }
        return state.hasBlockEntity() ? null : state;
    }

    private static <V extends Comparable<V>> BlockState apply(BlockState state,Property<V> property,String value) {
        var parsed = property.getValue(value);
        if (parsed.isEmpty()) return null;
        var next = state.setValue(property,parsed.get());
        return property.getName(next.getValue(property)).equals(value) ? next : null;
    }
}
