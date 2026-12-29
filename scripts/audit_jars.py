"""Audit all Epoch Nexus release archives, including reobfuscated legacy Forge jars."""
import argparse
import json
from hashlib import sha256
from pathlib import Path
import re
import struct
import sys
import tomllib
from zipfile import ZipFile

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "native" / "gpu_bridge" / "tools"))
from pe import DLL, EXPORTS, RESOURCE, manifest_bytes, validate_dll
from release_state import ACTIVE, TARGETS, VERSION

PACKAGE = "com/nobodiiiii/nexus/"
FORBIDDEN = (
    (PACKAGE + "LegacyRegistries").encode(), (PACKAGE + "runtime/LegacyWorldReader").encode(), b"nexus.projectRoot",
    b"java/lang/ProcessBuilder", b"java.lang.ProcessBuilder", b"Runtime.exec",
    b"com/sun/jna/", b"com.sun.jna.", b"NtQueryInformationProcess",
    b"VirtualProtect", b"GetAsyncKeyState", b"SetParent", b"-javaagent", b"loadLibrary",
    b"System.load", b"forcefield.png", b"winsqlite3.dll", b"GLFWNativeWin32",
    b"META-INF/nexus-runtime/", b"NexusHost", b"RealZoneFixture", b"FixtureWorld", b"GpuBridgeFixture",
    b"ZonePbo", b"PboFrameTransport", b"MappedFrameRing", b"SocketFrameRelay", b"FrameChannel",
    b"java/nio/MappedByteBuffer", b"glReadPixels", b"nexus.forcePbo",
    b"ZoneHudRelay", b"NGB_HUD", b"REMOTE_PLAY", b"ACTIVE_SINGLE_WORLD",
)
BINARY = {".dll", ".so", ".dylib", ".exe", ".jar"}
EVENTS = {b"Lnet/neoforged/bus/api/SubscribeEvent;",
          b"Lnet/minecraftforge/eventbus/api/SubscribeEvent;",
          b"Lcpw/mods/fml/common/eventhandler/SubscribeEvent;",
          b"Lnet/minecraftforge/fml/common/eventhandler/SubscribeEvent;"}
NEXUS_LICENSE = "PolyForm Shield 1.0.0"
LEGACY = {"1.7.10", "1.12.2"}
BRIDGE_DIR = RESOURCE.as_posix() + "/"
BRIDGE_DLL = BRIDGE_DIR + DLL
BRIDGE_MANIFEST = BRIDGE_DIR + "manifest.json"
LOADER = PACKAGE + "gpu/GpuBridgeLoader.class"
JNI = PACKAGE + "gpu/NativeGpuBridge.class"
INVOKE = b"(IJJJLjava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)J"
PROTOCOL_PREFIX = PACKAGE + "protocol/"
PROTOCOL_TYPES = {"FrameStamp", "FrameLayout", "FrameNotice", "TransportHello",
                  "InputState", "InputEdge", "CrossingMessage", "WireCodec"}


def require(predicate, message):
    if not predicate:
        raise ValueError(message)


def class_pool(data):
    require(data[:4] == b"\xca\xfe\xba\xbe", "Invalid class file")
    count = struct.unpack_from(">H", data, 8)[0]
    at, index = 10, 1
    pool = [None] * count
    widths = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4,
              12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    while index < count:
        tag = data[at]
        at += 1
        if tag == 1:
            size = struct.unpack_from(">H", data, at)[0]
            at += 2
        else:
            size = widths[tag]
        pool[index] = tag, data[at:at + size]
        at += size
        index += 2 if tag in (5, 6) else 1
    return pool, at


def utf(pool, index):
    tag, value = pool[index]
    require(tag == 1, "Invalid class UTF-8 reference")
    return value


def class_name(pool, index):
    tag, pointer = pool[index]
    require(tag == 7, "Invalid CONSTANT_Class reference")
    return utf(pool, int.from_bytes(pointer, "big"))


