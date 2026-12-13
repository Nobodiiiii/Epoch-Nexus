"""Audit both Epoch Nexus Forge release archives."""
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
EVENT = b"Lnet/minecraftforge/eventbus/api/SubscribeEvent;"
VERSION = (Path(__file__).resolve().parents[1] / "VERSION").read_text(encoding="utf-8").strip()
NEXUS_LICENSE = "PolyForm Shield 1.0.0"
PLATFORMS = {"1.18.2": "[1.18.2]", "1.20.1": "[1.20.1]"}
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


def inspect_class(name, data):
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
    for entry in pool:
        if not entry or entry[0] not in (10, 11):
            continue
        owner, signature = struct.unpack(">HH", entry[1])
        owner_name = class_name(pool, owner)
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
    if EVENT in strings:
        require(access & 1, f"{name}: Forge event subscriber must be public")
        return True
    return False


def audit(jar, game, expected):
    with ZipFile(jar) as archive:
        require(archive.testzip() is None, f"Corrupt archive {jar}")
        entries = archive.namelist()
        names = set(entries)
        require(len(names) == len(entries), f"Duplicate entries in {jar}")
        require(PACKAGE + "NexusMod.class" in names, "Missing Epoch Nexus entry point")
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
        metadata = tomllib.loads(archive.read("META-INF/mods.toml").decode("utf-8"))
        require(metadata["license"] == NEXUS_LICENSE and metadata["clientSideOnly"] is True,
                "Wrong Forge distribution metadata")
        require(len(metadata["mods"]) == 1 and metadata["mods"][0]["modId"] == "epoch_nexus"
                and metadata["mods"][0]["displayName"] == "Epoch Nexus"
                and metadata["mods"][0]["authors"] == "Nobodiiiii"
                and metadata["mods"][0]["version"] == VERSION, "Wrong Epoch Nexus mod identity")
        require(set(metadata["dependencies"]) == {"epoch_nexus"}, "Wrong Forge dependency namespace")
        dependencies = metadata["dependencies"]["epoch_nexus"]
        require([d["modId"] for d in dependencies] == ["forge", "minecraft"]
                and all(d["side"] == "CLIENT" for d in dependencies)
                and dependencies[1]["versionRange"] == PLATFORMS[game], "Wrong dependency sides or game version")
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
                classes += 1
                subscriptions += inspect_class(name, data)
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
        for item in ("chunk_tuner", "zone_tuner"):
            recipe = json.loads(archive.read(f"data/epoch_nexus/recipes/{item}.json"))
            require(recipe["result"]["item"] == f"epoch_nexus:{item}", f"Wrong recipe for {item}")
            require(f"assets/epoch_nexus/models/item/{item}.json" in names
                    and f"assets/epoch_nexus/textures/item/{item}.png" in names, f"Missing assets for {item}")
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
    args = parser.parse_args()
    directory = args.bridge_dir / RESOURCE
    expected = (directory / DLL).read_bytes()
    validate_dll(expected)
    require((directory / "manifest.json").read_bytes() == manifest_bytes(expected), "Independent native manifest differs")
    bridges = [audit(args.directory / f"epoch_nexus-{game}-{VERSION}.jar", game, expected) for game in PLATFORMS]
    require(bridges[0] == bridges[1], "Forge releases embed different bridge DLLs")
    print("Both embedded DLLs match the independent native build byte for byte")
