"""Run two packaged JARs in different VMs with the effective Gson of each profile. No game or launcher startup."""
from __future__ import annotations

import argparse
import csv
import hashlib
import itertools
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent
VERSION = (ROOT / "VERSION").read_text(encoding="utf-8").strip()


def profile(args, version, java, gson, loader="Forge"):
    jar = args.releases / f"epoch_nexus-{version}-{VERSION}.jar"
    library = args.libraries / f"com/google/code/gson/gson/{gson}/gson-{gson}.jar"
    return version, java / "bin/java.exe", (jar.resolve(strict=True), library.resolve(strict=True)), java == args.java21, loader


def verify_releases(fingerprints, *profiles):
    # A concurrent build can replace a jar in place while a child JVM is still
    # loading classes. Bind the entire run to the same set of release hashes.
    for version, _, (jar, _), _, _ in profiles:
        try:
            digest = hashlib.sha256(jar.read_bytes()).hexdigest()
        except OSError as error:
            raise RuntimeError(f"Cannot verify release for {version} during pair audit: {jar}") from error
        if jar not in fingerprints:
            fingerprints[jar] = digest
            print(f"PAIR INPUT {version} SHA-256={digest}", flush=True)
        elif fingerprints[jar] != digest:
            raise RuntimeError(f"Release changed during pair audit for {version}: {jar}. "
                               "Run the audit again after the build finishes.")


def run_pair(classes, work, a, b, samples=0, fingerprints=None):
    if fingerprints is None:
        fingerprints = {}
    verify_releases(fingerprints, a, b)
    with socket.socket() as temp:
        temp.bind(("127.0.0.1", 0))
        port = temp.getsockname()[1]
    processes = []
    with tempfile.TemporaryDirectory(prefix="nx-", dir=work) as folder:
        try:
            for role, current, other in (("host",a,b), ("guest",b,a)):
                version, java, cp, native_access, loader = current
                command = [java, "-ea", "-Dfile.encoding=UTF-8", "-Duser.language=en", f"-Dnexus.hubPort={port}"]
                if samples:
                    command.append(f"-Dnexus.pair.samples={samples}")
                if native_access:
                    command.append("--enable-native-access=ALL-UNNAMED")
                command.extend(["-cp", os.pathsep.join(map(str, (classes,*cp))), "ReleasePairAudit",
                                role, folder, version, other[0], loader, other[4]])
                log = Path(folder) / (role + ".log")
                with log.open("wb") as output:
                    processes.append((subprocess.Popen(command, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT), log))
            deadline = time.monotonic() + (195 if samples else 34)
            while True:
                # Poll both sides even when the host is still running. A short-circuit
                # 'any' would hide a failed guest until the host's entire timeout elapsed.
                states = [process.poll() for process, _ in processes]
                if None not in states or any(code not in (None, 0) for code in states) or time.monotonic() > deadline:
                    break
                time.sleep(.04)
        finally:
            for process, _ in processes:
                if process.poll() is None:
                    process.terminate()
                process.wait(timeout=10)
            verify_releases(fingerprints, a, b)
        if any(process.returncode for process,_ in processes):
            for _, log in processes:
                print(log.read_text(encoding="utf-8",errors="replace"))
            raise RuntimeError(f"Release pair failed {a[0]} -> {b[0]}")
        for role, profile_info in (("host", a), ("guest", b)):
            status = json.loads((Path(folder) / role / "control/status.json").read_text("utf-8"))
            runtime = status["runtime"]
            jar = profile_info[2][0]
            if (runtime["build"]["sha256"] != fingerprints[jar] or runtime["build"]["game"] != profile_info[0]
                    or not runtime["protocols"]["relay"] or any(h["executed"] for h in runtime["hooks"].values())):
                raise RuntimeError(f"Bad release identity or spurious game hook evidence in {jar.name}")
        if samples:
            digests = {p[0]: fingerprints[p[2][0]] for p in (a, b)}
            windows, services, renewals = {}, {}, {}
            for _, log in processes:
                for line in log.read_text(encoding="utf-8", errors="replace").splitlines():
                    if not line.startswith(("WINDOW ", "SERVICE ", "RECONNECT ")):
                        continue
                    category, version, *data = line.split()
                    values = dict(field.split("=", 1) for field in data if "=" in field)
                    if category == "RECONNECT":
                        if version in renewals or int(values["samples"]) != 32:
                            raise RuntimeError(f"Invalid reconnect sample for {version}")
                        renewals[version] = values
                        continue
                    key = (version, int(values["busy"]))
                    table = windows if category == "WINDOW" else services
                    if key in table:
                        raise RuntimeError(f"Duplicate {category} {key}")
                    table[key] = values
            rows = []
            for caller, owner in ((a[0], b[0]), (b[0], a[0])):
                for pattern in (0, 10, -10, 30):
                    values = windows[caller, pattern]
                    native = int(services[owner, pattern]["dispatchNs"])
                    calls = int(values["callsWithWarmup"])
                    if calls <= 0 or native <= 0 or int(values["samples"]) + int(values["refusal"]) != samples:
                        raise RuntimeError(f"Incomplete sample for {caller} -> {owner}")
                    row = dict(host=a[0], caller=caller, owner=owner, **values,
                               dispatchMeanUsWithWarmup=f"{native / calls / 1000:.4f}")
                    print("WINDOW", caller, "->", owner, *(f"{k}={v}" for k, v in row.items() if k not in ("host","caller","owner")), flush=True)
                    rows.append(dict(row, callerSha256=digests[caller], ownerSha256=digests[owner]))
            host, guest = renewals[a[0]], renewals[b[0]]
            renewal = dict(host=a[0], guest=b[0], samples=guest["samples"], authP95=guest["authP95"], authMax=guest["authMax"],
                           hostFirstP95=host["firstP95"], hostFirstMax=host["firstMax"],
                           guestFirstP95=guest["firstP95"], guestFirstMax=guest["firstMax"],
                           hostRefusals=host["refusedDescriptions"], guestRefusals=guest["refusedDescriptions"])
            print("RECONNECT", *(f"{key}={value}" for key, value in renewal.items()), flush=True)
            return rows, dict(renewal, hostSha256=digests[a[0]], guestSha256=digests[b[0]])