def members(data, at):
    count = struct.unpack_from(">H", data, at)[0]
    at += 2
    entries = []
    for _ in range(count):
        flags, name, signature, attributes = struct.unpack_from(">4H", data, at)
        at += 8
        entries.append((flags, name, signature))
        for _ in range(attributes):
            size = struct.unpack_from(">I", data, at + 2)[0]
            at += 6 + size
            require(at <= len(data), "Truncated class member attributes")
    return entries, at


def inspect_class(name, data, game):
    pool, at = class_pool(data)
    access, declared, _, interfaces = struct.unpack_from(">4H", data, at)
    require(class_name(pool, declared) + b".class" == name.encode(), f"Class name differs from archive path: {name}")
    _, at = members(data, at + 8 + 2 * interfaces)
    methods, _ = members(data, at)
    native = [(flags, utf(pool, symbol), utf(pool, signature)) for flags, symbol, signature in methods if flags & 0x0100]
    require(native == ([(0x010a, b"invoke", INVOKE)] if name == JNI else []), f"{name}: native method outside the bridge ABI")
    strings = {entry[1] for entry in pool if entry and entry[0] == 1}
    for forbidden in FORBIDDEN:
        require(not any(forbidden in entry for entry in strings), f"{name}: forbidden constant {forbidden!r}")
    load = False
    inputs = set()
    for entry in pool:
        if not entry or entry[0] not in (10, 11):
            continue
        owner, signature = struct.unpack(">HH", entry[1])
        owner_name = class_name(pool, owner)
        if game == "1.7.10":
            require(owner_name != b"org/lwjgl/opengl/Display", f"{name}: call to the LWJGL3ify Display stub")
        if owner_name.startswith((b"org/lwjgl/input/", b"org/lwjglx/input/")):
            prefix = b"org/lwjglx/input/" if game == "1.7.10" else b"org/lwjgl/input/"
            require(owner_name.startswith(prefix), f"{name}: input crosses class loaders: {owner_name!r}")
            inputs.add(owner_name[len(prefix):])
        symbol, descriptor = struct.unpack(">HH", pool[signature][1])
        method_name = utf(pool, symbol)
        if (owner_name, method_name) == (b"java/lang/System", b"load"):
            require(name == LOADER and utf(pool, descriptor) == b"(Ljava/lang/String;)V", f"{name}: forbidden call System.load")
            load = True
        require((owner_name, method_name) not in {
            (b"java/lang/Runtime", b"exec"), (b"java/lang/Runtime", b"load"),
            (b"java/lang/ProcessHandle", b"allProcesses"),
        }, f"{name}: forbidden call {owner_name!r}.{method_name!r}")
    require(load == (name == LOADER), "GPU bridge loader must reference the exact System.load signature")
    if game in LEGACY and name == PACKAGE + "LegacyScreenEvents.class":
        require({b"Mouse", b"Keyboard"} <= inputs, f"{game}: missing native GUI input bindings")
    if EVENTS & strings:
        require(access & 1, f"{name}: Forge event subscriber must be public")
        return True
    return False


