"""Prepare verified, independent legacy client runtimes. Never starts a game or edits a save."""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import re
import shlex
import tempfile
from urllib.request import Request, urlopen
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parent.parent
CACHE = ROOT / "build/legacy-runtime"
FILES = CACHE / "files"
PINNED = json.loads(Path(__file__).with_name("legacy-downloads.json").read_text(encoding="utf-8"))
GT = "1.7.10-Forge"
CLEAN = "1.12.2-Cleanroom"
BUNDLES = {
    "gt": ("lwjgl3ify-3.1.0-multimc.zip", 21),
    "0.4.4": ("Cleanroom-MMC-instance-0.4.4-alpha.zip", 21),
    "0.6.11": ("cleanroom-0.6.11-alpha.zip", 25),
    "0.7.20": ("cleanroom-0.7.20-alpha.zip", 25),
}
CLIENTS = {"1.7.10": "e80d9b3bf5085002218d4be59e668bac718abbc6", "1.12.2": "0f275bc1547d01fa5f56ba34bdc87d981ee12daf"}


def digest(path: Path, method: str) -> str:
    return hashlib.new(method, path.read_bytes()).hexdigest()


def verified_copy(data: bytes, path: Path, algorithm: str, expected: str) -> None:
    if not expected or hashlib.new(algorithm, data).hexdigest() != expected:
        raise ValueError(f"Digest mismatch for {path.name}")
    if path.exists():
        if digest(path, algorithm) != expected:
            raise FileExistsError(f"Refusing to overwrite a different local file {path}")
        return
    path.parent.mkdir(exist_ok=True, parents=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as temp:
        temp.write(data)
        staging = Path(temp.name)
    try:
        staging.rename(path)
    finally:
        staging.unlink(missing_ok=True)


def obtain(name: str, meta: dict, offline: bool, candidates=()) -> Path:
    if not re.fullmatch(r"[\w.+%-]+\.(jar|zip)", name):
        raise ValueError(f"Bad artifact name {name}")
    dest = FILES / name
    algorithm = "sha256" if meta.get("sha256") else "sha1"
    expected = meta[algorithm]
    for path in (dest, *candidates):
        if path.is_file() and digest(path, algorithm) == expected:
            if path != dest:
                verified_copy(path.read_bytes(), dest, algorithm, expected)
            return dest
    if offline:
        raise FileNotFoundError(f"Missing verified offline library {name}")
    url = meta["url"]
    if not url.startswith("https://"):
        raise ValueError(f"Expected an HTTPS source for {name}")
    primary = url.replace("https://repo1.maven.org/", "https://repo.maven.apache.org/")
    sources = (primary, url) if primary != url else (primary, primary)
    for attempt, location in enumerate(sources):
        try:
            with urlopen(Request(location, headers={"User-Agent": "Epoch-Nexus/offline-preparation"}),timeout=35) as response:
                data = response.read(96 << 20)
            if meta.get("size") and len(data) != meta["size"]:
                raise ValueError(f"Length mismatch for {name}")
            verified_copy(data,dest,algorithm,expected)
            return dest
        except OSError:
            if attempt:
                raise
    raise AssertionError(name)


def windows(library: dict) -> bool:
    allowed = not library.get("rules")
    for rule in library.get("rules", []):
        os_rule = rule.get("os", {})
        if os_rule.get("name", "windows") == "windows" and os_rule.get("arch", "x86_64") not in ("x86", "aarch64", "arm64"):
            allowed = rule.get("action") == "allow"
    name = library["name"]
    return allowed and not re.search(r":(linux|osx|macos|freebsd|windows-aarch|windows-x86$)|natives-(?!windows(?::|$))",name)


def artifact(name: str, info: dict, classifier: str = "") -> dict:
    group, module, version, *tail = name.split(":")
    if classifier:
        tail = [classifier]
        name += ":" + classifier
    if not all(re.fullmatch(r"[\w.+-]+", part) and ".." not in part for part in (group,module,version,*tail)):
        raise ValueError(f"Invalid Maven coordinate {name}")
    filename = info["url"].split("/")[-1]
    path = "/".join((group.replace(".","/"),module,version,filename))
    return {"name": name, "downloads": {"artifact": dict(info,path=path)}}


def collect(archive: ZipFile, vanilla: dict, gt: bool) -> tuple[list[dict],list[str],str]:
    patches = {n[8:-5]: json.loads(archive.read(n)) for n in archive.namelist()
               if n.startswith("patches/") and n.endswith(".json")}
    forge = patches["net.minecraftforge"]
    base = patches.get("net.minecraft",vanilla)
    lwjgl = patches.get("org.lwjgl3",patches.get("org.lwjgl"))
    args = list(forge.get("+jvmArgs",[]))
    rows = []
    if gt:
        patch = patches["me.eigenraven.lwjgl3ify.forgepatches"]
        args.extend(patch["+jvmArgs"])
        entry = "lwjgl3ify-3.1.0-forgePatches.jar"
        payload = archive.read("libraries/" + entry)
        checksum = hashlib.sha1(payload).hexdigest()
        verified_copy(payload,FILES / entry,"sha1",checksum)
        rows.append(artifact(patch["libraries"][0]["name"],{"url":entry,"size":len(payload),"sha1":checksum}))
    # Explicit loader overrides, including the empty replacements in modern Cleanroom, win over vanilla.
    overridden = {tuple(lib["name"].split(":")[:2]) for lib in forge["libraries"]}
    supplied = forge["libraries"] + lwjgl["libraries"] + [
        lib for lib in base["libraries"] if tuple(lib["name"].split(":")[:2]) not in overridden]
    for lib in supplied:
        if not windows(lib) or "999999.0-empty" in lib["name"]:
            continue
        downloads = lib.get("downloads",{})
        if downloads.get("artifact"):
            rows.append(artifact(lib["name"],downloads["artifact"]))
        key = lib.get("natives",{}).get("windows","").replace("${arch}","64")
        native = downloads.get("classifiers",{}).get(key)
        if native:
            rows.append(artifact(lib["name"],native,key))
    unique = {}
    for row in rows:
        info = row["downloads"]["artifact"]
        if info["sha1"] not in unique:
            unique[info["sha1"]] = row
    # The higher-priority launch patch starts the SDL event loop before Forge.
    entrypoint = patches["me.eigenraven.lwjgl3ify.launchargs"] if gt else forge
    return list(unique.values()),args,entrypoint["mainClass"]


def fetch_all(rows: list[dict], minecraft: Path, offline: bool) -> None:
    def fetch(row):
        info = row["downloads"]["artifact"]
        local = minecraft / "libraries" / info["path"]
        return obtain(local.name,info,offline,[local])
    failures = []
    with ThreadPoolExecutor(6) as pool:
        jobs = [(r,pool.submit(fetch,r)) for r in rows]
        for row,job in jobs:
            try:
                job.result()
            except Exception as failure:
                failures.append(f"{row['name']} {failure}")
    if failures:
        raise RuntimeError("Missing or invalid libraries\n" + "\n".join(failures))

def prepare(key: str, minecraft: Path, offline: bool, audit_only: bool, publish: bool) -> None:
    gt = key == "gt"
    game = "1.7.10" if gt else "1.12.2"
    original = minecraft / "versions" / (game+"-Forge")
    client = original / (original.name+".jar")
    if digest(client,"sha1") != CLIENTS[game]:
        raise ValueError(f"Expected the original {game} client in {original}")
    profile = json.loads((original / (original.name+".json")).read_text(encoding="utf-8-sig"))
    vanilla = next((p for p in profile.get("patches",[]) if p.get("id")=="game"),profile)
    bundle, major = BUNDLES[key]
    with ZipFile(obtain(bundle,PINNED[bundle],offline)) as archive:
        rows, flags, main = collect(archive,vanilla,gt)
    if audit_only:
        rows = [row for row in rows if re.match(
            r"org\.lwjgl:lwjgl(?:-opengl|-glfw|-sdl)?(?:-natives-windows)?:|top\.outlands:foundation:|"
            r"com\.cleanroommc:(?:cleanroom|lwjglxx|lwjgly):|com\.google\.code\.gson:gson:",
            row["name"])]
    if gt:
        for name,entry in PINNED.items():
            if name.endswith(".jar"):
                obtain(name,entry,offline,[original/"mods"/name])
    fetch_all(rows,minecraft,offline)
    print(f"PASS {key} Java {major}, {len(rows)} libraries verified")
    if audit_only:
        return
    destination = GT if gt else CLEAN
    runtime = {
        "id": destination, "type": "release", "mainClass": main,
        "assets": profile["assets"], "assetIndex": profile["assetIndex"],
        "javaVersion": {"majorVersion": major},
        "libraries": rows,
        "arguments": {
            "game": shlex.split(profile["minecraftArguments"]),
            "jvm": [*flags, "-Djava.library.path=${natives_directory}", "-cp", "${classpath}"],
        },
    }
    if not gt:
        runtime["arguments"]["jvm"].insert(0,"--enable-native-access=ALL-UNNAMED")
    for row in rows:
        info = row["downloads"]["artifact"]
        if not row["name"].startswith("org.lwjgl:") and ":natives-windows" in row["name"]:
            row["name"], classifier = row["name"].rsplit(":",1)
            row["natives"] = {"windows": classifier}
            row["downloads"] = {"classifiers": {classifier: info}}
        if not info["url"].startswith("https://"):
            del info["url"]
        if publish:
            local = minecraft / "libraries" / info["path"]
            if not local.resolve().is_relative_to((minecraft / "libraries").resolve()):
                raise ValueError("Library path leaves the launcher directory")
            verified_copy((FILES/local.name).read_bytes(),local,"sha1",info["sha1"])
    encoded = (json.dumps(runtime,indent=2,ensure_ascii=False)+"\n").encode("utf-8")
    (CACHE / (key+".json")).write_bytes(encoded)
    if publish:
        instance = minecraft / "versions" / destination
        if not instance.resolve().is_relative_to((minecraft / "versions").resolve()):
            raise ValueError("Redirected instance directory")
        if gt:
            # Do not rewrite the user's Forge/HMCL profile, JVM options or Java selection.
            target = instance / "nexus" / "lwjgl3ify.json"
        else:
            target = instance / (destination+".json")
            if target.exists() and target.read_bytes() != encoded:
                raise FileExistsError(f"Existing independent profile differs: {target}")
            verified_copy(client.read_bytes(),instance/(destination+".jar"),"sha1",CLIENTS[game])
            (instance / "mods").mkdir(exist_ok=True)
        verified_copy(encoded,target,"sha256",hashlib.sha256(encoded).hexdigest())
        print(f"Prepared {target}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--minecraft",type=Path,default=ROOT/".minecraft")
    parser.add_argument("--cleanroom",choices=("0.4.4","0.6.11","0.7.20"),default="0.7.20")
    parser.add_argument("--offline",action="store_true",help="Only use existing, verified local files")
    parser.add_argument("--publish",action="store_true",help="Install the classpaths and a separate Cleanroom profile")
    args = parser.parse_args()
    minecraft = args.minecraft.resolve(strict=True)
    FILES.mkdir(exist_ok=True,parents=True)
    for key in BUNDLES:
        prepare(key,minecraft,args.offline,key not in ("gt",args.cleanroom),args.publish)
    if args.publish:
        print("Run scripts/install_releases.ps1 -WithLegacyRequirements after building the four jars.")


if __name__ == "__main__":
    main()
