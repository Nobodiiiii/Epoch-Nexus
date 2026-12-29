"""Run both installed Forge profiles on a private desktop using test-only Forge fixtures."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import runpy
import shutil
import socket
import sys
import time
import traceback
import uuid
from zipfile import ZipFile

from job import game_job

PROJECT = Path(__file__).resolve().parents[2]
NEXUS_VERSION = (PROJECT / "VERSION").read_text(encoding="utf-8").strip()
MAIN, SPECIAL = "1.20.1", "1.18.2"
VIEWPORT = (3840, 2001)


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def record(path, value):
    stage = path.with_suffix(".tmp")
    stage.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")
    deadline = time.monotonic() + 2
    while True:
        try:
            stage.replace(path)
            return
        except PermissionError as error:
            # A JVM may have the previous request open while this replacement is attempted.
            if getattr(error, "winerror", None) not in (5, 32, 33) or time.monotonic() >= deadline:
                raise
            time.sleep(0.02)


def wait(label, predicate, seconds, processes=(), check=lambda: None, quiet=False):
    if not quiet:
        print(f"[验证] {label}", flush=True)
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        check()
        for process in processes:
            if process.poll() is not None:
                raise RuntimeError(f"{label}：进程 {process.pid} 已退出，退出码 {process.poll()}")
        result = predicate()
        if result:
            return result
        time.sleep(0.2)
    raise TimeoutError(f"{label}：{seconds} 秒内未达到预期状态")


def allowed(entry):
    if "rules" not in entry:
        return True
    result = False
    for rule in entry["rules"]:
        target = rule.get("os", {})
        if target.get("name", "windows") != "windows" or target.get("arch", "x86_64") not in ("x86_64", "amd64"):
            continue
        if rule.get("features") or ("version" in target and not re.search(
                target["version"], ".".join(map(str, sys.getwindowsversion().platform_version)))):
            continue
        result = rule["action"] == "allow"
    return result


def library_paths(profile, libraries, natives):
    for library in profile["libraries"]:
        name = library["name"]
        if not allowed(library) or ("natives-" in name and not name.endswith("natives-windows")):
            continue
        downloads = library.get("downloads", {})
        artifact = downloads.get("artifact", {})
        classifiers = downloads.get("classifiers", {})
        classifier = library.get("natives", {}).get("windows")
        if artifact and artifact.get("size") != 22:
            yield libraries / artifact["path"]
        elif not classifier or not classifiers:
            group, module, version, *flavor = name.split(":")
            yield libraries / group.replace(".", "/") / module / version / ("-".join([module, version, *flavor]) + ".jar")
        if classifier:
            archive_path = libraries / classifiers[classifier.replace("$" + "{arch}", "64")]["path"]
            with ZipFile(archive_path) as archive:
                for entry in archive.namelist():
                    if entry.lower().endswith(".dll"):
                        (natives / Path(entry).name).write_bytes(archive.read(entry))


def expand(items, values):
    result = []
    for item in items:
        if isinstance(item, dict):
            if not allowed(item):
                continue
            item = item["value"]
        for arg in item if isinstance(item, list) else (item,):
            result.append(re.sub(r"\$\{([^}]+)\}", lambda match: values[match[1]], arg))
    return result


def prepare(case, java_home, reference, port):
    import _winapi

    installed = PROJECT / ".minecraft"
    sandbox = case / ".minecraft"
    sandbox.mkdir()
    (sandbox / ".nexus-real-zone-fixture").touch()
    for name in ("assets", "libraries"):
        _winapi.CreateJunction(str(installed / name), str(sandbox / name))
    username = "NexusPlayer"
    player = uuid.UUID(bytes=hashlib.md5(("OfflinePlayer:" + username).encode()).digest(), version=3)
    launches = {}
    for version in (MAIN, SPECIAL):
        label = version + "-Forge"
        source = installed / "versions" / label
        profile = read(source / (label + ".json"))
        if profile.get("inheritsFrom"):
            raise ValueError("Use a resolved local Forge profile with its complete library list")
        game = sandbox / "versions" / label
        (game / "mods").mkdir(parents=True)
        natives = game / "natives"
        natives.mkdir()
        jar = shutil.copy2(source / (label + ".jar"), game)
        mod = PROJECT / ("forge120" if version == MAIN else "forge118") / "build/libs/real-zone-test" / f"epoch_nexus-{version}-{NEXUS_VERSION}.jar"
        with ZipFile(mod) as archive:
            if "com/nobodiiiii/nexus/RealZoneFixture.class" not in archive.namelist():
                raise ValueError(f"Missing test fixture in {mod}")
        shutil.copy2(mod, game / "mods")
        (game / "options.txt").write_text("fullscreen:false\npauseOnLostFocus:false\nrenderDistance:4\nsimulationDistance:5\n"
                                         "soundCategory_master:0.0\nonboardAccessibility:false\nenableVsync:false\nmaxFps:60\nguiScale:4\n",
                                         encoding="utf-8")
        (sandbox / "nexus/fixture" / version).mkdir(parents=True)
        libs = sandbox / "libraries"
        classpath = list(library_paths(profile, libs, natives)) + [Path(jar)]
        for entry in classpath:
            if not entry.is_file():
                raise FileNotFoundError(entry)
        values = dict(auth_player_name=username, version_name=label, game_directory=str(game),
                      assets_root=str(sandbox / "assets"), assets_index_name=profile["assetIndex"]["id"],
                      auth_uuid=player.hex, auth_access_token="0", clientid="", auth_xuid="",
                      user_type="legacy", version_type="NexusFixture", natives_directory=str(natives),
                      launcher_name="NexusFixture", launcher_version=NEXUS_VERSION,
                      classpath=os.pathsep.join(map(str, classpath)), classpath_separator=os.pathsep,
                      library_directory=str(libs), primary_jar_name=Path(jar).name, user_properties="{}")
        argv = [str(java_home / "bin/java.exe"), "-Xms384M", "-Xmx2G", f"-Dnexus.hubPort={port}",
                f"-Djava.io.tmpdir={natives}", f"-Dorg.lwjgl.system.SharedLibraryExtractPath={natives}"]
        argv.append(f"-XX:ErrorFile={case / (version + '-hs_err_pid%p.log')}")
        argv += expand(profile["arguments"]["jvm"], values)
        width, height = ("3840", "2001") if version == MAIN else ("960", "540")
        argv += [profile["mainClass"], *expand(profile["arguments"]["game"], values), "--width", width, "--height", height]
        launches[version] = argv, game, case / (version + "-console.log")
    game = launches[MAIN][1]
    sys.path.insert(0, str(reference))
    try:
        runpy.run_path(str(reference / "save_format.py"))["create"](MAIN, game, "NexusFixture", username=username, bounded=False)
    finally:
        sys.path.pop(0)
    (game / "saves/NexusFixture/.nexus-real-zone-fixture").touch()
    return sandbox, launches, dict(os.environ, NEXUS_REAL_ZONE_TEST_ROOT=str(sandbox))


class Exercise:
    def __init__(self, sandbox, job, report, path, manual_timeout):
        self.sandbox, self.job, self.report, self.path = sandbox, job, report, path
        self.clients = list(job.processes)
        self.failures = []
        self.manual_timeout = manual_timeout

    def call(self, version, action, seconds=50, quiet=False, **args):
        folder = self.sandbox / "nexus/fixture" / version
        identity = str(uuid.uuid4())
        record(folder / "request.json", dict(id=identity, action=action, **args))
        reply = folder / (identity + ".json")
        wait(f"{version} {action}", reply.is_file, seconds, self.clients, self.job.check, quiet)
        answer = read(reply)
        if "error" in answer:
            raise RuntimeError(f"{version} {action}: {answer['error']}")
        return answer

    def save(self, key, data):
        self.report[key] = data
        record(self.path, self.report)
        return data

    def expect(self, label, version, predicate, operation="sample", seconds=16, **args):
        last = None

        def probe():
            nonlocal last
            last = self.call(version, operation, seconds=8, quiet=True, **args)
            return last if predicate(last) else None

        try:
            return self.save(label, wait(label, probe, seconds, self.clients, self.job.check))
        except TimeoutError as error:
            raise TimeoutError(f"{error}，最后状态 {last}") from error

    def position(self, version, x, yaw, y=64, pitch=15, z=9.5):
        self.call(version, "position", x=x, y=y, z=z, yaw=yaw, pitch=pitch)
        return self.expect(f"position-{version}-{x}", version,
                           lambda p: abs(p["x"] - x) < .05 and abs(p["z"] - z) < .05
                           and abs(p["yaw"] - yaw) < 1)

    @staticmethod
    def peer(version):
        return SPECIAL if version == MAIN else MAIN

    def instruct(self, label, owner, message):
        self.save("manualStep", {"label": label, "instance": owner, "instruction": message})
        self.call(owner, "instruction", quiet=True, text=message)
        print(f"[真实操作] {message}", flush=True)

    def check(self, data, label, condition):
        if not condition:
            self.failures.append(label)
            self.save("assertionFailures", self.failures)
            print(f"[断言失败] {label}", flush=True)
        return data

    def pair(self, label, owner, foreground=True, parked=False):
        peer = self.peer(owner)
        last = {}

        def probe():
            front = self.call(owner, "geometry", quiet=True)
            rear = self.call(peer, "geometry", quiet=True)
            last.update({owner: front, peer: rear})
            if not (front["authority"] and not rear["authority"] and front["epoch"] == rear["epoch"]
                    and front.get("zoneEndpointRole") == "ACTIVE" and rear.get("zoneEndpointRole") == "PEER"
                    and front["visible"] and rear["visible"] == (not parked)
                    and not front["iconic"] and not rear["iconic"]
                    and (not parked or not rear["foreground"] and not rear["focused"])
                    and front["rect"] == rear["rect"]
                    and (front["width"], front["height"]) == (rear["width"], rear["height"]) == VIEWPORT):
                return None
            if foreground and not (front["foreground"] and front["focused"] and not rear["foreground"]):
                return None
            return {owner: front, peer: rear}

        try:
            return self.save(label, wait(label, probe, self.manual_timeout if foreground else 45,
                                         self.clients, self.job.check))
        except TimeoutError:
            self.save(label + "-lastObserved", last)
            raise

    def mode(self, label, owner, mode):
        self.call(owner, "text", text=f"/gamemode {mode}")
        return self.expect(label, owner, lambda p: p["writable"] and p["mode"] == mode)

    def native_actions(self, owner):
        label = "native-" + owner
        x = 3 if owner == MAIN else -3
        chest_x = 5 if owner == MAIN else -5
        self.position(owner, x + .5, 0)
        self.mode(label + "-survival", owner, "survival")
        self.call(owner, "inventory")
        self.expect(label + "-inventory", owner, lambda s: s["screen"] == "InventoryScreen"
                    and s["reading"] == s["writing"] == 0, "screen")
        self.call(owner, "closeLocalScreen")
        self.mode(label + "-creative", owner, "creative")
        self.call(owner, "slot", slot=1)
        self.expect(label + "-hotbar", owner, lambda p: p["selected"] == 1)
        self.call(owner, "slot", slot=0)
        floor = dict(x=x, y=63, z=10)
        placed = dict(floor, y=64)
        assert self.call(owner, "use", **floor)["consumed"]
        self.expect(label + "-placed", owner, lambda b: b["block"] == "minecraft:cobblestone", "block", **placed)
        assert self.call(owner, "break", **placed)["accepted"]
        self.expect(label + "-broken", owner, lambda b: b["block"] == "minecraft:air", "block", **placed)
        lever = dict(x=x, y=64, z=8)
        before = self.call(owner, "block", **lever)
        assert self.call(owner, "use", **lever)["consumed"]
        self.expect(label + "-lever", owner, lambda b: b.get("powered") is not before["powered"], "block", **lever)
        chat = f"fixture-{owner}"
        self.call(owner, "text", text=chat)
        self.expect(label + "-chat", owner, lambda p: p["lastChat"] == chat)
        assert self.call(self.peer(owner), "sample")["lastChat"] != chat
        self.call(owner, "inventory")
        self.expect(label + "-creativeInventory", owner, lambda s: s["screen"] == "CreativeModeInventoryScreen"
                    and s["reading"] == s["writing"] == 0, "screen")
        self.call(owner, "closeLocalScreen")
        self.position(owner, chest_x + .5, 0)
        assert self.call(owner, "use", x=chest_x, y=64, z=11)["consumed"]
        self.expect(label + "-chest", owner, lambda s: s["screen"] == "ContainerScreen"
                    and s["reading"] == s["writing"] == 0, "screen", slot=0)
        self.call(owner, "closeLocalScreen")
        self.expect(label + "-localPlay", owner, lambda s: not s["screen"] and s["route"] == "LOCAL_PLAY", "screen")

    def native_controls(self, owner):
        label = "native-" + owner
        visits = self.call(owner, "screen")["modeSwitchVisits"]
        self.instruct(label + "-F3F4", owner, f"{owner}：按住 F3，按 F4 选生存模式，再松开 F3。")
        self.expect(label + "-nativeSwitcher", owner, lambda s: s["modeSwitchVisits"] > visits,
                    "screen", seconds=self.manual_timeout)
        self.expect(label + "-nativeSurvival", owner, lambda s: s["mode"] == "survival", seconds=12)

        self.position(owner, -6 if owner == SPECIAL else 6, 0, z=9.5)
        self.call(owner, "armMovement")
        self.instruct(label + "-jump", owner, f"{owner}：原地按一次空格跳跃。")
        self.expect(label + "-jump", owner, lambda p: any(t["y"] > 64.15 and t["foreground"] for t in p["ticks"]),
                    "movement", seconds=self.manual_timeout)

    def cross_click(self, owner, target, label, action, z):
        peer = self.peer(owner)
        x = 1.65 if owner == MAIN else -1.65
        dx = target["x"] + .5 - x
        yaw = 90 if dx < 0 else -90
        height = .35 if action == "lever" else .5
        pitch = math.degrees(math.atan2(65.62 - target["y"] - height, abs(dx)))
        self.position(owner, x, yaw, pitch=pitch, z=z)
        self.expect(label + "-aim", owner, lambda s: s.get("zoneCrosshairPeer") ==
                    f'{target["x"]}, {target["y"]}, {target["z"]}', "metrics")
        before = self.call(peer, "block", **target)
        if action == "lever":
            self.instruct(label, owner, "准星已对准对侧拉杆。请右键一次并松开，保持镜头位置。")
            self.expect(label + "-changed", peer, lambda b: b.get("powered") is not before["powered"],
                        "block", seconds=self.manual_timeout, **target)
        elif action == "break":
            self.instruct(label, owner, "准星已对准对侧泥土。请左键破坏一次并松开，保持镜头位置。")
            self.expect(label + "-broken", peer, lambda b: b["block"] == "minecraft:air",
                        "block", seconds=self.manual_timeout, **target)
        else:
            raise ValueError(action)
        self.expect(label + "-returned", owner, lambda s: s["phase"] == "PLAY" and not s["reading"], "screen", seconds=8)
        self.expect(label + "-inventory", owner, lambda p: not p["inventoryLocked"] and p["diamonds"] == 17)

    def remote_chest(self, owner):
        peer = self.peer(owner)
        label = "remoteChest-" + owner
        target = dict(x=-1 if owner == MAIN else 0, y=64, z=11)
        x = 1.65 if owner == MAIN else -1.65
        yaw = 90 if owner == MAIN else -90
        pitch = math.degrees(math.atan2(65.62 - 64.45, abs(target["x"] + .5 - x)))
        self.call(owner, "slot", slot=2)
        start = self.expect(label + "-held", owner, lambda p: p["heldItem"] == "minecraft:chest" and p["mode"] == "creative")
        self.position(owner, x, yaw, pitch=pitch, z=11.5)
        self.expect(label + "-aim", owner, lambda s: s.get("zoneCrosshairPeer") ==
                    f'{target["x"]}, {target["y"]}, {target["z"]}', "metrics")
        before = self.call(peer, "block", **target)
        opens = self.call(peer, "metrics").get("zoneCrossMenuOpens", 0)
        chests = {v: self.call(v, "chests")["chests"] for v in (MAIN, SPECIAL)}
        self.instruct(label, owner, "手持箱子已对准对侧箱子。按住右键打开，先不要松开。")
        screen = self.expect(label + "-peer", peer, lambda s: s["screen"] == "ContainerScreen" and s["writing"] > 0,
                             "screen", seconds=self.manual_timeout, slot=0)
        pose = self.expect(label + "-front", owner, lambda s: s["route"] == "REMOTE_UI" and s["reading"] == screen["writing"]
                    and not s["screen"] and s["uiPresented"] and s["uiRevision"] == screen["writing"]
                    and s["uiGeometryEpoch"] == s["geometryEpoch"] == screen["geometryEpoch"] > 0
                    and s["uiBackend"] == "EXT", "screen")
        ui = self.save(label + "-pixels", self.call(owner, "renderProbe", kind="ui", count=12, foreground=True))
        assert (ui["width"], ui["height"]) == VIEWPORT and ui["count"] == 12 and ui["skippedSwaps"] == 0, ui
        assert all(f["litPixels"] > 256 * 192 * .85 for f in ui["frames"]), ui
        self.instruct(label + "-take", owner, "保持右键，Shift+左键取走箱子左上角整组。")
        self.expect(label + "-debited", peer, lambda b: b["slot0"] == 0,
                    "block", seconds=self.manual_timeout, **target)
        self.instruct(label + "-close", owner, "松开右键，按 ESC 关闭。放开鼠标，保持原视角。")
        self.expect(label + "-peerClosed", peer, lambda s: not s["screen"] and s["writing"] == 0,
                    "screen", seconds=self.manual_timeout)
        closed = self.expect(label + "-closed", owner, lambda s: s["phase"] == "PLAY" and s["reading"] == 0
                             and not s["useDown"] and s["mouseGrabbed"], "screen")
        material = "emeralds" if owner == MAIN else "goldNuggets"
        self.expect(label + "-credit", owner, lambda p: not p["inventoryLocked"]
                    and p[material] == start[material] + before["slot0"])
        time.sleep(.45)
        end = self.call(owner, "screen")
        new_chests = {v: self.call(v, "chests")["chests"] for v in (MAIN, SPECIAL)}
        new_opens = self.call(peer, "metrics").get("zoneCrossMenuOpens", 0)
        delta = [end[axis] - pose[axis] for axis in ("yaw", "pitch", "cameraYaw", "cameraPitch")]
        result = self.save(label + "-fence", {"poseDelta": delta, "opens": new_opens - opens,
                            "before": chests, "after": new_chests, "closed": closed, "settled": end,
                            "inventoryCredit": before["slot0"], "creditTo": owner, "material": material})
        assert new_opens - opens == 1 and chests == new_chests and not any(delta) and end["reading"] == 0, result

    def screen_actions(self, owner):
        self.mode(f"crossCreative-{owner}", owner, "creative")
        bx = -1 if owner == MAIN else 0
        for kind, z in (("lever", 7), ("break", 9)):
            self.cross_click(owner, dict(x=bx, y=64, z=z), f"{kind}-{owner}", kind, z + .5)
        self.remote_chest(owner)

    def idle(self, owner):
        # The exterior is visible from almost every long frustum inside a narrow test zone.
        # A local test render distance of 4 leaves the exterior owner the far-side idle witness.
        self.position(owner, 49.5, -90, z=9.5)
        for side in (MAIN, SPECIAL):
            self.expect(f"idleEntered-{side}", side, lambda s: s.get("zoneRenderMode") == "IDLE_FAR", "metrics")
        time.sleep(1)
        for side in (MAIN, SPECIAL):
            counters = self.save(f"idle-{side}", self.call(side, "metrics", mode="IDLE_FAR"))
            assert all(counters[k] == 0 for k in ("zoneIdleSharedBytes", "zoneIdleComposites", "zoneIdleHiddenWorldDraws")), counters
        self.pair("distantPeerHidden", owner, foreground=False, parked=True)

    def render_probe(self, label, owner, kind, mode="", motion=False, foreground=True):
        args = dict(kind=kind, count=120 if kind == "timing" else 72, foreground=foreground, motion=motion)
        if mode:
            args["mode"] = mode
            self.expect(label + "-mode", owner, lambda s: s.get("zoneRenderMode") == mode, "metrics")
        measured = self.save(label, self.call(owner, "renderProbe", seconds=24, **args))
        self.check(measured, label + "-frame-integrity",
                   (measured["width"], measured["height"]) == VIEWPORT and measured["count"] == args["count"]
                   and measured["skippedSwaps"] == measured["modeChanges"] == 0)
        if motion:
            self.check(measured, label + "-motion", measured["yawRange"] > .5 and measured["deltaZ"] > .1)
        return measured

    def scenes(self, owner, foreground):
        special = owner == SPECIAL
        yaw, x = (-90, -3.5) if special else (90, 3.5)
        peer = self.peer(owner)
        label = ("inside" if special else "outside") + ("-focused" if foreground else "-hidden-buffer")
        if not special:
            self.position(owner, x, -90, pitch=18, z=9.5)
            self.pair(label + "-prewarmAligned", owner, foreground=foreground)
            self.frame_pacing(label + "-prewarmTiming", owner, "PREWARM_NEAR", foreground)
        else:
            # Look into the owned cave and verify local native entities independently of the donor.
            self.position(owner, -2.2, 90, y=-48, pitch=10)
            self.call(owner, "mob", present=True, x=-4.8, y=-48, z=9.5)
            try:
                self.frame_pacing(label + "-nativeCaveTiming", owner, "", foreground)
                cave = self.render_probe(label + "-nativeCave", owner, "entity", motion=True, foreground=foreground)
                self.check(cave, label + "-nativeCave-pixels", bool(cave["frames"]) and all(
                    f["entityPixels"] >= 20 and f["whiteHoles"] == 0 and f["litPixels"] > 44000 for f in cave["frames"]))
            finally:
                if all(process.poll() is None for process in self.clients):
                    self.call(owner, "mob", present=False)

        self.position(owner, x, yaw, pitch=9, z=9.5)
        self.call(peer, "mob", present=True, x=2.35 if special else -2.35, y=64, z=9.5)
        try:
            self.expect(label + "-donorReady", owner, lambda f: f.get("zonePresentedBackend") == "EXT", "metrics")
            entity = self.render_probe(label + "-peerEntity", owner, "entity", "ACTIVE_HYBRID", motion=True, foreground=foreground)
            self.check(entity, label + "-entity-pixels", bool(entity["frames"]) and all(
                f["backend"] == "EXT" and f["entityPixels"] >= 20 and f["whiteHoles"] == 0 for f in entity["frames"]))
            lag = [f["sample"] - f["donor"] for f in entity["frames"]
                   if f["sample"] is not None and f["donor"] is not None]
            self.save(label + "-cameraLag", {"samples": lag, "max": max(lag, default=None)})
            self.check(lag, label + "-camera-lag", len(lag) == len(entity["frames"]) and bool(lag)
                       and min(lag) >= 0 and max(lag) <= 3 and all(
                           a["sample"] < b["sample"] and a["donor"] <= b["donor"]
                           for a, b in zip(entity["frames"], entity["frames"][1:])))
        finally:
            if all(process.poll() is None for process in self.clients):
                self.call(peer, "mob", present=False)

        self.position(owner, x, yaw, pitch=48, z=19 if special else 3)
        ground = self.render_probe(label + "-ground", owner, "specialGround" if special else "mainGround",
                                   "ACTIVE_HYBRID", motion=True, foreground=foreground)
        self.check(ground, label + "-ground-pixels", bool(ground["frames"]) and all(
            f["surfacePixels"] == 64 and f["foreignSurfacePixels"] == 0 for f in ground["frames"]) and any(
            f["undergroundPixels"] >= 30 and f["backend"] == "EXT" for f in ground["frames"]))
        self.position(owner, x, yaw, pitch=18, z=9.5)
        return self.frame_pacing(label + "-hybridTiming", owner, "ACTIVE_HYBRID", foreground)

    def frame_pacing(self, label, owner, mode, foreground):
        profile = self.render_probe(label, owner, "timing", mode, foreground=foreground)
        return self.check(profile, label + "-frame-pacing",
                          0 < profile["p50FrameMs"] <= 20 and 0 < profile["p95FrameMs"] <= 26)

    def cross(self, label, owner, epoch):
        destination = self.peer(owner)
        sign = 1 if owner == MAIN else -1
        before = self.position(owner, sign * 2.6, sign * 90, pitch=0, z=13.5)
        for side in (owner, destination):
            self.call(side, "armMovement")
        self.instruct(label, owner, f"{owner} → {destination}：按住 W 和左 Ctrl，越界后再跑约两格，然后松开。")
        next_owner = self.expect(label + "-owner", MAIN,
                                 lambda p: p["epoch"] == epoch + 1 and (p["scope"] == "main") == (destination == MAIN),
                                 "owner", seconds=self.manual_timeout)
        self.pair(label + "-windows", destination)
        after = self.expect(label + "-continued", destination, lambda p: p["writable"] and p["x"] * sign < -1.15
                            and p["epoch"] == next_owner["epoch"], seconds=12)
        self.expect(label + "-released", destination,
                    lambda p: p["ticks"] and p["ticks"][-1]["epoch"] == next_owner["epoch"] and not p["ticks"][-1]["forward"],
                    "movement", seconds=12)
        assert after["diamonds"] == before["diamonds"] == 17 and after["selected"] == before["selected"], (before, after)
        assert abs(after["yaw"] - before["yaw"]) < 2 and abs(after["z"] - before["z"]) < .25, (before, after)
        old = self.call(owner, "movement")["ticks"]
        new = self.call(destination, "movement")["ticks"]
        old_held = [p for p in old if p["epoch"] == epoch and p["foreground"] and p["forward"]]
        new_front = [p for p in new if p["epoch"] == next_owner["epoch"] and p["foreground"] and p["active"]]
        evidence = self.save(label + "-heldW", {"source": old_held, "destination": new_front})
        self.check(evidence, label + "-held-through-focus", len(old_held) >= 2 and old_held[-1]["sprinting"]
                   and len(new_front) >= 3 and new_front[0]["forward"] and new_front[1]["forward"]
                   and any(t["sprinting"] for t in new_front[:3]))
        self.check(evidence, label + "-visible-window-pair", all(p["visible"] and not p["iconic"] for p in old + new))
        main = self.expect(label + "-committed", MAIN, lambda t: "inputApplied" in t, "timeline", epoch=next_owner["epoch"])
        target = self.expect(label + "-firstFrame", destination, lambda t: "displayed" in t, "timeline", epoch=next_owner["epoch"])
        clocks = main["detected"], main["committed"], main["inputApplied"], target["displayed"]
        frequency = clocks[0]["frequency"]
        assert all(c["frequency"] == frequency and c["calibrationNanos"] < 1000000 for c in clocks), clocks
        committed, applied, first = ((c["qpc"] - clocks[0]["qpc"]) * 1000 / frequency for c in clocks[1:])
        self.save(label + "-timeline", {"crossingId": main["crossingId"], "prepared": main["prepared"],
                  "commitMs": committed, "inputMs": applied, "foregroundFrameMs": first,
                  "frameLane": target["frameLane"], "clock": "WINDOWS_QPC", "epoch": next_owner["epoch"]})
        self.check(main, label + "-timeline-order", 0 <= committed <= min(first, applied))
        return next_owner["epoch"]

    def stop(self):
        self.clients.clear()
        failures = {}
        for version, process in reversed(tuple(zip((MAIN, SPECIAL), self.job.processes))):
            if process.poll() is not None:
                continue
            try:
                self.call(version, "stop", seconds=12)
                wait(f"{version} 进程退出", lambda: process.poll() is not None, 45, check=self.job.check)
            except Exception:
                failures[version] = traceback.format_exc()
        codes = self.save("exitCodes", {side: p.poll() for side, p in zip((MAIN, SPECIAL), self.job.processes)})
        if failures:
            raise RuntimeError(f"双端退出失败：{failures}")
        return codes

    def run(self):
        self.save("mainTitle", self.call(MAIN, "visibility", seconds=150, visible=1, title=True, projection=False))
        self.save("specialTitle", self.call(SPECIAL, "visibility", seconds=150, visible=1, title=True, projection=False))
        self.call(MAIN, "open")
        setup = self.save("mainSetup", self.call(MAIN, "setup", seconds=150))
        assert setup["cheats"], setup
        self.save("discovered", self.call(MAIN, "guiOnline"))
        self.save("created", self.call(MAIN, "guiCreate", seconds=180))
        self.save("added", self.call(MAIN, "guiAdd", seconds=100))
        self.pair("initialAligned4k", MAIN, foreground=False)
        self.idle(MAIN)
        self.scenes(MAIN, foreground=False)
        self.native_actions(MAIN)

        self.instruct("enterDesktop", MAIN, "请点击工作桌面的 Epoch Nexus 时区验证托盘图标。进入后点击游戏一次获得焦点，等画面提示。")
        self.pair("exteriorForeground", MAIN)
        self.native_controls(MAIN)
        exterior = self.scenes(MAIN, foreground=True)
        self.screen_actions(MAIN)
        self.mode("mainCrossSurvival", MAIN, "survival")
        initial = self.call(MAIN, "owner")
        epoch = self.cross("enterFirst", MAIN, initial["epoch"])
        restored = self.call(SPECIAL, "sample")
        assert restored["item"] == "epoch_nexus:unavailable_item" and restored["storedId"] == "minecraft:cherry_sapling", restored
        self.native_actions(SPECIAL)
        self.native_controls(SPECIAL)
        interior = self.scenes(SPECIAL, foreground=True)
        self.check(interior, "symmetric-active-pacing", min(exterior["p95FrameMs"], interior["p95FrameMs"]) > 0
                   and max(exterior["p95FrameMs"], interior["p95FrameMs"]) <= 1.5 * min(
                       exterior["p95FrameMs"], interior["p95FrameMs"]))
        self.screen_actions(SPECIAL)
        self.mode("specialCrossSurvival", SPECIAL, "survival")
        epoch = self.cross("returnFirst", SPECIAL, epoch)
        restored = self.call(MAIN, "sample")
        assert restored["item"] == "minecraft:cherry_sapling" and restored["itemCount"] == 3, restored
        epoch = self.cross("enterSecond", MAIN, epoch)
        self.cross("returnSecond", SPECIAL, epoch)
        self.save("manualStep", None)
        if self.failures:
            raise AssertionError("；".join(self.failures))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--manual-timeout", type=int, default=180,
                        help="每个物理操作留给操作者的秒数")
    parser.add_argument("--epoch-reference", type=Path, default=PROJECT.parent / "Epoch/scripts")
    args = parser.parse_args()
    if os.name != "nt":
        parser.error("后台桌面夹具需要 Windows")
    case = PROJECT / "build/real-zone-test" / (time.strftime("symmetric-4k-%Y%m%d-%H%M%S-") + uuid.uuid4().hex[:6])
    case.mkdir(parents=True)
    path = case / "report.json"
    report = {"status": "running", "systemInputInjection": False, "hardwareInputByOperator": True}
    record(path, report)
    print(f"[验证] {path}", flush=True)
    try:
        with socket.socket() as reserve:
            reserve.bind(("127.0.0.1", 0))
            port = reserve.getsockname()[1]
        sandbox, launches, env = prepare(case, args.java_home, args.epoch_reference, port)
        report["port"] = port
        report["desktopIsolation"] = {}
        with game_job([launches[MAIN], launches[SPECIAL]], env, report["desktopIsolation"]) as job:
            clients = list(job.processes)
            report["clients"] = [p.pid for p in clients]
            report["initialJobProcesses"] = job.active()
            report["initialExitCodes"] = [p.poll() for p in clients]
            record(path, report)
            exercise = Exercise(sandbox, job, report, path, args.manual_timeout)
            try:
                exercise.run()
            finally:
                try:
                    exit_codes = exercise.stop()
                    wait("进程组清零", lambda: job.active() == 0, 20, check=job.check)
                    report["processesAfterExit"] = job.active()
                    if any(exit_codes.values()):
                        raise RuntimeError(f"游戏退出码异常 {exit_codes}")
                except Exception:
                    report["shutdownError"] = traceback.format_exc()
            if "shutdownError" in report:
                raise RuntimeError(report["shutdownError"])
        desktop = report["desktopIsolation"]
        assert desktop["trayReady"] and desktop["returnReady"] and desktop["mouseGuardReady"], desktop
        assert sorted(report["clients"]) == desktop["guardedProcessIds"] and desktop["processesAfterCleanup"] == 0, desktop
        assert desktop["desktopHandlesClosed"] and desktop["inputDesktopAfterCleanup"] == desktop["workDesktop"] == "Default", desktop
        report["status"] = "passed"
    except Exception:
        report["status"] = "failed"
        report["error"] = traceback.format_exc()
        raise
    finally:
        record(path, report)


if __name__ == "__main__":
    main()
