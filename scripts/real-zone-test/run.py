"""Background startup checks and operator-driven acceptance on a guarded private desktop."""
from __future__ import annotations

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import queue
import socket
import subprocess
import sys
import threading
import time
import traceback
import uuid

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
import quickplay as launcher
from diagnose import observe
from release_state import ROOT, VERSION, fingerprint

SIGNALS = {"pair", "handoff", "ui", "port", "actor", "space", "shape", "reopen"}
TITLE_SCREENS = {"net.minecraft.client.gui.GuiMainMenu", "net.minecraft.client.gui.screen.MainMenuScreen",
                 "net.minecraft.client.gui.screens.TitleScreen"}


def catalog():
    scenes = launcher.read_json(HERE / "scenes.json")
    cases = {}
    for path in sorted((HERE / "cases").glob("*.json")):
        for case in launcher.read_json(path):
            name = case["id"]
            if (not name or name in cases or not case["scenes"] or set(case["scenes"]) - scenes.keys()
                    or not case["trigger"] or not case["steps"] or not case["expected"]
                    or case["status"] not in ("未经实机验证", "待实现")
                    or set(case.get("evidence", [])) - SIGNALS):
                raise ValueError(f"用例格式或编号不正确 {path.name} / {name}")
            cases[name] = case
    if not cases:
        raise ValueError("没有验收用例")
    return scenes, cases


def record(path, report):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temp.replace(path)


def unlink_mod(link, file_id):
    if link.is_file() and link.stat().st_ino == file_id and not link.is_symlink():
        link.unlink()


def prepare(scene, folder, args, links, report):
    profiles = [scene["host"], scene["peer"]]
    command = [sys.executable, "-B", "-X", "utf8", str(HERE.parent / "release_state.py"),
               "verify", "--libraries", str(launcher.LIBRARIES_DIR)]
    for profile in profiles:
        command.extend(["--game", launcher.GAME[profile]])
    verified = json.loads(subprocess.check_output(command, cwd=ROOT))
    expected = {row["game"]: row["sha256"] for row in verified}
    with socket.socket() as reserve:
        reserve.bind(("127.0.0.1", 0))
        port = reserve.getsockname()[1]
    player = uuid.uuid4().hex
    launches, descriptors = [], []
    for profile in profiles:
        game = launcher.GAME[profile]
        source = launcher.VERSIONS_DIR / profile
        if launcher.file_is_locked(source / "nexus/instance.lock"):
            raise RuntimeError(f"{profile} 正在使用，请先保存退出。")
        mods = sorted((source / "mods").glob("*.jar"))
        nexus = [m for m in mods if m.name.lower().startswith("epoch_nexus-")]
        if len(nexus) != 1 or nexus[0].name != f"epoch_nexus-{game}-{VERSION}.jar" or fingerprint(nexus[0]) != expected[game]:
            raise RuntimeError(f"{profile} 安装包与验证过的发行包不符。请核对安装状态。")
        if args.scene == "sable" and profile == profiles[0] and not any(m.name.startswith("sable-neoforge-") for m in mods):
            raise RuntimeError("Sable 场景缺少主端模组")
        # New game directory, never an existing world. Only link JARs for the lifetime of this job.
        home = folder / "versions" / profile
        (home / "mods").mkdir(parents=True)
        # The first-launch narrator speaks via Windows speech, outside OpenAL.
        # Only seed a brand new private home. Never edit the installed profile.
        with (home / "options.txt").open("x", encoding="utf-8") as options:
            options.write("onboardAccessibility:false\nnarrator:0\nsoundCategory_master:0.0\n")
        for mod in mods:
            if mod.is_symlink() or not mod.is_file():
                raise ValueError(f"模组不是普通文件 {mod}")
            link = home / "mods" / mod.name
            link.hardlink_to(mod)
            links.callback(unlink_mod, link, link.stat().st_ino)
        metadata = launcher.read_json(launcher.profile_metadata(profile))
        major = int(metadata["javaVersion"]["majorVersion"])
        java = launcher.resolve_java(major, None)
        argv, cwd = launcher.build_launch_command(java, profile, "NexusAudit", player, args.xmx, game_directory=home)
        if argv.count("--gameDir") != 1 or Path(argv[argv.index("--gameDir") + 1]).resolve() != home.resolve():
            raise ValueError(f"拒绝非隔离的启动配置 {profile}")
        argv.insert(1, f"-Dnexus.hubPort={port}")
        argv.insert(2, f"-XX:ErrorFile={folder / (game + '-hs_err_pid%p.log')}")
        launches.append((argv, cwd, folder / (game + "-console.log")))
        descriptors.append((home, game, expected[game]))
        report["profiles"][profile] = dict(java=major, sha256=expected[game], mods=[m.name for m in mods])
    return launches, descriptors


def sample(job, clients, started):
    job.check()
    rows = []
    for process, (home, game, sha) in zip(job.processes, clients, strict=True):
        code = process.poll()
        if code is not None:
            raise RuntimeError(f"{home.name} 提前退出，代码 {code}")
        rows.append(observe(home, game, pid=process.pid, started_ms=started, expected=sha, max_age=12))
    return rows


