"""Read local, rate-limited status mirrors. Never open a game, hub or control channel."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import time

from quickplay import default_root, DEFAULT_GAME, GAME
from release_state import ROOT, VERSION, fingerprint


def observe(home: Path, game: str, *, pid=None, started_ms=0, expected="", max_age=10) -> dict:
    """PID, launch time and archive checks also protect manual runs from stale reports."""
    path = home / "nexus/control/status.json"
    result = {"profile": home.name, "game": game, "status": "missing"}
    try:
        data = json.loads(path.read_text(encoding="utf-8-sig"))
        updated = int(data["updatedAt"])
        age = time.time() - updated / 1000
        result.update(pid=int(data["pid"]), ageSeconds=round(age, 2), updatedAt=updated,
                      phase=data.get("phase"), managed=data.get("managed"), mounted=data.get("mounted"))
        runtime = data.get("runtime", {})
        if runtime.get("schema") == 1:
            result["runtime"] = runtime
            details = data.get("diagnostics", {})
            result["session"] = {key: details[key] for key in (
                "clientScreen", "zoneEndpointRole", "zonePlayPhase", "zoneHandoffCommit", "zoneUiPresented", "zoneCrossUseCount",
                "zoneCrossMenuOpens", "zoneFramePublished", "zonePresentedEpoch") if key in details}
            result["window"] = {key: value for key, value in details.items()
                                if key.startswith(("zoneFullscreen", "zoneWindowStyle")) or key in
                                ("zoneForegroundEpoch", "zoneWindowFocused", "zoneWindowArrival", "zoneBackgroundDraw", "zoneWaitDraw")}
        if data.get("version") != game or (pid is not None and result["pid"] != pid):
            result["status"] = "wrong_process"
        elif updated < started_ms or age > max_age or age < -2:
            result["status"] = "stale"
        elif runtime.get("schema") != 1:
            result["status"] = "no_diagnostics"
        elif runtime["build"].get("game") != game or not runtime["build"].get("sha256"):
            result["status"] = "unknown_build"
        elif expected and runtime["build"]["sha256"] != expected:
            result["status"] = "wrong_archive"
        else:
            result["status"] = "recent"
    except FileNotFoundError:
        pass
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
        result.update(status="unreadable", error=type(error).__name__)
    return result


def inspect(home: Path, game: str, max_age: float) -> dict:
    jars = sorted((home / "mods").glob(f"epoch_nexus-{game}-*.jar"))
    installed = {p.name: fingerprint(p) for p in jars}
    expected = fingerprint(ROOT / "build/releases" / f"epoch_nexus-{game}-{VERSION}.jar")
    result = observe(home, game, expected=expected, max_age=max_age)
    result.update(installed=installed, release=expected or None,
                  matchesRelease=bool(expected and list(installed.values()) == [expected]))
    return result


def sync_summary(runtime: dict):
    groups = runtime.get("timing", {}).get("sync", {})
    if not groups:
        print("  No synchronous call timings in this snapshot." if runtime.get("details")
              else "  Detailed diagnostics are disabled.")
        return
    print("  Local durations since process start. Round trips, dispatch and native calls include nested stages.")
    print(f'  {"Call":<12} {"Phase":<18} {"Count":>9} {"Total ms":>12} {"Mean us":>11} {"P95 <= us":>11} {"Max us":>12}')
    for kind, stages in groups.items():
        for name, values in stages.items():
            print(f'  {kind:<12} {name:<18} {values["count"]:9d} {values["totalMs"]:12.3f} '
                  f'{values["meanUs"]:11.2f} {str(values["p95UpperUs"]):>11} {values["maxUs"]:12.2f}')


def summary(row: dict, sync: bool = False):
    age = f'{row["ageSeconds"]:g}s' if "ageSeconds" in row else "-"
    print(f'{row["profile"]}  {row["status"]}  age={age}  pid={row.get("pid","-")}  phase={row.get("phase","-")}')
    print("  " + ("installed = release" if row["matchesRelease"] else "installed / release missing or different"))
    if "runtime" not in row:
        print("  No usable runtime snapshot. See --json for on-disk hashes.")
        return
    runtime = row["runtime"]
    build = runtime.get("build", {})
    print(f'  loaded={build.get("sha256","?")}  revision={build.get("revision","?")}')
    if sync:
        sync_summary(runtime)
        return
    for key, value in sorted(row.get("window", {}).items()):
        print(f'  {key} ' + json.dumps(value, ensure_ascii=False, separators=(",", ":")))
    for key, field in runtime.items():
        if key in {"since", "schema", "build"}:
            continue
        if key == "hooks":
            field = {name: value["binding"] + ("/ran" if value["executed"] else "/unseen")
                     for name, value in field.items()}
        if key == "timing":
            field = {**field, "nexusPhases": list(field.get("nexusPhases", {})), "sync": list(field.get("sync", {}))}
        if isinstance(field, dict):
            field = {name: value for name, value in field.items() if value not in (0, "", [], {})}
        if field:
            print(f'  {key} ' + json.dumps(field, ensure_ascii=False, separators=(",", ":"))[:600])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--minecraft-root", type=Path, default=default_root())
    parser.add_argument("--game", action="append", choices=list(GAME.values()))
    parser.add_argument("--max-age", type=float, default=10, help="Older snapshots are historical (seconds)")
    parser.add_argument("--json", action="store_true")
    parser.add_argument("--sync", action="store_true", help="Show synchronous call phases in microseconds")
    parser.add_argument("--profile", action="append", help="Read a named instance, including a modpack, from versions/")
    args = parser.parse_args()
    versions = args.minecraft_root / "versions"
    selected = GAME if args.game else DEFAULT_GAME
    if args.profile:
        selected = {}
        for name in args.profile:
            if not name or Path(name).name != name or name in (".", ".."):
                parser.error("Expected an instance folder name")
            game = GAME.get(name)
            if not game:
                try:
                    mirror = versions / name / "nexus/control/status.json"
                    game = json.loads(mirror.read_text(encoding="utf-8-sig"))["version"]
                except (OSError, ValueError, KeyError, TypeError):
                    parser.error(f"Cannot determine game version for {name}")
                if game not in GAME.values():
                    parser.error(f"Unsupported game version for {name}")
            selected[name] = game
    rows = [inspect(versions / name, game, args.max_age)
            for name, game in selected.items() if not args.game or game in args.game]
    if args.json:
        print(json.dumps(rows, ensure_ascii=False, indent=2))
    else:
        for row in rows:
            summary(row, args.sync)


if __name__ == "__main__":
    main()
