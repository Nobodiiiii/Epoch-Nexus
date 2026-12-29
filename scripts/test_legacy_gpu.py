"""Offscreen Java 8 Pbuffer, LWJGL 3 WGL and GLFW transport tests. Never starts Minecraft."""
import argparse
from pathlib import Path
import os
import socket
import subprocess
import tempfile
import time
import zipfile


ROOT = Path(__file__).resolve().parent.parent
AUDIT = ROOT / "src/audit/legacy-gpu"
GL2 = "2.9.4-nightly-20150209"
GL3 = "3.3.1"


def classpath(values):
    return os.pathsep.join(str(v) for v in values)


def compile_api(args, output, name, jars, sources):
    directory = output / name
    directory.mkdir(parents=True, exist_ok=True)
    subprocess.run([args.java8 / "bin/javac.exe", "-J-Duser.language=en", "-proc:none", "-encoding", "UTF-8",
                    "-d", directory, "-cp", classpath(jars), *sources], cwd=ROOT, check=True)
    return directory


def test_angelica_worker(args, out, sdl_classes, sdl, common, glfw):
    from audit_legacy_loaders import gtnh_jars, VERSION
    cache = args.loader_libs.resolve()
    java = args.java21.resolve() / "bin"
    deps = gtnh_jars(cache)
    deps += [cache / name for name in ("fastutil-8.5.18.jar", "joml-1.10.8.jar", "jopt-simple-5.0.4.jar",
                                       "gson-2.14.0.jar")]
    release = ROOT / "build/releases" / f"epoch_nexus-1.7.10-{VERSION}.jar"
    # Angelica's init config references the vanilla Tessellator type.
    game = ROOT / "forge1710/build/rfg/srg_merged_minecraft.jar"
    with tempfile.TemporaryDirectory(dir=out, prefix="angelica-") as tmp:
        paths = list(dict.fromkeys([tmp, sdl_classes, release, *deps, *(jar.resolve() for jar in sdl), game, common]))
        cp = classpath(paths)
        subprocess.run([java / "javac.exe", "-proc:none", "-d", tmp, "-cp", cp,
                        AUDIT / "gtnh/GtnhWorkerAudit.java"], check=True)
        cmd = [java / "java.exe", "-ea", "--enable-native-access=ALL-UNNAMED",
               f"-Dlog4j2.configurationFile={(AUDIT.parent / 'legacy-loaders/log4j2.xml').as_uri()}",
               "-cp", cp, "com.nobodiiiii.nexus.GtnhWorkerAudit"]
        # The fixture and the renderer must use the same GL cache, as in the actual game.
        fixture = Path(tmp) / "fixture.jar"
        with zipfile.ZipFile(fixture, "w") as archive:
            for entry in common.rglob("*.class"):
                archive.write(entry, entry.relative_to(common))
        sources = [jar for jar in deps if jar.name.startswith(("angelica-", "gtnhlib-"))]
        subprocess.run([*cmd, release, fixture, *sources], cwd=tmp, check=True, timeout=30)
        subprocess.run(cmd, cwd=tmp, check=True, timeout=30)
        legacy, modern = ("angelica", args.java21), ("glfw", args.java17)
        run_pairs([(legacy, modern), (modern, legacy)], out, {"angelica": paths, "glfw": glfw})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java8", type=Path, required=True)
    parser.add_argument("--java17", type=Path, required=True)
    parser.add_argument("--java21", type=Path)
    parser.add_argument("--java25", type=Path)
    parser.add_argument("--libraries", type=Path, default=ROOT / ".minecraft/libraries")
    parser.add_argument("--classes", type=Path, default=ROOT / "forge112/build/portable/classes8")
    parser.add_argument("--bridge", type=Path, default=ROOT / "build/native/gpu-bridge/package")
    parser.add_argument("--loader-libs", type=Path, help="Optional verified 3.4.1 GLFW and 3.4.3 SDL runtime libraries")
    parser.add_argument("--quick", action="store_true")
    args = parser.parse_args()
    out = ROOT / "build/native/gpu-bridge/legacy-fixture"
    out.mkdir(parents=True, exist_ok=True)
    libs = args.libraries / "org/lwjgl"
    native2 = out / "natives2"
    native2.mkdir(exist_ok=True)
    with zipfile.ZipFile(libs / f"lwjgl/lwjgl-platform/{GL2}/lwjgl-platform-{GL2}-natives-windows.jar") as z:
        for lib in ("lwjgl64.dll", "OpenAL64.dll"):
            if lib in z.namelist():
                binary = z.read(lib)
                if not (native2 / lib).exists() or (native2 / lib).read_bytes() != binary:
                    (native2 / lib).write_bytes(binary)
    gson = args.libraries / "com/google/code/gson/gson/2.8.0/gson-2.8.0.jar"
    jars2 = [libs / f"lwjgl/lwjgl/{GL2}/lwjgl-{GL2}.jar"]
    jars3 = [libs / f"{module}/{GL3}/{module}-{GL3}{suffix}.jar"
             for module in ("lwjgl", "lwjgl-glfw", "lwjgl-opengl") for suffix in ("", "-natives-windows")]
    base = [args.classes.resolve(), args.bridge.resolve(), gson.resolve()]
    forge = ROOT / "forge112/src/main/java/com/nobodiiiii/nexus"
    common = compile_api(args, out, "common", base + jars2, sorted((AUDIT / "common").glob("*.java")))
    binary2 = compile_api(args, out, "lwjgl2", base + jars2, [AUDIT / "lwjgl2/AuditDisplay.java",
                          forge / "ClassicGl.java", forge / "gpu/Lwjgl2Worker.java"])
    binary3 = compile_api(args, out, "lwjgl3", base + jars3, [AUDIT / "lwjgl3/AuditDisplay.java",
                          ROOT / "src/modern/java/com/nobodiiiii/nexus/gpu/GlfwWorker.java"])
    bindings = {"pbuffer": [binary2] + jars2, "glfw": [binary3] + jars3, "wgl": [binary3] + jars3}
    java21 = args.java21 or args.java17
    java25 = args.java25 or java21
    pairs = [(("pbuffer", args.java8), ("wgl", args.java17))]
    if not args.quick:
        pairs += [(("wgl", args.java17), ("pbuffer", args.java8)),
                  (("pbuffer", args.java8), ("glfw", args.java17)),
                  (("glfw", args.java17), ("pbuffer", args.java8)),
                  (("glfw", args.java17), ("wgl", args.java17))]
        if args.loader_libs:
            def loader_jars(version, window):
                return [args.loader_libs / f"{module}-{version}{suffix}.jar"
                        for module in ("lwjgl", "lwjgl-opengl", window)
                        for suffix in (("-unsafe", "-natives-windows") if version == "3.4.1" and module == "lwjgl"
                                       else ("", "-natives-windows"))]
            sdl = loader_jars("3.4.3", "lwjgl-sdl")
            sdl_classes = compile_api(args, out, "sdl", base + sdl, [AUDIT / "sdl/AuditDisplay.java"])
            if args.java21:
                test_angelica_worker(args, out, sdl_classes, sdl, common, [common] + base + bindings["glfw"])
            bindings["sdl"] = bindings["core"] = [sdl_classes] + sdl
            bindings["glfw336"] = [binary3] + loader_jars("3.3.6", "lwjgl-glfw")
            bindings["glfw341"] = [binary3] + loader_jars("3.4.1", "lwjgl-glfw")
            pairs += [(("pbuffer", args.java8), ("core", args.java17)),
                      (("glfw336", java21), ("pbuffer", args.java8)),
                      (("glfw341", java25), ("sdl", java25)),
                      (("sdl", java25), ("pbuffer", args.java8)),
                      (("core", java21), ("glfw", args.java17)),
                      (("sdl", java25), ("glfw336", java21))]
    paths = {api: [common] + base + jars for api, jars in bindings.items()}
    run_pairs(pairs, out, paths)
    run_pairs(pairs[:1], out, paths, busy_import=True)


