package com.nobodiiiii.nexus;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.bridge.NexusLog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** One immutable decision per process, shared by early transformers and both sides of the relay.
 * Keep this class free of loader, graphics and game dependencies. */
public final class Features {
    private Features() {}

    /** Loaders bind their game directory before the first feature decision. Initializing
     * this nested class does not initialize Features. Standalone tools use only defaults. */
    public static final class Bootstrap {
        private Bootstrap() {}
        private static volatile Path file;

        public static synchronized void bind(Path game) {
            Path selected = game.toAbsolutePath().normalize().resolve("config/epoch_nexus/features.json");
            if (file == null) file = selected;
            if (!selected.equals(Features.FILE))
                throw new IllegalStateException("Nexus 功能配置未绑定当前实例 " + selected);
        }
    }

    public static final Path FILE = Bootstrap.file;
    private static final Map<String,String> config = read();
    private static final StringBuilder bits = new StringBuilder();

    private static Map<String,String> read() {
        Map<String,String> result = new LinkedHashMap<>();
        if (FILE == null || Files.notExists(FILE)) return result;
        try (JsonReader json = new JsonReader(Files.newBufferedReader(FILE, StandardCharsets.UTF_8))) {
            object(json, "", result);
            if (json.peek() != JsonToken.END_DOCUMENT) throw new IOException("Trailing input");
            return result;
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("无法读取 Nexus 功能配置 " + FILE, error);
        }
    }

    private static void object(JsonReader json, String prefix, Map<String,String> result) throws IOException {
        json.beginObject();
        Set<String> names = new HashSet<>();
        while (json.hasNext()) {
            String name = json.nextName();
            String key = prefix + name;
            if (name.isEmpty() || name.indexOf('.') >= 0 || !names.add(name)) throw new IOException("Invalid or duplicate key " + key);
            if (prefix.isEmpty() && json.peek() == JsonToken.BEGIN_OBJECT) {
                int before = result.size();
                object(json, key + ".", result);
                if (before == result.size()) throw new IOException("Empty feature group " + key);
            } else if (json.peek() == JsonToken.BOOLEAN) {
                result.put(key, Boolean.toString(json.nextBoolean()));
            } else if (json.peek() == JsonToken.STRING && (key.equals("render.sync") || key.equals("render.border"))) {
                result.put(key, json.nextString());
            } else throw new IOException("Invalid value for " + key);
        }
        json.endObject();
    }

    private static boolean on(String name) { return !"false".equals(config.remove(name)); }
    private static boolean group(String name) { return on(name + ".enabled"); }
    private static String mode(String key, String... choices) {
        String value = config.remove(key);
        if (value == null) return choices[0];
        for (String choice : choices) if (choice.equals(value)) return value;
        throw new IllegalArgumentException(FILE + " 无效模式 " + key + "=" + value);
    }
    // Evaluate each option even when a parent is disabled, so typos always fail at startup.
    private static boolean shared(boolean value) { bits.append(value ? '1' : '0'); return value; }

    public static final boolean ENABLED = on("enabled");
    private static final boolean WORLD = group("world") & on("world.state") & on("world.fluid") & on("world.shape")
        & on("world.hardness") & on("world.signal") & on("world.analog") & on("world.light")
        & on("world.write") & on("world.destroy") & on("world.collision") & on("world.raycast");
    private static final boolean RENDER = group("render") & on("render.entities") & on("render.blockEntities") & on("render.particles");
    // A playable pair needs complete native terrain, occlusion, and a verified foreground window.
    public static final boolean SESSION = ENABLED & group("session") & WORLD & RENDER;
    public static final boolean WAIT_FOR_ZONES = SESSION & "true".equals(config.remove("session.waitForZones"));
    public static final boolean RECONNECT = shared(SESSION & on("session.reconnect"));
    public static final boolean INVENTORY_CONNECT = shared(SESSION & on("session.inventoryConnect"));