def ready(rows):
    return all(row["status"] == "recent" for row in rows)


def startup(job, clients, started, scene):
    # A loader warning can wait five minutes for operator input before continuing.
    until = time.monotonic() + (600 if scene == "startup" else 300)
    while True:
        rows = sample(job, clients, started)
        if ready(rows):
            if scene == "startup":
                if all(row["session"].get("clientScreen") in TITLE_SCREENS for row in rows):
                    return rows
            elif scene == "sable" and rows[0]["runtime"]["space"]["adapter"] != "bound":
                if rows[0]["runtime"]["space"]["adapter"] != "not_applicable":
                    raise RuntimeError("Sable 主端适配无法绑定")
            else:
                return rows
        if time.monotonic() >= until:
            state = [(r["profile"], r["status"], r.get("session", {}).get("clientScreen")) for r in rows]
            raise TimeoutError(f"启动检查超时 {scene} {state}")
        time.sleep(1)


def activity(before, after):
    """Facts observed during one case only. An absent counter is never a successful action."""
    old, new = before.get("runtime", {}), after["runtime"]
    events = set()
    def increased(group, key):
        return new[group].get(key, 0) > old.get(group, {}).get(key, 0)
    if increased("render", "zonePairAccepted"):
        events.add("pair")
    if increased("ports", "write"):
        events.add("port-write")
    if increased("ports", "receipt"):
        events.add("port-reply")
    if increased("entities", "invoked"):
        events.add("actor-invoke")
    if increased("entities", "receipt"):
        events.add("actor-reply")
    if new["space"]["adapter"] == "bound" and increased("space", "resolved"):
        events.add("space")
    if increased("space", "shape_change"):
        events.add("shape")
    for key in ("zoneUiPresented", "zoneCrossMenuOpens"):
        if after["session"].get(key, 0) > 0 and after["session"][key] != before.get("session", {}).get(key):
            events.add("ui")
    return events


def outstanding(row, group, kind):
    data = row["runtime"][group]
    return data.get(kind + "Pending") != 0 or data.get(kind + "Uncertain") is not False


def prompt():
    answer = queue.Queue()
    def read():
        try:
            answer.put(input("p 通过 / f 失败 / s 跳过 / q 结束，后接实际观察或原因 > ").strip())
        except EOFError:
            answer.put("q 输入已关闭")
    threading.Thread(target=read, daemon=True).start()
    return answer


def exercise(case, job, clients, started, entry):
    print(f"\n[{case['id']}] {case['trigger']}")
    for n, step in enumerate(case["steps"], 1):
        print(f"  {n}. {step}")
    print("预期 " + case["expected"], flush=True)
    baseline = sample(job, clients, started)
    entry["before"] = baseline
    if not ready(baseline):
        raise RuntimeError("用例开始前双端状态不可用")
    previous, events, commits = baseline, set(), set()
    initial = baseline[0]["session"].get("zoneHandoffCommit", {}).get("committed")
    closed = False
    answer = prompt()
    while True:
        rows = sample(job, clients, started)
        observed = set(events)
        if ready(rows):
            for old, new in zip(previous, rows, strict=True):
                events.update(activity(old, new))
            host, peer = rows
            stamp = host["session"].get("zoneHandoffCommit", {}).get("committed")
            if stamp is not None and stamp != initial:
                commits.add(stamp)
            if host["phase"] == "NO_WORLD" and previous[0]["phase"] != "NO_WORLD":
                closed = True
            if closed and host["phase"] != "NO_WORLD" and peer["managed"] and "pair" in activity(previous[0], host):
                events.add("reopen")
            observed = set(events)
            if len(commits) >= 2:
                observed.add("handoff")
            if {"port-write", "port-reply"} <= events and not any(outstanding(r, "ports", "port") for r in rows):
                observed.add("port")
            if {"actor-invoke", "actor-reply"} <= events and not any(outstanding(r, "entities", "actor") for r in rows):
                observed.add("actor")
            previous = rows
        missing = sorted(set(case.get("evidence", [])) - observed)
        if not ready(rows):
            missing.append("recent_status")
        elif any(h["binding"] == "missing" for row in rows for h in row["runtime"]["hooks"].values()):
            missing.append("native_binding")
        entry.update(after=rows, observed=sorted(observed), missing=missing, handoffs=len(commits))
        try:
            line = answer.get(timeout=1)
        except queue.Empty:
            continue
        op, _, note = line.partition(" ")
        if op.lower() not in ("p", "s", "q", "f") or not note.strip():
            print("请输入字母、空格和观察记录。")
            answer = prompt()
            continue
        verdict = {"p":"passed", "s":"skipped", "q":"aborted", "f":"failed"}[op.lower()]
        if verdict == "passed" and missing:
            print("缺少本轮证据 " + ", ".join(missing) + "。可继续操作，或记录跳过或失败。")
            answer = prompt()
            continue
        entry.update(status=verdict, observation=note.strip(), finished=int(time.time()*1000))
        return verdict


