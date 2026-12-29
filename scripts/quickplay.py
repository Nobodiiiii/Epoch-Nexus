"""Foreground launcher for local worlds and independently selected native peers."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import shlex
import subprocess
import sys
import time
import uuid
from zipfile import ZipFile

PROJECT = Path(__file__).resolve().parents[1]
NEXUS_VERSION = (PROJECT / "VERSION").read_text(encoding="utf-8").strip()
MINECRAFT_DIR = PROJECT / ".minecraft"
LIBRARIES_DIR = MINECRAFT_DIR / "libraries"
ASSETS_DIR = MINECRAFT_DIR / "assets"
VERSIONS_DIR = MINECRAFT_DIR / "versions"

STAGGER_TIMEOUT = 30
UTF8_JVM_ARGS = ("-Dfile.encoding=UTF-8", "-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8")


def read_json(path: Path) -> dict | list:
    return json.loads(path.read_text(encoding="utf-8-sig"))


DEFAULT_GAME = {name: row["game"] for row in read_json(PROJECT / "scripts/release-targets.json")
        for name in row["profiles"]}
GAME = DEFAULT_GAME | {name: row["game"] for row in read_json(PROJECT / "scripts/manual-targets.json")
                       for name in row["profiles"]}
PROFILES = {game.rsplit(".", 1)[0]: name for name, game in GAME.items()}
PROFILES["cleanroom"] = "1.12.2-Cleanroom"
GAME[PROFILES["cleanroom"]] = "1.12.2"


def default_root() -> Path:
    # A linked worktree normally has no local instances.
    if not (MINECRAFT_DIR / "versions").is_dir() and (PROJECT / ".git").is_file() and shutil.which("git"):
        git = subprocess.run(["git", "rev-parse", "--path-format=absolute", "--git-common-dir"],
                             cwd=PROJECT, capture_output=True, text=True, encoding="utf-8")
        if git.returncode == 0:
            shared = Path(git.stdout.strip()).parent / ".minecraft"
            if (shared / "versions").is_dir():
                return shared
    return MINECRAFT_DIR


def iter_values(raw) -> list[str]:
    if isinstance(raw, str):
        return [raw]
    if isinstance(raw, list):
        return [str(item) for item in raw]
    return []


def os_rule_allows(rules: list[dict] | None) -> bool:
    if not rules:
        return True
    allowed = False
    win_ver = ".".join(map(str, sys.getwindowsversion().platform_version)) if platform.system() == "Windows" else ""
    for rule in rules:
        if rule.get("features"):
            continue
        target = rule.get("os", {})
        if target:
            if target.get("name", "windows") != "windows":
                continue
            if target.get("arch", "x86_64") not in ("x86_64", "amd64", "x64"):
                continue
            if "version" in target and win_ver and not re.search(target["version"], win_ver):
                continue
        allowed = rule.get("action") == "allow"
    return allowed


def argument_rules_allow(rules: list[dict] | None, features: dict[str, bool]) -> bool:
    if not rules:
        return True
    allowed = False
    for rule in rules:
        target = rule.get("os", {})
        if target:
            if target.get("name", "windows") != "windows":
                continue
            if target.get("arch", "x86_64") not in ("x86_64", "amd64", "x64"):
                continue
        rule_features = rule.get("features", {})
        if any(features.get(key, False) != bool(expected) for key, expected in rule_features.items()):
            continue
        allowed = rule.get("action") == "allow"
    return allowed


def replace_tokens(text: str, replacements: dict[str, str]) -> str:
    return re.sub(r"\$\{([^}]+)\}", lambda match: replacements.get(match.group(1), match.group(0)), text)


def resolve_java(major: int, requested: str | None) -> Path:
    candidates: list[Path] = []
    if requested:
        candidates.append(Path(requested))
    for env_name in (f"NEXUS_JAVA{major}_HOME", f"JAVA{major}_HOME", f"JDK{major}_HOME", "JAVA_HOME"):
        value = os.environ.get(env_name)
        if value:
            candidates.append(Path(value))
    jdks = Path.home() / ".jdks"
    if jdks.is_dir():
        candidates.extend(sorted(jdks.glob(f"*{major}*"), reverse=True))
    if "LOCALAPPDATA" in os.environ:
        candidates.extend(sorted((Path(os.environ["LOCALAPPDATA"])/"Programs/Microsoft").glob(f"jdk-{major}*"),reverse=True))
    java_in_path = shutil.which("java")
    if java_in_path:
        candidates.append(Path(java_in_path).resolve().parents[1])

    if major == 8 and "LOCALAPPDATA" in os.environ:
        # Minecraft's legacy JRE can run a profile. Compiling still requires a full JDK.
        candidates.append(Path(os.environ["LOCALAPPDATA"]) / "Programs/Microsoft/mojang-jre-legacy")

    seen: set[Path] = set()
    for home in candidates:
        exe = home if home.name.lower() in ("java.exe", "javaw.exe") else home / "bin" / "java.exe"
        if not exe.is_file():
            continue
        resolved = exe.resolve()
        if resolved in seen:
            continue
        seen.add(resolved)
        probe = subprocess.run([str(resolved), "-version"], capture_output=True, text=True)
        version_text = (probe.stderr or "") + "\n" + (probe.stdout or "")
        expected = "1.8" if major == 8 else str(major)
        if f'version "{expected}.' in version_text or f"openjdk {expected}." in version_text.lower():
            return resolved
    raise FileNotFoundError(f"未找到可用的 Java {major}，请通过 --java{major}-home 指定 JDK 路径。")


def profile_metadata(name: str) -> Path:
    folder = VERSIONS_DIR / name
    if GAME[name] == "1.7.10":
        return folder / "nexus" / "lwjgl3ify.json"
    return folder / (name+".json")


def resolve_player(username: str | None, player_uuid: str | None, host: str) -> tuple[str, str]:
    cached_name: str | None = None
    cached_uuid: str | None = None
    for cache in (VERSIONS_DIR / host / "usercache.json", MINECRAFT_DIR / "usercache.json"):
        if not cache.is_file():
            continue
        try:
            entries = read_json(cache)
            if isinstance(entries, list) and entries:
                if username:
                    for entry in entries:
                        if isinstance(entry, dict) and entry.get("name", "").lower() == username.lower():
                            cached_name = entry["name"]
                            cached_uuid = entry.get("uuid")
                            break
                if cached_name is None and isinstance(entries[0], dict):
                    cached_name = entries[0].get("name")
                    cached_uuid = entries[0].get("uuid")
                if cached_name:
                    break
        except Exception:
            continue

    final_name = username or cached_name or "NexusPlayer"
    if player_uuid:
        final_uuid = uuid.UUID(player_uuid).hex
    elif cached_uuid and final_name.lower() == (cached_name or "").lower():
        final_uuid = uuid.UUID(cached_uuid).hex
    else:
        final_uuid = uuid.UUID(
            bytes=hashlib.md5(("OfflinePlayer:" + final_name).encode("utf-8")).digest(),
            version=3,
        ).hex
    return final_name, final_uuid


def newest_world(instance: Path) -> str:
    saves = instance / "saves"
    worlds = [path for path in saves.glob("*") if path.is_dir() and (path / "level.dat").is_file()]
    if not worlds:
        raise FileNotFoundError(f"在 {saves} 下未找到任何有效存档（缺少 level.dat）。")
    return max(worlds, key=lambda path: (path / "level.dat").stat().st_mtime).name


def resolve_world(instance: Path, requested: str | None) -> str:
    world = requested or newest_world(instance)
    level_dat = instance / "saves" / world / "level.dat"
    if not level_dat.is_file():
        available = sorted(p.name for p in (instance / "saves").glob("*") if p.is_dir() and (p / "level.dat").is_file())
        hint = f"可用存档：{', '.join(available)}" if available else "当前 saves 目录为空"
        raise FileNotFoundError(f"未找到存档 '{world}'（{level_dat}）。{hint}")
    return world


def file_is_locked(path: Path) -> bool:
    if not path.is_file():
        return False
    if platform.system() != "Windows":
        return False
    import msvcrt

    try:
        with path.open("r+b") as handle:
            msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
        return False
    except OSError:
        return True


def resolve_natives_dir(instance: Path, create: bool = True) -> Path:
    preferred = instance / "natives-windows-x86_64"
    fallback = instance / "natives"
    if preferred.is_dir() and any(preferred.glob("*.dll")):
        return preferred
    if fallback.is_dir() and any(fallback.glob("*.dll")):
        return fallback
    if create:
        preferred.mkdir(parents=True, exist_ok=True)
    return preferred


def collect_classpath_and_natives(profile: dict, natives_dir: Path, extract_natives: bool) -> list[Path]:
    paths: list[Path] = []
    seen: set[Path] = set()
    for library in profile.get("libraries", []):
        name = library.get("name", "")
        if not os_rule_allows(library.get("rules")) or ("natives-" in name and not re.search(r"natives-windows(?:-64)?(?::|$)", name)):
            continue
        downloads = library.get("downloads", {})
        artifact = downloads.get("artifact", {})
        classifiers = downloads.get("classifiers", {})
        classifier = library.get("natives", {}).get("windows")

        jar_path: Path | None = None
        if artifact and artifact.get("size") != 22 and "path" in artifact:
            jar_path = LIBRARIES_DIR / artifact["path"]
        elif not classifier or not classifiers:
            group, module, version, *flavor = name.split(":")
            jar_path = LIBRARIES_DIR / group.replace(".", "/") / module / version / (
                "-".join([module, version, *flavor]) + ".jar"
            )
        if jar_path is not None and jar_path not in seen:
            if not jar_path.is_file():
                raise FileNotFoundError(f"缺少依赖库：{jar_path}")
            seen.add(jar_path)
            paths.append(jar_path)

        if classifier and extract_natives:
            key = classifier.replace("${arch}", "64")
            info = classifiers.get(key)
            if info and "path" in info:
                archive_path = LIBRARIES_DIR / info["path"]
                if archive_path.is_file():
                    with ZipFile(archive_path) as archive:
                        for entry in archive.namelist():
                            if entry.lower().endswith(".dll"):
                                target = natives_dir / Path(entry).name
                                if not target.is_file():
                                    target.write_bytes(archive.read(entry))
    return paths


def dedupe_flag_pairs(args: list[str], unique_flags: set[str]) -> list[str]:
    result: list[str] = []
    seen: set[str] = set()
    index = 0
    while index < len(args):
        token = args[index]
        if token in unique_flags and index + 1 < len(args):
            if token not in seen:
                seen.add(token)
                result.extend((token, args[index + 1]))
            index += 2
            continue
        result.append(token)
        index += 1
    return result


def build_launch_command(
    java_exe: Path,
    profile_name: str,
    username: str,
    player_uuid: str,
    xmx: str,
    world: str | None = None,
    width: int | None = None,
    height: int | None = None,
    extract_natives: bool = True,
    game_directory: Path | None = None,
) -> tuple[list[str], Path]:
    source = VERSIONS_DIR / profile_name
    instance = game_directory or source
    profile_json = profile_metadata(profile_name)
    version_jar = source / f"{profile_name}.jar"
    if not profile_json.is_file() or not version_jar.is_file():
        raise FileNotFoundError(f"未找到完整的游戏实例配置：{source}")

    profile = read_json(profile_json)
    assert isinstance(profile, dict)
    if profile.get("inheritsFrom"):
        raise ValueError(f"{profile_json} 含未展开的 inheritsFrom，无法直接启动。")

    if GAME[profile_name] == "1.7.10" or profile_name == PROFILES["cleanroom"]:
        natives_dir = instance / "nexus" / "natives"
        if extract_natives:
            natives_dir.mkdir(parents=True, exist_ok=True)
    else:
        natives_dir = resolve_natives_dir(instance, create=extract_natives)
    need_extract = extract_natives and not any(natives_dir.glob("*.dll"))
    classpath = collect_classpath_and_natives(profile, natives_dir, need_extract)
    classpath.append(version_jar)

    asset_index = profile.get("assetIndex", {}).get("id", profile.get("assets", "5"))
    replacements = {
        "auth_player_name": username,
        "version_name": profile.get("id", profile_name),
        "game_directory": str(instance),
        "assets_root": str(ASSETS_DIR),
        "assets_index_name": str(asset_index),
        "auth_uuid": player_uuid,
        "auth_access_token": "0",
        "clientid": "",
        "auth_xuid": "",
        "user_type": "legacy",
        "version_type": "release",
        "natives_directory": str(natives_dir),
        "launcher_name": "NexusQuickPlay",
        "launcher_version": NEXUS_VERSION,
        "classpath": os.pathsep.join(map(str, classpath)),
        "classpath_separator": os.pathsep,
        "library_directory": str(LIBRARIES_DIR),
        "primary_jar_name": version_jar.name,
        "user_properties": "{}",
        "profile_properties": "{}",
        "auth_session": "0",
        "resolution_width": str(width or 0),
        "resolution_height": str(height or 0),
        "quickPlayPath": "quickPlay/nexus.json",
        "quickPlaySingleplayer": world or "",
        "quickPlayMultiplayer": "",
        "quickPlayRealms": "",
    }

    jvm_args: list[str] = [
        str(java_exe),
        f"-Xmx{xmx}",
        "-Xms512M",
        *UTF8_JVM_ARGS,
        f"-Dorg.lwjgl.system.SharedLibraryExtractPath={natives_dir}",
    ]
    for entry in profile.get("arguments", {}).get("jvm", []):
        if isinstance(entry, str):
            jvm_args.append(replace_tokens(entry, replacements))
        elif isinstance(entry, dict) and os_rule_allows(entry.get("rules")):
            for item in iter_values(entry.get("value")):
                jvm_args.append(replace_tokens(item, replacements))

    if "-cp" not in jvm_args and "-classpath" not in jvm_args:
        jvm_args.extend((f"-Djava.library.path={natives_dir}", "-cp", replacements["classpath"]))
    log4j_config = instance / "log4j2.xml"
    if log4j_config.is_file():
        jvm_args.append(f"-Dlog4j.configurationFile={log4j_config}")
    jvm_args = [arg for arg in jvm_args if not arg.startswith("-Dnexus.renderer=")]

    use_resolution = width is not None and height is not None
    use_quickplay = bool(world)
    features = {
        "has_custom_resolution": use_resolution,
        "is_demo_user": False,
        "has_quick_plays_support": use_quickplay,
        "is_quick_play_singleplayer": use_quickplay,
        "is_quick_play_multiplayer": False,
        "is_quick_play_realms": False,
    }
    game_args: list[str] = []
    template = profile.get("arguments", {}).get("game")
    if template is None:
        template = shlex.split(profile.get("minecraftArguments", ""))
    for entry in template:
        if isinstance(entry, str):
            game_args.append(replace_tokens(entry, replacements))
        elif isinstance(entry, dict) and argument_rules_allow(entry.get("rules"), features):
            for item in iter_values(entry.get("value")):
                game_args.append(replace_tokens(item, replacements))

    # HMCL-merged profiles may list quickPlay/resolution entries twice; keep a single occurrence.
    game_args = dedupe_flag_pairs(
        game_args,
        {"--quickPlayPath", "--quickPlaySingleplayer", "--width", "--height"},
    )
    if use_quickplay and "--quickPlaySingleplayer" not in game_args:
        game_args.extend(("--quickPlayPath", "quickPlay/nexus.json", "--quickPlaySingleplayer", world))
    if use_resolution and "--width" not in game_args:
        game_args.extend(("--width", str(width), "--height", str(height)))

    return [*jvm_args, profile["mainClass"], *game_args], instance


def spawn_foreground(command: list[str], instance: Path) -> tuple[subprocess.Popen, Path]:
    console_log = instance / "logs" / "quickplay-launcher.log"
    console_log.parent.mkdir(parents=True, exist_ok=True)
    launch_cmd = list(command)
    if platform.system() == "Windows":
        java_path = Path(launch_cmd[0])
        javaw = java_path.with_name("javaw.exe")
        if javaw.is_file():
            launch_cmd[0] = str(javaw)
    flags = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0) if platform.system() == "Windows" else 0
    with console_log.open("wb") as output:
        process = subprocess.Popen(
            launch_cmd,
            cwd=instance,
            stdin=subprocess.DEVNULL,
            stdout=output,
            stderr=subprocess.STDOUT,
            creationflags=flags,
            close_fds=True,
        )
    return process, console_log


def wait_for_main(profile: str, process: subprocess.Popen, log: Path) -> bool:
    """Wait past the main client's graphics startup, using only this launch's truncated console log."""
    print(f"[错峰启动] 等待 {profile} 开始加载资源，最多 {STAGGER_TIMEOUT} 秒…", flush=True)
    # Forge's early splash window also logs a GL version, well before the game renderer starts.
    markers = (b"Reloading ResourceManager:", b"Starting integrated minecraft server")
    overlap = max(map(len, markers)) - 1
    deadline = time.monotonic() + STAGGER_TIMEOUT
    offset = 0
    tail = b""
    while process.poll() is None:
        try:
            with log.open("rb") as output:
                output.seek(offset)
                chunk = output.read(65536)
                offset = output.tell()
        except OSError:
            chunk = b""
        data = tail + chunk
        if any(marker in data for marker in markers):
            return process.poll() is None
        tail = data[-overlap:]
        if time.monotonic() >= deadline:
            print(f"[错峰启动] 未检测到资源加载日志，{profile} 仍在运行，继续启动客端。", flush=True)
            return process.poll() is None
        if not chunk:
            time.sleep(0.25)
    return False


def check_startup(clients: list[tuple[str, subprocess.Popen, Path]], seconds: float = 20) -> int:
    """Keep the launcher around briefly to catch failures before a game window appears."""
    pending = clients.copy()
    deadline = time.monotonic() + seconds
    failed = False
    while pending:
        for client in pending.copy():
            profile, process, log = client
            code = process.poll()
            if code is None:
                continue
            pending.remove(client)
            print(f"[启动期间退出] {profile}（退出码 {code}）", file=sys.stderr)
            if code == 0:
                continue
            failed = True
            try:
                with log.open(encoding="utf-8", errors="replace") as lines:
                    cause = next((line.strip() for line in lines if line.startswith("Caused by:")), None)
                    if cause:
                        print(f"  {cause}", file=sys.stderr)
            except OSError:
                pass
            print(f"  日志: {log}", file=sys.stderr)
        if not pending or time.monotonic() >= deadline:
            break
        time.sleep(0.25)
    return int(failed)


def run_install(targets: list[tuple[str, str | None]]) -> None:
    install_script = PROJECT / "scripts" / "install_releases.ps1"
    env = dict(os.environ, NEXUS_BUILD_PYTHON=sys.executable)
    result = subprocess.run(
        ["pwsh", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(install_script),
         "-MinecraftRoot", str(MINECRAFT_DIR), "-Game", ",".join(GAME[name] for name, _ in targets),
         *(["-IncludeCleanroom"] if any(name == PROFILES["cleanroom"] for name, _ in targets) else [])],
        cwd=PROJECT,
        env=env,
    )
    if result.returncode != 0:
        raise RuntimeError(f"install_releases.ps1 退出码 {result.returncode}")


def available_profiles() -> list[str]:
    names = []
    for name in PROFILES.values():
        folder = VERSIONS_DIR / name
        if not (folder / f"{name}.jar").is_file():
            continue
        if profile_metadata(name).is_file():
            names.append(name)
    return names


def choose_profile(prompt: str, names: list[str], default: str) -> str | None:
    """Read from the launcher's own terminal. No external UI or keyboard hooks."""
    import ctypes
    import msvcrt

    print(f"\n{prompt}")
    index = names.index(default) if default in names else 0
    labels = [f"{name}  ({GAME[name]})" if not name.startswith(GAME[name]) else name for name in names]
    console = ctypes.windll.kernel32
    handle = ctypes.c_void_p(msvcrt.get_osfhandle(sys.stdout.fileno()))
    mode = ctypes.c_ulong()
    enable_vt = 0x0004  # ENABLE_VIRTUAL_TERMINAL_PROCESSING
    vt = (shutil.get_terminal_size().lines > len(names)
          and console.GetConsoleMode(handle, ctypes.byref(mode))
          and console.SetConsoleMode(handle, mode.value | enable_vt))
    try:
        print("↑ ↓ 选择    Enter 确认    Esc 返回")
        if not vt:
            for label in labels:
                print(f"    {label}")
        while True:
            if vt:
                rows = [f"\033[7m  > {label}  \033[0m" if i == index else f"    {label}"
                        for i, label in enumerate(labels)]
                print("\033[2K" + "\n\033[2K".join(rows), end="", flush=True)
            else:
                print(f"\r  > {labels[index]:<32}", end="", flush=True)
            key = msvcrt.getwch()
            if key in ("\0", "\xe0"):
                key = msvcrt.getwch()
                if key in ("H", "P"):
                    index = (index + (1 if key == "P" else -1)) % len(names)
            elif key == "\r":
                return names[index]
            elif key in ("\x1b", "\b"):
                return None
            if vt:
                print("\r" + (f"\033[{len(names)-1}A" if len(names) > 1 else ""), end="")
    finally:
        print()
        if vt:
            console.SetConsoleMode(handle, mode.value)


