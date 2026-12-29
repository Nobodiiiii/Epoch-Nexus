"""Bind each checked release to its actual inputs. No game, saves or JAR copies."""
from __future__ import annotations

import argparse
from hashlib import sha256
import json
from pathlib import Path
import subprocess
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
ACTIVE = {t["game"]: t for t in json.loads((ROOT / "scripts/release-targets.json").read_text("utf-8"))}
MANUAL = {t["game"]: t for t in json.loads((ROOT / "scripts/manual-targets.json").read_text("utf-8"))}
TARGETS = ACTIVE | MANUAL
VERSION = (ROOT / "VERSION").read_text("utf-8").strip()
NATIVE = Path("META-INF/nexus-native/windows-x86_64")
IDENTITY = "META-INF/nexus-build.properties"


def digest(files: list[str], cache: dict[Path, bytes]) -> str:
    result = sha256()
    for path in sorted(ROOT / name for name in files):
        paths = sorted(path.rglob("*")) if path.is_dir() else [path]
        for entry in paths:
            if entry.is_dir() or "__pycache__" in entry.parts or entry.suffix in {".pyc", ".md"}:
                continue
            if entry not in cache:
                cache[entry] = sha256(entry.read_bytes()).digest()
            result.update(entry.relative_to(ROOT).as_posix().encode() + b"\0" + cache[entry])
    return result.hexdigest()


def sources(target: dict) -> list[str]:
    module = target["module"]
    paths = ["VERSION", "LICENSE", "THIRD_PARTY_NOTICES", "licenses", "gradle/packaging.gradle",
             "gradle/wrapper", "native/gpu_bridge", "scripts/build_gpu_bridge.ps1",
             "src/protocol", "src/shared", "src/session", "src/render", "src/graphics",
             f"{module}/src/main", f"{module}/build.gradle", f"{module}/settings.gradle", f"{module}/gradle.properties"]
    if target["java"] == 8:
        paths += ["src/legacy", "src/legacy-core", "gradle/legacy.gradle", "gradle/portable.gradle", "tools/legacy/src"]
    else:
        paths += ["src/jdk17", "src/modern/java", "src/modern/resources", "src/modern/loader",
                  "src/modern/120plus", "src/modern/coremods", "gradle/zone-hooks.gradle"]
        if target["java"] == 17:
            paths += ["src/modern/forge", "gradle/forge.gradle", "gradle/nexus.gradle"]
    return paths


def checks(target: dict) -> list[str]:
    module = target["module"]
    paths = ["scripts/" + p for p in ("release-targets.json", "release_state.py", "audit_jars.py",
                                     "audit_jars.ps1", "build.ps1", "targets.ps1")]
    if target["game"] in MANUAL:
        paths.append("scripts/manual-targets.json")
    paths += ["src/audit/terrain", "src/test/java/com/nobodiiiii/nexus/bridge/TestFiles.java"]
    if target["java"] == 8:
        paths += ["src/audit/legacy", "scripts/audit_legacy_loaders.py"]
    else:
        paths += ["src/audit/modern", "src/audit/session"]
        if target["java"] == 17:
            paths += ["src/audit/java"]
    paths.extend(str(p.relative_to(ROOT)) for p in (ROOT / module / "src").glob("*[Aa]udit"))
    return paths


def fingerprint(path: Path) -> str:
    return sha256(path.read_bytes()).hexdigest() if path.is_file() else ""


def git(*args: str) -> str:
    return subprocess.check_output(["git", *args], cwd=ROOT, encoding="utf-8").strip()


