package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.util.*;
import java.nio.file.*;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.*;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CampfireCookingRecipe;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.loot.LootDataType;

/** Native registry boundary; shared rules never depend on Minecraft classes. */
final class NativeStates {
    private static Context vehicleDisplays;

    static synchronized SnbtFields vehicleDisplay(String text) throws Exception {
        if (vehicleDisplays == null)
            vehicleDisplays = new Context(CompatibilityRules.builtins(), Collections.emptyMap());
        BlockState state = vehicleDisplays.decode(text, null, 0);
        if (state == null) return null;
        SnbtFields result = new SnbtFields();
        result.raw("DisplayState", TerrainTransfer.stateName(state));
        return result;
    }

    static boolean itemEnabled(ItemStack stack, Level level) {
        return stack.isItemEnabled(level == null ? FeatureFlags.DEFAULT_FLAGS : level.enabledFeatures());
    }

    static ItemStack campfireResult(CampfireCookingRecipe recipe, Level level) {
        // The exact vanilla cooking recipe returns its stored result, independent of a registry lookup.
        ItemStack result = recipe.getResultItem(RegistryAccess.EMPTY);
        return itemEnabled(result, level) ? result : ItemStack.EMPTY;
    }

    static boolean hasLootTable(MinecraftServer server, ResourceLocation id) {
        return server.getLootData().getKeys(LootDataType.TABLE).contains(id);
    }

    static String blockEntityId(net.minecraft.world.level.block.entity.BlockEntity entity) {
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).toString();
    }

    static Map<String, String> mods() {
        Map<String, String> versions = new TreeMap<>();
        for (net.minecraftforge.forgespi.language.IModInfo mod : net.minecraftforge.fml.ModList.get().getMods())
            versions.put(mod.getModId(), mod.getVersion().toString());
        return versions;
    }

    private static Context cachedContext;
    static synchronized Context context() throws Exception {
        CompatibilityRules rules = CompatibilityRules.load(CompatibilityRules.directory());
        Map<String,String> installed = mods();
        if (cachedContext == null || !cachedContext.rules.fingerprint.equals(rules.fingerprint) || !cachedContext.mods.equals(installed))
            cachedContext = new Context(rules, installed);
        return cachedContext;
    }

    static final class Context implements CompatibilityRules.SchemaLookup {
        private final Map<String,Decoded> decoded = new LinkedHashMap<String,Decoded>(256,.75f,true) {
            protected boolean removeEldestEntry(Map.Entry<String,Decoded> entry) { return size() > 4096; }
        };
        private static final class Decoded {
            final BlockState state; final BlockStateCompatibility.Result result; final String name;
            Decoded(BlockState state, BlockStateCompatibility.Result result, String name) { this.state=state; this.result=result; this.name=name; }
        }
        final CompatibilityRules rules;
        final Map<String, String> mods;
        final Map<String, Map<String, Set<String>>> schemas = new HashMap<>();
        Context(CompatibilityRules rules, Map<String, String> mods) {
            this.rules = rules; this.mods = Collections.unmodifiableMap(new TreeMap<>(mods));
        }
        @SuppressWarnings({"rawtypes", "unchecked"})
        public Map<String, Set<String>> schema(String name) {
            if (schemas.containsKey(name)) return schemas.get(name);
            ResourceLocation id = new ResourceLocation(name);
            if (!net.minecraft.core.registries.BuiltInRegistries.BLOCK.containsKey(id)) { schemas.put(name, null); return null; }
            Map<String, Set<String>> schema = new TreeMap<>();
            for (Property prop : net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(id).getStateDefinition().getProperties()) {
                Set<String> values = new HashSet<>();
                for (Object value : prop.getPossibleValues()) values.add(prop.getName((Comparable) value));
                schema.put(prop.getName(), values);
            }
            schemas.put(name, schema);
            return schema;
        }
        BlockStateCompatibility.Result resolve(String text) throws Exception {
            text = BlockSemantics.normalize(text);
            CompoundTag tag = TagParser.parseTag(text);
            if(tag.contains("NexusContextRequired"))return BlockStateCompatibility.unresolved(tag.getString("Name"),"missing_context");
            if(tag.contains("NexusMigrationFailure"))return BlockStateCompatibility.unresolved(tag.getString("Name"),"payload_not_equivalent");
            Map<String, String> props = new TreeMap<>();
            CompoundTag properties = tag.getCompound("Properties");
            for (String key : properties.getAllKeys()) props.put(key, properties.getString(key));
            return rules.resolve(new CanonicalBlockState(tag.getString("Name"), props,
                tag.contains("NexusLegacyVersion"), text), Nexus.VERSION, mods, this);
        }
        @SuppressWarnings({"rawtypes", "unchecked"})
        BlockState materialize(BlockStateCompatibility.Result result) {
            if (!result.compatible()) return null;
            BlockState state = net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(new ResourceLocation(result.block)).defaultBlockState();
            for (Map.Entry<String, String> entry : result.properties.entrySet()) {
                Property prop = state.getBlock().getStateDefinition().getProperty(entry.getKey());
                state = state.setValue(prop, (Comparable) prop.getValue(entry.getValue()).get());
            }
            return state;
        }
        synchronized BlockState decode(String text, BlockStateCompatibility.Report report, int index) throws Exception {
            Decoded value = decoded.get(text);
            if (value == null) {
                BlockStateCompatibility.Result result = resolve(text);
                value = new Decoded(materialize(result), result, TagParser.parseTag(text).getString("Name"));
                decoded.put(text, value);
            }
            if (report != null) report.record(index, value.name, value.result);
            return value.state;
        }

        Map<String, Object> audit(RegistryCatalog source) throws Exception {
            return RegistryCatalog.audit(source, Nexus.VERSION, mods, rules.fingerprint, text -> {
                BlockStateCompatibility.Result result = resolve(text);
                materialize(result); // Exercise the same native construction as a real import.
                return RegistryCatalog.Outcome.modern(result);
            });
        }
    }

    static RegistryCatalog catalog(Map<String, String> mods) {
        RegistryCatalog catalog = new RegistryCatalog(Nexus.VERSION, mods);
        for (Block block : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
            String id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).toString();
            for (BlockState state : block.getStateDefinition().getPossibleStates())
                catalog.states.add(new RegistryCatalog.State(id, NbtUtils.writeBlockState(state).toString(), state.hasBlockEntity()));
        }
        catalog.states.sort(Comparator.comparing((RegistryCatalog.State s) -> s.block).thenComparing(s -> s.snbt));
        return catalog;
    }
}