    public static final boolean MENU = shared(SESSION & group("ui") & on("ui.container") & on("ui.useScreen"));
    public static final boolean LEGACY_INVENTORY = shared(MENU & on("ui.legacyInventory"));
    public static final boolean ENTITY = shared(SESSION & group("entity"));
    public static final boolean ENTITY_QUERY = shared(ENTITY & on("entity.query") & on("entity.collision"));
    public static final boolean ENTITY_PUSH = shared(ENTITY_QUERY & on("entity.push"));
    public static final boolean ENTITY_DAMAGE = shared(ENTITY_QUERY & on("entity.damage"));
    public static final boolean ENTITY_ATTACK = shared(ENTITY & MENU & on("entity.attack"));
    public static final boolean ENTITY_RIGHT_CLICK = shared(ENTITY & MENU & on("entity.rightClick"));
    private static final boolean BLOCK = SESSION & group("block");
    public static final boolean BLOCK_MINE = shared(BLOCK & MENU & on("block.mine"));
    public static final boolean BLOCK_USE = shared(BLOCK & MENU & on("block.rightClick") & on("block.heldUse"));
    public static final boolean ITEM_RESUME = shared(BLOCK_USE & group("item") & on("item.resume"));
    public static final boolean ITEM_PLACEMENT = shared(ITEM_RESUME & on("item.placement"));
    public static final boolean ITEM_CONNECT = shared(ITEM_RESUME & on("item.autoConnect"));
    private static final boolean DROPS = SESSION & group("drops");
    public static final boolean DROPS_PICKUP = shared(DROPS & ENTITY & MENU & on("drops.pickup"));
    public static final boolean DROPS_TRANSFER = shared(DROPS & on("drops.transfer"));

    private static final boolean PORT_GROUP = SESSION & group("ports");
    public static final boolean PORT_ITEM = shared(PORT_GROUP & on("ports.item"));
    public static final boolean PORT_FLUID = shared(PORT_GROUP & on("ports.fluid"));
    public static final boolean PORT_ENERGY = shared(PORT_GROUP & on("ports.energy"));
    public static final boolean PORTS = PORT_ITEM || PORT_FLUID || PORT_ENERGY;
    public static boolean port(Kind kind) {
        return kind == Kind.ITEM ? PORT_ITEM : kind == Kind.FLUID ? PORT_FLUID : PORT_ENERGY;
    }
    private static final boolean ENV = SESSION & group("environment");
    public static final boolean ENV_TIME = shared(ENV & on("environment.time"));
    public static final boolean ENV_WEATHER = shared(ENV & on("environment.weather"));
    public static final boolean ENV_DIFFICULTY = shared(ENV & on("environment.difficulty"));
    public static final boolean ENV_DEFAULT_MODE = shared(ENV & on("environment.defaultMode"));
    public static final boolean ENV_RULES = shared(ENV & on("environment.rules"));
    public static final boolean ENVIRONMENT = ENV_TIME || ENV_WEATHER || ENV_DIFFICULTY || ENV_DEFAULT_MODE || ENV_RULES;

    public static final boolean MIGRATION = shared(SESSION & group("migration") & on("migration.biomes"));
    public static final boolean CUSTOM_RULES = shared(on("migration.customRules"));
    private static final boolean ZONES = MIGRATION & group("zones");
    public static final boolean ZONE_AREA = shared(ZONES & on("zones.area"));
    public static final boolean ZONE_COLUMN = shared(ZONES & on("zones.column"));
    public static final boolean WORK_AIR = shared(ZONES & on("zones.workAir"));
    public static final boolean WORK_MATERIALS = shared(ZONES & on("zones.workMaterials"));
    public static final boolean SPACE = shared(SESSION & group("space") & on("space.contact") & on("space.terrainCollision") & on("space.models"));
    public static final boolean SPACE_ZONES = shared(SPACE & ZONE_AREA & on("space.zones"));
    public static final boolean SPACE_TRANSFER = shared(SPACE & on("space.transfer"));
    public static final boolean SPACE_PLACEMENT = shared(SPACE & ITEM_PLACEMENT & on("space.placement"));
    public static final boolean SPACE_INTERACTION = shared(SPACE & on("space.interaction"));