def run(args, scene, cases):
    from job import game_job
    folder = ROOT / "build/real-zone-test" / (time.strftime("%Y%m%d-%H%M%S-") + args.scene + "-" + uuid.uuid4().hex[:6])
    folder.mkdir(parents=True)
    path = folder / "report.json"
    report = dict(scene=scene, status="preparing", profiles={}, cases=[], desktopIsolation={},
                  startupOnly=bool(args.startup), hardwareInputByOperator=not args.startup, systemInputInjection=False)
    print(f"报告 {path}", flush=True)
    record(path, report)
    try:
        with ExitStack() as links:
            launches, clients = prepare(scene, folder, args, links, report)
            desktop = report["desktopIsolation"]
            report.update(started=int(time.time()*1000), status="starting")
            with game_job(launches, dict(os.environ), desktop) as job:
                report["clients"] = [p.pid for p in job.processes]
                if (not all(desktop.get(key) for key in ("name", "workDesktop", "trayReady", "returnReady", "mouseGuardReady"))
                        or desktop["name"] == desktop["workDesktop"]
                        or sorted(report["clients"]) != desktop.get("guardedProcessIds")):
                    raise RuntimeError("隔离桌面未覆盖两个游戏进程")
                record(path, report)
                report["initial"] = startup(job, clients, report["started"], args.scene)
                if args.startup:
                    report["status"] = "title_reached"
                    report["shutdown"] = "job_cleanup_at_title"
                    record(path, report)
                    for row in report["initial"]:
                        print(row["profile"], row["session"]["clientScreen"], row["runtime"]["build"]["sha256"])
                else:
                    report["status"] = "running"
                    print("用托盘进入游戏桌面。使用返回按钮回到这里记录每项结果。")
                    print(scene["setup"], flush=True)
                    for case in cases:
                        entry = {"case":case, "status":"pending" if case["status"] == "待实现" else "running"}
                        report["cases"].append(entry)
                        record(path, report)
                        if entry["status"] == "pending":
                            continue
                        verdict = exercise(case, job, clients, report["started"], entry)
                        record(path, report)
                        if verdict == "aborted":
                            break
                    print("请在游戏中正常保存退出，关闭两个客户端。等待两端自行退出。", flush=True)
                    while job.active():
                        job.check()
                        time.sleep(1)
                    report["exitCodes"] = [p.poll() for p in job.processes]
                    if report["exitCodes"] != [0, 0]:
                        raise RuntimeError(f"退出异常 {report['exitCodes']}")
            if (desktop.get("processesAfterCleanup") != 0 or not desktop.get("desktopHandlesClosed")
                    or desktop.get("inputDesktopAfterCleanup") != desktop["workDesktop"]):
                raise RuntimeError("游戏进程或隔离桌面清理未完成")
        if args.startup:
            report["status"] = "passed"
        else:
            results = [c["status"] for c in report["cases"]]
            report["status"] = ("failed" if "failed" in results else "passed" if results == ["passed"]*len(cases)
                                else "incomplete")
    except BaseException:
        report.update(status="failed", error=traceback.format_exc())
        raise
    finally:
        report["finished"] = int(time.time()*1000)
        record(path, report)
    print(f"{report['status']}  {path}")
    return 0 if report["status"] == "passed" else 1


def main():
    scenes, cases = catalog()
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--scene", choices=scenes)
    mode.add_argument("--startup", nargs=2, choices=launcher.PROFILES, metavar=("HOST", "PEER"),
                      help="后台验证两个实例进入主菜单并清理，不打开世界。可选 " + ", ".join(launcher.PROFILES))
    parser.add_argument("--case", choices=cases, action="append", dest="cases")
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--minecraft-root", type=Path, default=launcher.default_root())
    parser.add_argument("--xmx", default="4G")
    args = parser.parse_args()
    if args.startup:
        if args.cases or args.list:
            parser.error("--startup 不与 --case 或 --list 同用")
        if os.name != "nt":
            parser.error("后台虚拟桌面需要 Windows")
        host, peer = (launcher.PROFILES[key] for key in args.startup)
        if launcher.GAME[host] == launcher.GAME[peer]:
            parser.error("主端与客端必须使用不同的 Minecraft 版本")
        launcher.configure_root(args.minecraft_root)
        args.scene = "startup"
        return run(args, dict(host=host, peer=peer), [])
    if args.list or not args.scene:
        for key, scene in scenes.items():
            print(key, scene["title"], scene["host"], "↔", scene["peer"])
            for case in cases.values():
                if key in case["scenes"]:
                    print("   ", case["id"], case["status"], case["trigger"])
        return 0
    selected = [c for c in cases.values() if args.scene in c["scenes"] and (not args.cases or c["id"] in args.cases)]
    if not selected or (args.cases and set(args.cases) != {c["id"] for c in selected}):
        parser.error("用例不适用于该场景")
    if not any(c["status"] == "未经实机验证" for c in selected):
        parser.error("所选用例均为待实现，未启动游戏")
    if os.name != "nt" or not sys.stdin.isatty():
        parser.error("请在 Windows 交互式终端中手动运行")
    launcher.configure_root(args.minecraft_root)
    return run(args, scenes[args.scene], selected)


if __name__ == "__main__":
    raise SystemExit(main())
