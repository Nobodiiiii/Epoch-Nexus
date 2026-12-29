"""Test two actual modern renderer builds in invisible OpenGL contexts."""
import argparse
from itertools import permutations
import os
from pathlib import Path
import socket
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
MODULES = {"1.20.1": "forge120", "1.21.1": "neoforge1211"}


def run_pair(host, guest, args):
    name = f"{host}-{guest}"
    print(f"Offscreen paired renderer {name}", flush=True)
    out = ROOT / "build/paired-render" / name
    with socket.socket() as reserve:
        reserve.bind(("127.0.0.1", 0))
        port = reserve.getsockname()[1]
    jobs = []
    try:
        for role, version in (("host", host), ("guest", guest)):
            home = out / role
            home.mkdir(exist_ok=True, parents=True)
            build = ROOT / MODULES[version] / "build"
            java = args.java21 if version == "1.21.1" else args.java17
            cp = (ROOT / f"build/terrain-audit/{version}.classpath").read_text(encoding="utf-8").strip()
            cmd = [str(java.resolve() / "bin/java.exe"), "-ea", "-Dfile.encoding=UTF-8",
                   "--enable-native-access=ALL-UNNAMED", f"-Dnexus.hubPort={port}",
                   f"-Dlog4j2.configurationFile={(ROOT / 'src/audit/legacy-loaders/log4j2.xml').as_uri()}",
                   f"-Dnexus.audit.trace={str(args.trace).lower()}",
                   f"-Dnexus.audit.workPercent={args.work_percent}", f"-Dnexus.audit.seconds={args.seconds}",
                   f"-Dnexus.audit.linkWidth={args.width}", f"-Dnexus.audit.pace={str(args.pace).lower()}",
                   f"-Dorg.lwjgl.system.SharedLibraryExtractPath={home / 'natives'}"]
            if (build / "zone-audit-natives").is_dir():
                cmd.append(f"-Dorg.lwjgl.librarypath={build / 'zone-audit-natives'}")
            cmd += ["-cp", cp + os.pathsep + str(args.bridge.resolve()),
                    "com.nobodiiiii.nexus.ZonePairLinkTest", str(home), role, version]
            log = home / "probe.log"
            with log.open("wb") as report:
                jobs.append((subprocess.Popen(cmd, cwd=home, stdout=report, stderr=subprocess.STDOUT,
                                              creationflags=subprocess.CREATE_NO_WINDOW), log))
        end = time.monotonic() + (80 if args.pace else 50)
        while any(job.poll() is None for job, _ in jobs):
            if any(job.returncode not in (None, 0) for job, _ in jobs) or time.monotonic() > end:
                raise RuntimeError(f"paired GL audit failed for {name}")
            time.sleep(.1)
    finally:
        # Stop both owned fixtures before waiting on either driver. A process
        # still cleaning up a device must not leave its peer running on failure.
        for job, _ in jobs:
            if job.poll() is None:
                job.terminate()
        for job, log in jobs:
            try:
                job.wait(timeout=12)
            except subprocess.TimeoutExpired:
                print(f"GL fixture {job.pid} is still releasing its context", flush=True)
            print(log.read_text(encoding="utf-8", errors="replace").strip(), flush=True)
    for (_, log), marker in zip(jobs, ("PASS cross-JVM paired translucent scenes=", "PASS supplier frames="), strict=True):
        output = log.read_text(encoding="utf-8", errors="replace")
        if "SKIP " in output:
            raise SystemExit(f"[SKIP] {name} hardware prerequisite unmet. Full validation incomplete.")
        if marker not in output:
            raise RuntimeError(f"Missing completion marker {marker} in {log}")
    if any(job.returncode for job, _ in jobs):
        raise RuntimeError(f"paired GL audit failed for {name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java17", type=Path, required=True)
    parser.add_argument("--java21", type=Path, required=True)
    parser.add_argument("--bridge", type=Path, default=ROOT / "build/native/gpu-bridge/package")
    parser.add_argument("--width", type=int, choices=(160, 1280, 1920, 2560, 3840), default=160)
    parser.add_argument("--quick", action="store_true")
    parser.add_argument("--pair", nargs=2, choices=MODULES, metavar=("HOST", "GUEST"))
    parser.add_argument("--trace", action="store_true", help="Record each scene and the current GPU transport status")
    parser.add_argument("--pace", action="store_true", help="Also simulate 60/60, 120/120 and 165/30 Hz timing")
    parser.add_argument("--work-percent", type=int, default=90, help="Synthetic supplier work as a percentage of its frame period")
    parser.add_argument("--seconds", type=int, default=1, help="Sampling interval per timing scenario")
    args = parser.parse_args()
    if not (0 <= args.work_percent <= 100 and 1 <= args.seconds <= 12):
        parser.error("Use 0..100 for --work-percent and 1..12 for --seconds")
    versions = list(MODULES)
    if args.pair and (args.pair[0]==args.pair[1] or any(version not in versions for version in args.pair)):
        parser.error("Choose distinct versions and supply --java21 for 1.21.1")
    for host, guest in ([args.pair] if args.pair else permutations(versions, 2)):
        run_pair(host, guest, args)
        if args.quick:
            break


if __name__ == "__main__":
    main()