def legacy_metadata(archive, game, names):
    entries = json.loads(archive.read("mcmod.info"))
    require(len(entries) == 1, "Wrong legacy mod count")
    metadata = entries[0]
    require(metadata["modid"] == "epoch_nexus" and metadata["name"] == "Epoch Nexus"
            and metadata["version"] == VERSION and metadata["mcversion"] == game
            and metadata["authorList"] == ["Nobodiiiii"] and metadata["license"] == NEXUS_LICENSE,
            "Incorrect legacy mod identity")
    manifest = archive.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "")
    require("FMLCorePlugin: com.nobodiiiii.nexus.hooks.LegacyPlugin" in manifest and
            "FMLCorePluginContainsFMLMod: true" in manifest, "Missing legacy Forge loading plugin")
    for name in ("hooks/LegacyPlugin", "hooks/LegacyTransformer", "LegacyHooks", "LegacyScreenEvents",
                 "LegacyNative", "LegacyFrames", "LegacyInteraction", "LegacySurface", "LegacyPalette"):
        require(PACKAGE + name + ".class" in names, f"Missing legacy runtime class {name}")
    require(b"field_71412_D" in archive.read(PACKAGE + "LegacyBindings.class"),
            "Legacy artifact has not been reobfuscated")
    entry = archive.read(PACKAGE + "LegacyNexus.class")
    require(f"[{game}]".encode() in entry, "Wrong legacy game constraint")
    if game == "1.7.10":
        require("Lwjgl3ify-Aware: true" in manifest, "GTNH would rewrite the native LWJGL 3 binding")
        for required in ("unimixins", "gtnhlib", "angelica", "lwjgl3ify"):
            require(f"required-after:{required}".encode() in entry, f"Missing 1.7.10 dependency {required}")
        require("assets/epoch_nexus/textures/items/unavailable_item.png" in names, "Missing legacy stored item icon")
    else:
        require(b"required-after:forge@[14.23.5.2860,)" in entry, "Missing 1.12.2 Forge baseline")
        # Without metadata FML substitutes format 2 and looks for en_US.lang and zh_CN.lang.
        require("pack.mcmeta" in names and json.loads(archive.read("pack.mcmeta"))["pack"]["pack_format"] == 3,
                "1.12.2 needs pack format 3 for lowercase language files")
        require(PACKAGE + "ClassicGl.class" in names and PACKAGE + "gpu/Lwjgl2Worker.class" in names,
                "Missing traditional 1.12.2 renderer")
        require("assets/epoch_nexus/models/item/unavailable_item.json" in names, "Missing 1.12.2 stored item model")
    require(PACKAGE + "gpu/Lwjgl3Worker.class" in names and PACKAGE + "gpu/WglWorker.class" in names
            and PACKAGE + "gpu/GlfwWorker.class" not in names, "Legacy LWJGL 3 needs window-system independent sharing")
    for locale in (("en_US", "zh_CN") if game == "1.7.10" else ("en_us", "zh_cn")):
        contents = archive.read(f"assets/epoch_nexus/lang/{locale}.lang").decode()
        messages = dict(line.split("=", 1) for line in contents.splitlines() if "=" in line)
        for key in ("item.epoch_nexus.zone_tuner.name", "item.epoch_nexus.chunk_tuner.name",
                    "epoch_nexus.gui.title", "key.epoch_nexus.open"):
            require(messages.get(key) and messages[key] != key, f"Missing {game} {locale} translation for {key}")