    private static final boolean HANDOFF = SESSION & group("handoff");
    public static final boolean HANDOFF_AUTO = shared(HANDOFF & on("handoff.autoSwitch"));
    public static final boolean HANDOFF_MANUAL = shared(HANDOFF & on("handoff.manualSwitch"));
    public static final boolean HANDOFF_PREWARM = shared((HANDOFF_AUTO || HANDOFF_MANUAL) & on("handoff.prewarm"));
    private static final boolean FEEDBACK = SESSION & group("feedback");
    public static final boolean FEEDBACK_SOUND = shared(FEEDBACK & on("feedback.sound"));
    public static final boolean FEEDBACK_EVENT = shared(FEEDBACK & on("feedback.levelEvent"));
    public static final boolean FEEDBACK_CRACK = shared(FEEDBACK & BLOCK_MINE & on("feedback.cracks"));
    public static final boolean USE_HUD = shared(FEEDBACK & BLOCK_USE & on("feedback.useHud"));
    public static final boolean AUDIO = shared(SESSION & group("audio") & on("audio.listener"));
    public static final boolean DEDUPLICATE = shared(AUDIO & on("audio.deduplicate"));
    private static final boolean WINDOW = SESSION & group("window");
    public static final boolean BORDERLESS = shared(WINDOW & on("window.borderless"));
    public static final boolean FOLLOW = shared(BORDERLESS & on("window.follow"));
    public static final boolean VIEW_OPTIONS = shared(WINDOW & on("window.viewOptions"));
    public static final boolean HELD_KEYS = shared(WINDOW & on("window.heldKeys"));
    private static final boolean APPEARANCE = SESSION & group("appearance");
    public static final boolean ICONS = shared(APPEARANCE & on("appearance.icons"));
    public static final boolean NAMES = shared(APPEARANCE & on("appearance.names"));
    public static final boolean MODELS = shared(APPEARANCE & on("appearance.models"));
    public static final boolean ITEM_APPEARANCE = ICONS || NAMES || MODELS;
    public static final boolean OUTLINE = shared(SESSION & on("render.outline"));
    public static final String BORDER = mode("render.border", "auto", "on", "off");
    public static final boolean SMOOTH = mode("render.sync", "strict", "smooth").equals("smooth");
    private static final boolean MANAGEMENT = SESSION & group("management");
    public static final boolean PANEL = MANAGEMENT & on("management.panel");
    public static final boolean HOTKEY = PANEL & on("management.hotkey");
    public static final boolean COMMANDS = MANAGEMENT & on("management.commands");
    public static final boolean AREA_TUNER = MANAGEMENT & on("management.areaTuner");
    public static final boolean CHUNK_TUNER = MANAGEMENT & on("management.chunkTuner");
    public static final boolean DETAILS = SESSION & on("diagnostics.details");
    // Local GPU diagnostics must be explicitly requested, independently of the peer.
    public static final boolean FULLSCREEN_PROBE = DETAILS & "true".equals(config.remove("diagnostics.fullscreenProbe"));
    public static final boolean DEBUG_CHAT = shared(DETAILS & on("diagnostics.debugChat"));

    /** Positional, effective values. Changes to the layout require a relay version bump. */
    public static final String PROFILE = bits.toString();
    static {
        if (!config.isEmpty()) throw new IllegalArgumentException(FILE + " 未知配置项 " + config.keySet());
        if (!SESSION) NexusLog.WARNING.log("跨端会话已禁用。请检查 " + FILE + " 中的全局、会话、世界与画面开关。");
    }
}
