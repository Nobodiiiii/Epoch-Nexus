"""One-click foreground launcher: 1.20.1-Forge QuickPlay into a world + 1.18.2-Forge to title screen."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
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

MAIN_PROFILE = "1.20.1-Forge"
SPECIAL_PROFILE = "1.18.2-Forge"
STAGGER_TIMEOUT = 30
UTF8_JVM_ARGS = ("-Dfile.encoding=UTF-8", "-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8")


def read_json(path: Path) -> dict | list:
    return json.loads(path.read_text(encoding="utf-8-sig"))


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


def resolve_java17(requested: str | None) -> Path:
    candidates: list[Path] = []
    if requested:
        candidates.append(Path(requested))
    for env_name in ("JAVA17_HOME", "JDK17_HOME", "JAVA_HOME"):
        value = os.environ.get(env_name)
        if value:
            candidates.append(Path(value))
    jdks = Path.home() / ".jdks"
    if jdks.is_dir():
        candidates.extend(sorted(jdks.glob("*17*"), reverse=True))
    java_in_path = shutil.which("java")
    if java_in_path:
        candidates.append(Path(java_in_path).resolve().parents[1])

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
        if 'version "17.' in version_text or "openjdk 17." in version_text.lower():
            return resolved
    raise FileNotFoundError("未找到可用的 Java 17，请通过 --java17-home 指定 JDK 17 路径。")


def resolve_player(username: str | None, player_uuid: str | None) -> tuple[str, str]:
    cached_name: str | None = None
    cached_uuid: str | None = None
    for cache in (VERSIONS_DIR / MAIN_PROFILE / "usercache.json", MINECRAFT_DIR / "usercache.json"):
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


def resolve_natives_dir(instance: Path) -> Path:
    preferred = instance / "natives-windows-x86_64"
    fallback = instance / "natives"
    if preferred.is_dir() and any(preferred.glob("*.dll")):
        return preferred
    if fallback.is_dir() and any(fallback.glob("*.dll")):
        return fallback
    preferred.mkdir(parents=True, exist_ok=True)
    return preferred


def collect_classpath_and_natives(profile: dict, natives_dir: Path, extract_natives: bool) -> list[Path]:
    paths: list[Path] = []
    seen: set[Path] = set()
    for library in profile.get("libraries", []):
        name = library.get("name", "")
        if not os_rule_allows(library.get("rules")) or ("natives-" in name and not name.endswith("natives-windows")):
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
) -> tuple[list[str], Path]:
    instance = VERSIONS_DIR / profile_name
    profile_json = instance / f"{profile_name}.json"
    version_jar = instance / f"{profile_name}.jar"
    if not profile_json.is_file() or not version_jar.is_file():
        raise FileNotFoundError(f"未找到完整的 Forge 实例配置：{instance}")

    profile = read_json(profile_json)
    assert isinstance(profile, dict)
    if profile.get("inheritsFrom"):
        raise ValueError(f"{profile_json} 含未展开的 inheritsFrom，无法直接启动。")

    natives_dir = resolve_natives_dir(instance)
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

    log4j_config = instance / "log4j2.xml"
    if log4j_config.is_file():
        jvm_args.append(f"-Dlog4j.configurationFile={log4j_config}")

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
    for entry in profile.get("arguments", {}).get("game", []):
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


def wait_for_main(process: subprocess.Popen, log: Path) -> bool:
    """Wait past the main client's graphics startup, using only this launch's truncated console log."""
    print(f"[错峰启动] 等待 {MAIN_PROFILE} 开始加载资源，最多 {STAGGER_TIMEOUT} 秒…", flush=True)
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
            print(f"[错峰启动] 未检测到资源加载日志，{MAIN_PROFILE} 仍在运行，继续启动客端。", flush=True)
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


def run_install() -> None:
    install_script = PROJECT / "scripts" / "install_releases.ps1"
    env = dict(os.environ, NEXUS_BUILD_PYTHON=sys.executable)
    result = subprocess.run(
        ["pwsh", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(install_script)],
        cwd=PROJECT,
        env=env,
    )
    if result.returncode != 0:
        raise RuntimeError(f"install_releases.ps1 退出码 {result.returncode}")


def main() -> int:
    parser = argparse.ArgumentParser(
        description="先启动 1.20.1-Forge QuickPlay 进入世界，待主端加载资源时再启动 1.18.2-Forge 进入主菜单。"
    )
    parser.add_argument("--world", help="1.20.1 要进入的存档文件夹名（默认自动选择最新存档）。")
    parser.add_argument("--only", choices=("both", "1.20", "1.18"), default="both", help="启动目标（默认 both）。")
    parser.add_argument("--username", help="玩家名（默认从 usercache.json 自动读取）。")
    parser.add_argument("--uuid", dest="player_uuid", help="玩家 UUID（默认匹配 usercache.json）。")
    parser.add_argument("--xmx", default="4G", help="JVM 最大堆内存（默认 4G）。")
    parser.add_argument("--width", type=int, help="可选窗口宽度（需同时指定 --height）。")
    parser.add_argument("--height", type=int, help="可选窗口高度（需同时指定 --width）。")
    parser.add_argument("--java17-home", help="指定 JDK 17 目录或 java.exe 路径。")
    parser.add_argument("--install", action="store_true", help="启动前先安装 build/releases 中的最新模组 JAR。")
    parser.add_argument("--dry-run", action="store_true", help="仅检查配置并打印启动摘要，不实际启动游戏。")
    args = parser.parse_args()

    if (args.width is None) != (args.height is None):
        parser.error("--width 与 --height 必须同时指定。")

    if args.install and not args.dry_run:
        run_install()

    java_exe = resolve_java17(args.java17_home)
    username, player_uuid = resolve_player(args.username, args.player_uuid)

    targets: list[tuple[str, str | None]] = []
    if args.only in ("both", "1.20"):
        world = resolve_world(VERSIONS_DIR / MAIN_PROFILE, args.world)
        targets.append((MAIN_PROFILE, world))
    if args.only in ("both", "1.18"):
        targets.append((SPECIAL_PROFILE, None))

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

    print(f"Java 17 : {java_exe}")
    print(f"Player  : {username} ({player_uuid})")
    if args.dry_run:
        for profile_name, world, command, instance in prepared:
            if args.only == "both" and profile_name == SPECIAL_PROFILE:
                print(f"[DRY] 等待主端开始加载资源（最多 {STAGGER_TIMEOUT} 秒）")
            mode = f"QuickPlay -> {world}" if world else "Title Screen (主菜单)"
            print(f"[DRY] {profile_name} | {mode} | args={len(command)}")
            tail = [arg for arg in command if arg.startswith("--quickPlay") or arg == world]
            if tail:
                print(f"      quickPlay: {tail}")
            print(f"      cwd      : {instance}")
        return 0

    clients = []
    for profile_name, world, command, instance in prepared:
        if clients and profile_name == SPECIAL_PROFILE:
            _, main_process, main_log = clients[0]
            if not wait_for_main(main_process, main_log):
                print(f"主端已退出，取消启动 {SPECIAL_PROFILE}。", file=sys.stderr)
                return check_startup(clients, seconds=0)
            if file_is_locked(instance / "nexus" / "instance.lock"):
                print(f"{SPECIAL_PROFILE} 在等待期间已被占用，取消重复启动。", file=sys.stderr)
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