def audit(jar, game, expected):
    with ZipFile(jar) as archive:
        require(archive.testzip() is None, f"Corrupt archive {jar}")
        entries = archive.namelist()
        names = set(entries)
        require(len(names) == len(entries), f"Duplicate entries in {jar}")
        legacy = game in LEGACY
        neo = game == "1.21.1"
        entrypoint = "LegacyNexus" if legacy else "NexusMod"
        terrain = ("LegacyMobTerrain", "LegacyTerrainAccess") if legacy or game == "1.16.5" else (
            "ModernTerrain", "box/ModernPorts", "box/ColumnResources")
        require(PACKAGE + entrypoint + ".class" in names, "Missing Epoch Nexus entry point")
        require(all(PACKAGE + core + ".class" in names for core in (
            "ZoneFrameSync", "ZoneCoordinator", "ZoneLocalSession", "ZoneMainComposite", "ZoneLoanSource",
            "ZoneModelGeometry", "ZoneModelPass", "ZoneOpaquePass", "ZoneTranslucentResolve",
            "ZoneExteriorView", "ZoneRenderTimer", "ZoneWorldClip", "zone/ZoneRenderPacer", "zone/ZoneRenderSchedule",
            "ZoneWorld", "terrain/TerrainCell", "terrain/TerrainView", "terrain/TerrainWire", "terrain/Presence",
            "box/WorldResources", "box/TransferActions", "box/BoundaryTransferLedger$Receipt", "box/VirtualPorts", "box/PortStorage", "box/ResourceScope", "box/StockQueries",
            *terrain,
            "box/BoxMigration", "box/BlockBoxAutomation", "box/SingleCellLedger", "zone/ZoneUse",
        )), "Incomplete shared session, world or GPU runtime")
        mesh_hooks = (archive.read(PACKAGE + "hooks/LegacyTransformer.class") if legacy
                      else archive.read("coremods/nexus_zones.js"))
        expected_hooks = ((b"beginModel", b"modelVertex", b"endModel") if game == "1.7.10" else
                          (b"emitBlock",) if game == "1.12.2" else (b"emitBlock", b"emitFluid"))
        mesh_bindings = archive.read(PACKAGE + ("LegacyNative" if legacy or game == "1.16.5" else "ZoneTerrainDraw") + ".class")
        require(all(hook in mesh_hooks and hook in mesh_bindings for hook in expected_hooks),
                f"Missing native model geometry hooks in {game}")
        require({LOADER, JNI, BRIDGE_DLL, BRIDGE_MANIFEST} <= names, "Missing GPU bridge release entries")
        require(archive.getinfo(BRIDGE_DLL).file_size == len(expected), "Unexpected GPU bridge size in JAR")
        bridge = archive.read(BRIDGE_DLL)
        require(bridge == expected, "JAR DLL differs from the independent native build")
        imports, delay = validate_dll(bridge)
        for forbidden in FORBIDDEN:
            require(forbidden not in bridge, f"GPU bridge contains forbidden symbol {forbidden!r}")
        require(archive.read(BRIDGE_MANIFEST) == manifest_bytes(bridge), "Unexpected release native manifest")
        missing = {kind for kind in PROTOCOL_TYPES if f"{PROTOCOL_PREFIX}{kind}.class" not in names}
        require(not missing, f"Missing Java 8 protocol classes: {', '.join(sorted(missing))}")
        license_data = archive.read("LICENSE")
        require(license_data.startswith(b"# PolyForm Shield License 1.0.0")
                and license_data == (Path(__file__).resolve().parents[1] / "LICENSE").read_bytes(),
                f"Missing or incorrect {NEXUS_LICENSE} license")
        notices = archive.read("THIRD_PARTY_NOTICES").decode("utf-8").splitlines()
        require(notices == [
            f"Epoch Nexus — {NEXUS_LICENSE}",
            "Required Notice: Copyright (c) 2026 Nobodiiiii",
            "",
            "Gradle Wrapper — Apache-2.0",
            "Borderless Window — MIT — https://github.com/nimueller/borderless/tree/v1.20-1.6.0",
            "Cubes Without Borders — MIT — https://github.com/Kira-NT/cubes-without-borders/tree/v3.0.0",
        ], "Unexpected third-party notices")
        license_text = archive.read("META-INF/THIRD-PARTY-LICENSES/Borderless-MIT.txt").decode("utf-8")
        require(license_text.splitlines() == (Path(__file__).resolve().parents[1] / "licenses/Borderless-MIT.txt")
                .read_text(encoding="utf-8").splitlines(), "Missing borderless window license or attribution")
        if legacy:
            legacy_metadata(archive, game, names)
        else:
            descriptor = "META-INF/neoforge.mods.toml" if neo else "META-INF/mods.toml"
            metadata = tomllib.loads(archive.read(descriptor).decode("utf-8"))
            require(metadata["license"] == NEXUS_LICENSE and (neo or metadata["clientSideOnly"] is True),
                    "Wrong Forge distribution metadata")
            require(len(metadata["mods"]) == 1 and metadata["mods"][0]["modId"] == "epoch_nexus"
                    and metadata["mods"][0]["displayName"] == "Epoch Nexus"
                    and metadata["mods"][0]["authors"] == "Nobodiiiii"
                    and metadata["mods"][0]["version"] == VERSION, "Wrong Epoch Nexus mod identity")
            require(set(metadata["dependencies"]) == {"epoch_nexus"}, "Wrong Forge dependency namespace")
            dependencies = metadata["dependencies"]["epoch_nexus"]
            require([d["modId"] for d in dependencies] == ["neoforge" if neo else "forge", "minecraft"]
                    and all(d["side"] == "CLIENT" for d in dependencies)
                    and dependencies[1]["versionRange"] == f"[{game}]", "Wrong dependency sides or game version")
        if neo:
            require("META-INF/mods.toml" not in names and metadata["modLoader"] == "javafml"
                    and metadata["loaderVersion"] == "[4,5)" and dependencies[0]["versionRange"] == "[21.1.234,21.2)"
                    and all(d["type"] == "required" for d in dependencies), "Incorrect NeoForge dependency metadata")
            require(b"net/neoforged/fml/common/Mod" in archive.read(PACKAGE + "NexusMod.class")
                    and b"net/neoforged/api/distmarker/Dist" in archive.read(PACKAGE + "NexusMod.class")
                    and b"net.neoforged.coremod.api.ASMAPI" in mesh_hooks, "Missing NeoForge entry or coremod")
            require(json.loads(archive.read("pack.mcmeta"))["pack"]["pack_format"] == 34
                    and "data/epoch_nexus/loot_table/blocks/unknown_block.json" in names
                    and not any(n.startswith(("data/epoch_nexus/loot_tables/", "data/epoch_nexus/recipes/")) for n in names),
                    "Invalid 1.21.1 data pack layout")
        if game == "1.16.5":
            require(dependencies[0]["versionRange"] == "[36.2.42,37)" and
                    json.loads(archive.read("pack.mcmeta"))["pack"]["pack_format"] == 6, "Incorrect Forge 36 baseline")
            require(b"field_71412_D" in archive.read(PACKAGE + "LegacyBindings.class") and
                    b"241211_a_" in archive.read("coremods/nexus_zones.js"), "Missing 1.16.5 SRG bindings")
            require(all(PACKAGE + c + ".class" in names for c in (
                "LegacyRuntime", "LegacyTerrain", "LegacyFrames", "LegacyScreenEvents", "LegacyProxyTile", "gpu/WglWorker"
            )), "Incomplete 1.16.5 Java 8 adapter")
        subscriptions, classes, protocol_classes = 0, 0, 0
        for name in entries:
            lower = name.lower()
            require(not name.startswith("/") and "\\" not in name and
                    all(part not in {"", ".", ".."} for part in name.rstrip("/").split("/")), f"Invalid JAR entry {name}")
            if lower == "meta-inf/nexus-native" or lower.startswith("meta-inf/nexus-native/"):
                require(name in {BRIDGE_DLL, BRIDGE_MANIFEST, "META-INF/nexus-native/", BRIDGE_DIR},
                        f"Unlisted native entry {name}")
                continue
            require(Path(lower).suffix not in BINARY, f"Embedded binary {name}")
            require(not lower.startswith(("meta-inf/nexus-runtime/", "assets/minecraft/"))
                    and "real-zone-test" not in lower, f"Forbidden entry {name}")
            require(not any(mark.lower() in lower.encode() for mark in FORBIDDEN), f"Forbidden entry {name}")
            if name.endswith("/"):
                continue
            data = archive.read(name)
            require(not data.startswith((b"PK\x03\x04", b"MZ", b"\x7fELF", b"\xcf\xfa\xed\xfe", b"\xfe\xed\xfa\xcf")),
                    f"Binary signature in {name}")
            if name.endswith(".class"):
                require(name.startswith(PACKAGE), f"Unexpected class namespace: {name}")
                if neo:
                    require(b"net/minecraftforge/" not in data, f"Forge class leaked into NeoForge: {name}")
                    if not name.startswith(PROTOCOL_PREFIX):
                        require(struct.unpack_from(">H", data, 6)[0] == 65, f"{name}: expected Java 21 class")
                classes += 1
                subscriptions += inspect_class(name, data, game)
                if legacy or game == "1.16.5":
                    require(struct.unpack_from(">H", data, 6)[0] == 52, f"{name}: legacy game received non-Java-8 class")
                    require(b"java/lang/ProcessHandle" not in data and b"java/lang/Record;" not in data,
                            f"{name}: modern-only API in portable artifact")
                if name.startswith(PROTOCOL_PREFIX):
                    major = struct.unpack_from(">H", data, 6)[0]
                    require(major == 52, f"{name}: expected Java 8 class major 52, got {major}")
                    protocol_classes += 1
        require(not any(n.startswith(("assets/nexus/", "data/nexus/")) for n in names), "Legacy resource namespace")
        for name in names:
            if name.startswith(("assets/epoch_nexus/", "data/epoch_nexus/")) and name.endswith(".json"):
                require(b'"nexus:' not in archive.read(name), f"Legacy resource reference in {name}")
        for locale in ("en_us", "zh_cn"):
            strings = json.loads(archive.read(f"assets/epoch_nexus/lang/{locale}.json"))
            require(strings["key.categories.epoch_nexus"] == "Epoch Nexus" and "key.epoch_nexus.open" in strings
                    and "epoch_nexus.gui.title" in strings, f"Wrong locale namespace or brand: {locale}")
        require(subscriptions > 0, "Missing public Forge subscribers")
        for item in ("chunk_tuner", "zone_tuner"):
            if game == "1.7.10":
                require(f"assets/epoch_nexus/textures/items/{item}.png" in names, f"Missing classic icon {item}")
                continue
            base = "assets" if legacy else "data"
            folder = "recipe" if neo else "recipes"
            recipe = json.loads(archive.read(f"{base}/epoch_nexus/{folder}/{item}.json"))
            require(recipe["result"]["id" if neo else "item"] == f"epoch_nexus:{item}", f"Wrong recipe for {item}")
            if legacy or game == "1.16.5":
                require(all(i["item"] != "minecraft:amethyst_shard" for i in recipe["ingredients"]), "Wrong legacy ingredient")
            require(f"assets/epoch_nexus/models/item/{item}.json" in names
                    and f"assets/epoch_nexus/textures/item/{item}.png" in names, f"Missing assets for {item}")
        if not legacy:
            code = archive.read("coremods/nexus_zones.js").decode("utf-8")
            owners = set(re.findall(re.escape(PACKAGE) + r"(?:[\w$]+/)*[\w$]+", code))
            require(owners, "Missing zone CoreMod linkage targets")
            for owner in owners:
                require(owner + ".class" in names, f"CoreMod references missing class {owner}")
        print(f"{jar.name}  SHA-256={sha256(jar.read_bytes()).hexdigest()}")
        print(f"  1 Win64 PE32+ DLL, {len(bridge)} bytes, SHA-256={sha256(bridge).hexdigest()}")
        print(f"  {len(EXPORTS)} exports; imports={','.join(sorted(imports))}; delay imports={','.join(sorted(delay)) or 'none'}")
        print(f"  {classes} classes and {subscriptions} public subscribers audited, GPU-only pixel transport")
        print(f"  {protocol_classes}/{protocol_classes} protocol classes at Java 8 class major 52")
        return bridge


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", nargs="?", default=Path("build/releases"), type=Path)
    parser.add_argument("--bridge-dir", default=Path("build/native/gpu-bridge/package"), type=Path)
    parser.add_argument("--game", choices=TARGETS, action="append")
    args = parser.parse_args()
    games = list(dict.fromkeys(args.game or ACTIVE))
    directory = args.bridge_dir / RESOURCE
    expected = (directory / DLL).read_bytes()
    validate_dll(expected)
    require((directory / "manifest.json").read_bytes() == manifest_bytes(expected), "Independent native manifest differs")
    bridges = [audit(args.directory / f"epoch_nexus-{game}-{VERSION}.jar", game, expected) for game in games]
    require(len(bridges) == len(games) and all(bridge == expected for bridge in bridges), "Forge releases embed different bridge DLLs")
    print(f"All {len(bridges)} embedded DLLs match the independent native build byte for byte")