def select_pair(names: list[str], dry_run: bool = False) -> tuple[str, str] | None:
    if len({GAME[name] for name in names}) < 2:
        raise ValueError("双开需要至少两个不同游戏版本的完整实例。")
    host = PROFILES["1.20"]
    while True:
        host = choose_profile("Nexus  1/2  选择主端（Esc 取消）", names, host)
        if host is None:
            return None
        guests = [name for name in names if GAME[name] != GAME[host]]
        default = PROFILES["1.21"] if host != PROFILES["1.21"] else PROFILES["1.20"]
        action = "仅检查，不启动" if dry_run else "确认后启动"
        guest = choose_profile(f"2/2  主端 {host}   选择客端（{action}）", guests, default)
        if guest is not None:
            return host, guest


def configure_root(root: Path) -> None:
    global MINECRAFT_DIR, LIBRARIES_DIR, ASSETS_DIR, VERSIONS_DIR
    MINECRAFT_DIR = root.resolve()
    LIBRARIES_DIR = MINECRAFT_DIR / "libraries"
    ASSETS_DIR = MINECRAFT_DIR / "assets"
    VERSIONS_DIR = MINECRAFT_DIR / "versions"


def main() -> int:
    parser = argparse.ArgumentParser(
        description="选择两个不同版本的实例，或用 --only 单开。双击 quickplay.cmd 可进入列表。"
    )
    parser.add_argument("--world", help="主端要进入的存档文件夹名（支持 1.20.1 和 1.21.1）。")
    parser.add_argument("--only", choices=("both", *PROFILES), default="both", help="启动目标（默认 both）。")
    parser.add_argument("--select", action="store_true", help="显示主客端选择列表，可配合 --dry-run。")
    parser.add_argument("--host", choices=PROFILES, help="主端实例（默认 1.20）。")
    parser.add_argument("--username", help="玩家名（默认从 usercache.json 自动读取）。")
    parser.add_argument("--uuid", dest="player_uuid", help="玩家 UUID（默认匹配 usercache.json）。")
    parser.add_argument("--xmx", default="4G", help="JVM 最大堆内存（默认 4G）。")
    parser.add_argument("--width", type=int, help="可选窗口宽度（需同时指定 --height）。")
    parser.add_argument("--height", type=int, help="可选窗口高度（需同时指定 --width）。")
    parser.add_argument("--peer", choices=PROFILES, help="客端实例（默认 1.21）。")
    parser.add_argument("--minecraft-root", type=Path, default=default_root(),
                        help="使用已有实例目录，适用于独立 Git 工作树。")
    for major in (8, 17, 21, 25):
        parser.add_argument(f"--java{major}-home", help=f"指定 Java {major} 目录或 java.exe 路径")
    parser.add_argument("--install", action="store_true", help="启动前先安装 build/releases 中的最新模组 JAR。")
    parser.add_argument("--dry-run", action="store_true", help="仅检查配置并打印启动摘要，不实际启动游戏。")
    args = parser.parse_args()

    configure_root(args.minecraft_root)
    if not VERSIONS_DIR.is_dir():
        parser.error(f"找不到实例目录 {VERSIONS_DIR}，可用 --minecraft-root 指定已有 .minecraft 目录。")

    if (args.width is None) != (args.height is None):
        parser.error("--width 与 --height 必须同时指定。")

    interactive = os.name == "nt" and sys.stdin.isatty() and sys.stdout.isatty()
    if args.select and (args.host or args.peer or args.only != "both" or not interactive):
        parser.error("--select 需要 Windows 交互终端，不能与 --host、--peer 或单开同时使用。")
    if args.only != "both":
        host, guest = PROFILES[args.only], None
    elif args.select or (interactive and not (args.host or args.peer or args.dry_run or args.world)):
        try:
            pair = select_pair(available_profiles(), args.dry_run)
        except ValueError as error:
            parser.error(str(error))
        except KeyboardInterrupt:
            pair = None
        if pair is None:
            print("已取消启动。")
            return 0
        host, guest = pair
    else:
        host = PROFILES[args.host or ("1.21" if args.peer == "1.20" else "1.20")]
        guest = PROFILES[args.peer or ("1.20" if args.host == "1.21" else "1.21")]
    if guest and GAME[host] == GAME[guest]:
        parser.error("主端与客端必须使用不同的 Minecraft 版本。")
    if args.world and GAME[host] not in ("1.20.1", "1.21.1"):
        parser.error(f"{host} 不支持 --world，请在主菜单中打开存档。")

    world = None
    if args.world or host == PROFILES["1.20"]:
        try:
            world = resolve_world(VERSIONS_DIR / host, args.world)
        except FileNotFoundError as error:
            if args.world:
                parser.error(str(error))
            print(f"{host} 没有可用存档，将打开主菜单。")
    targets = [(host, world)]
    if guest:
        targets.append((guest, None))
        print(f"主端 {host}    客端 {guest}")
    username, player_uuid = resolve_player(args.username, args.player_uuid, host)

    # Check instance / world locks up front so we never collide with a running client.
    locked: list[str] = []
    for profile_name, world in targets:
        instance = VERSIONS_DIR / profile_name
        if file_is_locked(instance / "nexus" / "instance.lock"):
            locked.append(f"{profile_name}（instance.lock 被占用，客户端可能正在运行）")
        if world and file_is_locked(instance / "saves" / world / "session.lock"):
            locked.append(f"{profile_name} 存档 '{world}'（session.lock 被占用）")
    if locked and not args.dry_run:
        print("启动取消，检测到已有运行中的实例或存档锁：", file=sys.stderr)
        for item in locked:
            print(f"  - {item}", file=sys.stderr)
        return 1

    prepared: list[tuple[str, str | None, list[str], Path]] = []
    for profile_name, world in targets:
        metadata = read_json(profile_metadata(profile_name))
        major = int(metadata.get("javaVersion", {}).get("majorVersion",17))
        java_exe = resolve_java(major,getattr(args,f"java{major}_home",None))
        print(f"{profile_name} · Java {major} · {java_exe}")
        command, instance = build_launch_command(
            java_exe=java_exe,
            profile_name=profile_name,
            username=username,
            player_uuid=player_uuid,
            xmx=args.xmx,
            world=world,
            width=args.width,
            height=args.height,
            extract_natives=not args.dry_run,
        )
        prepared.append((profile_name, world, command, instance))

    print(f"Player  : {username} ({player_uuid})")
    if args.dry_run:
        for profile_name, world, command, instance in prepared:
            if profile_name == guest:
                print(f"[DRY] 等待主端开始加载资源（最多 {STAGGER_TIMEOUT} 秒）")
            mode = f"QuickPlay -> {world}" if world else "Title Screen (主菜单)"
            print(f"[DRY] {profile_name} | {mode} | args={len(command)}")
            tail = [arg for arg in command if arg.startswith("--quickPlay") or arg == world]
            if tail:
                print(f"      quickPlay: {tail}")
            print(f"      cwd      : {instance}")
        return 0

    if args.install:
        run_install(targets)
    clients = []
    for profile_name, world, command, instance in prepared:
        if clients:
            main_name, main_process, main_log = clients[0]
            if not wait_for_main(main_name, main_process, main_log):
                print(f"主端已退出，取消启动 {profile_name}。", file=sys.stderr)
                return check_startup(clients, seconds=0)
            if file_is_locked(instance / "nexus" / "instance.lock"):
                print(f"{profile_name} 在等待期间已被占用，取消重复启动。", file=sys.stderr)
                return 1
        process, log_path = spawn_foreground(command, instance)
        clients.append((profile_name, process, log_path))
        mode = f"QuickPlay -> {world}" if world else "主菜单"
        print(f"[启动中] {profile_name} (PID={process.pid}) | {mode}")
        print(f"         日志: {log_path}")
    print("正在检查客户端启动情况，最多等待 20 秒…", flush=True)
    return check_startup(clients)


if __name__ == "__main__":
    raise SystemExit(main())