def native_samples(target: dict, libraries: Path) -> tuple[list[Path], Path | None]:
    """Only inspect installed native code as data. No launcher or instance startup."""
    if target["java"] != 21:
        return [], None
    profile = target["profiles"][0]
    home = libraries.parent / "versions" / profile
    descriptor = home / (profile + ".json")
    jars = list((home / "mods").glob("sable-neoforge-*.jar"))
    if len(jars) > 1:
        raise SystemExit(f"Ambiguous Sable archives in {home / 'mods'}")
    runtime = []
    if descriptor.is_file():
        args = json.loads(descriptor.read_text("utf-8-sig"))["arguments"]["game"]
        neo = args[args.index("--fml.neoForgeVersion") + 1]
        form = args[args.index("--fml.neoFormVersion") + 1]
        version = f"{target['game']}-{form}"
        runtime = [libraries / f"net/neoforged/neoforge/{neo}/neoforge-{neo}-{part}.jar"
                   for part in ("client", "universal")]
        runtime.append(libraries / f"net/minecraft/client/{version}/client-{version}-srg.jar")
        for path in runtime:
            if not path.is_file():
                raise SystemExit(f"Missing installed runtime sample: {path}")
    return runtime, jars[0] if jars else None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["plan", "verify", "seal"])
    parser.add_argument("--game", action="append", required=True, choices=TARGETS)
    parser.add_argument("--releases", type=Path, default=ROOT / "build/releases")
    parser.add_argument("--bridge", type=Path, default=ROOT / "build/native/gpu-bridge/package")
    parser.add_argument("--mode", choices=["Quick", "Full", "Stress"], default="Quick")
    parser.add_argument("--checked", action="append", default=[], help="GAME:INPUT:ARCHIVE hashes before validation")
    parser.add_argument("--libraries", type=Path, default=ROOT / ".minecraft/libraries")
    args = parser.parse_args()
    cache, result = {}, []
    bridge = args.bridge / NATIVE
    native = fingerprint(bridge / "nexus_gpu_bridge.dll")
    manifest = fingerprint(bridge / "manifest.json")
    for game in dict.fromkeys(args.game):
        target = TARGETS[game]
        jar = args.releases / f"epoch_nexus-{game}-{VERSION}.jar"
        receipt = jar.with_suffix(".verified.json")
        paths = sources(target)
        source = digest(paths, cache)
        runtime, sable = native_samples(target, args.libraries.resolve())
        samples = "".join(fingerprint(p) for p in runtime + ([sable] if sable else []))
        inputs = sha256((source + digest(checks(target), cache) + native + manifest + samples).encode()).hexdigest()
        archive = fingerprint(jar)
        info = dict(game=game, source=source, inputs=inputs, sha256=archive, jar=jar.name, native=native)
        try:
            saved = json.loads(receipt.read_text("utf-8"))
        except (OSError, ValueError):
            saved = {}
        if args.action == "seal":
            if not archive or not native or not manifest or f"{game}:{inputs}:{archive}" not in args.checked:
                raise SystemExit(f"{game} inputs or JAR changed during validation. Run build again.")
            with ZipFile(jar) as z:
                props = dict(line.split("=", 1) for line in z.read(IDENTITY).decode("ascii").splitlines())
            if props["source"] != source or props["game"] != game:
                raise SystemExit(f"{game} embedded build identity is stale")
            info.update(mode=args.mode, revision=props["revision"])
        else:
            valid = bool(archive and native and manifest and isinstance(saved, dict)
                         and all(saved.get(key) == value for key, value in info.items()))
            if args.action == "verify" and not valid:
                raise SystemExit(f"{game} missing, stale or unverified JAR. Run scripts/build.ps1 -Game {game}.")
            info["runtime"] = [str(p) for p in runtime]
            info["sable"] = str(sable) if sable else ""
            info["cached"] = valid
            if args.action == "plan":
                dirty = bool(git("status", "--porcelain", "--", *paths))
                info["revision"] = git("rev-parse", "HEAD") + ("-dirty" if dirty else "")
        result.append(info)
    if args.action == "seal":
        # Publish only after all checks have completed against the same inputs.
        for info in result:
            path = (args.releases / info["jar"]).with_suffix(".verified.json")
            temp = path.with_suffix(".tmp")
            temp.write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")
            temp.replace(path)
    else:
        print(json.dumps(result))


if __name__ == "__main__":
    main()