def write_report(path, rows):
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for major in (8,17,21):
        parser.add_argument(f"--java{major}", type=Path, required=True)
    parser.add_argument("--libraries",type=Path,default=ROOT/".minecraft/libraries")
    parser.add_argument("--releases",type=Path,default=ROOT/"build/releases")
    parser.add_argument("--work", type=Path, default=ROOT/"build/release-pairs",
                        help="Directory for generated audit classes, temporary runs and measurement reports")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--stress",action="store_true",help="Measure Java 8 / 21 window waits only, with simulated availability")
    mode.add_argument("--stress-all",action="store_true",help="Measure all six active directions, four simulated service patterns each")
    args = parser.parse_args()
    builds = {
        "Forge 1.12.2": profile(args,"1.12.2",args.java8,"2.8.0"),
        "Forge 1.20.1": profile(args,"1.20.1",args.java17,"2.10"),
        "NeoForge 1.21.1": profile(args,"1.21.1",args.java21,"2.10.1","NeoForge"),
    }
    work = args.work.resolve()
    classes = work / "classes"
    classes.mkdir(parents=True,exist_ok=True)
    source = ROOT / "src/audit/legacy-loaders/ReleasePairAudit.java"
    fingerprints = {}
    # Stress uses one standard loader/JDK per game version. Each pair measures both directions.
    if args.stress:
        selected = [builds["Forge 1.12.2"], builds["NeoForge 1.21.1"]]
    else:
        selected = builds.values()
    verify_releases(fingerprints, *selected)
    subprocess.run([args.java8/"bin/javac.exe","-encoding","UTF-8","-proc:none","-d",classes,
                    "-cp",os.pathsep.join(map(str,builds["Forge 1.12.2"][2])),source,
                    source.with_name("WorldAccessPairAudit.java")],check=True)
    if args.stress or args.stress_all:
        rows, renewals = [], []
        for left, right in itertools.combinations(selected, 2):
            measurements, renewal = run_pair(classes, work, left, right, samples=256, fingerprints=fingerprints)
            rows.extend(measurements)
            renewals.append(renewal)
        verify_releases(fingerprints, *selected)
        report = work / ("windows-all.csv" if args.stress_all else "windows.csv")
        write_report(report, rows)
        write_report(report.with_name(report.stem + "-reconnect.csv"), renewals)
        print(f"PASS {len(rows)} directional scenarios, {sum(int(r['samples']) for r in rows)} accepted, "
              f"{sum(int(r['refusal']) for r in rows)} refused, {len(renewals) * 32} reconnects. "
              f"Latencies in ms. {report}")
        return
    total = 0
    for a,b in itertools.permutations(builds,2):
        if builds[a][0] == builds[b][0]:
            continue
        run_pair(classes,work,builds[a],builds[b],fingerprints=fingerprints)
        total += 1
        print(f"PASS packaged pair {a} -> {b}",flush=True)
    verify_releases(fingerprints, *selected)
    print(f"PASS {total} release protocol loopbacks (fixture endpoints), item meshes, process identity, permissions, terrain and patches, "
          "sided stock, actor hints, push, hurt, kill callbacks, inventory return, two-way method transport, unique receipts, renewed grants and coordinated save")


if __name__ == "__main__":
    main()