def run_pairs(pairs, out, paths, busy_import=False):
    for host, guest in pairs:
        name = host[0] + "-" + guest[0] + ("-busy" if busy_import else "")
        with socket.socket() as reserve:
            reserve.bind(("127.0.0.1", 0))
            port = reserve.getsockname()[1]
        jobs = []
        failed = False
        try:
            for role, (renderer, jdk) in (("host", host), ("guest", guest)):
                legacy = renderer == "pbuffer"
                home = out / (name + "-" + role)
                home.mkdir(exist_ok=True)
                cp = paths[renderer]
                cmd = [str(jdk / "bin/java.exe"), "-ea", "-Dfile.encoding=UTF-8", "-Duser.language=en",
                       f"-Dnexus.hubPort={port}", "-cp", classpath(cp)]
                if busy_import:
                    cmd.insert(1, "-Dnexus.audit.busyImport=true")
                if legacy:
                    cmd.insert(1, f"-Dorg.lwjgl.librarypath={out / 'natives2'}")
                else:
                    if renderer != "wgl322":
                        cmd.insert(1, "--enable-native-access=ALL-UNNAMED")
                    cmd.insert(1, f"-Dorg.lwjgl.system.SharedLibraryExtractPath={home / 'natives'}")
                    if renderer == "angelica":
                        cmd.insert(1, f"-Dlog4j2.configurationFile={(AUDIT.parent / 'legacy-loaders/log4j2.xml').as_uri()}")
                cmd += ["com.nobodiiiii.nexus.LegacyGpuAudit", renderer, str(home), role, name]
                log = home / "probe.log"
                with log.open("wb") as report:
                    jobs.append((subprocess.Popen(cmd, cwd=ROOT, stdout=report, stderr=subprocess.STDOUT), log))
            until = time.monotonic() + 80
            while any(p.poll() is None for p, _ in jobs):
                if any(p.returncode not in (None, 0) for p, _ in jobs) or time.monotonic() > until:
                    failed = True
                    break
                time.sleep(.1)
        finally:
            for process, log in jobs:
                if process.poll() is None:
                    process.terminate()
                process.wait(timeout=8)
                print(log.read_text(encoding="utf-8", errors="replace").strip(), flush=True)
                if process.returncode:
                    failed = True
        if failed:
            raise RuntimeError("Legacy GPU audit failed in " + name)


if __name__ == "__main__":
    main()
