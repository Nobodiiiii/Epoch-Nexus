"""Link production Java call sites against verified loader jars without initializing any game or mod."""
from __future__ import annotations
import argparse
import csv
import os
import subprocess
from pathlib import Path
import re
import struct
from zipfile import ZipFile

from audit_jars import VERSION, PACKAGE, class_pool, class_name, members, require, utf

ROOT = Path(__file__).resolve().parent.parent
GL = "org/lwjgl/"
MC = "net/minecraft/"
FML = ("net/minecraftforge/", "cpw/mods/fml/", "net/minecraft/launchwrapper/")


def references(data):
    pool, _ = class_pool(data)
    for entry in pool:
        if entry and entry[0] in (9, 10, 11):
            owner, symbol = struct.unpack(">HH", entry[1])
            name, desc = struct.unpack(">HH", pool[symbol][1])
            yield class_name(pool,owner).decode(), utf(pool,name).decode(), utf(pool,desc).decode()


def declarations(data, mappings):
    pool, at = class_pool(data)
    _, _, parent, count = struct.unpack_from(">4H", data, at)
    at += 8
    ancestors = [parent] if parent else []
    ancestors.extend(struct.unpack_from(f">{count}H", data, at))
    names = [class_name(pool, index).decode() for index in ancestors]
    fields, at = members(data, at+2*count)
    methods, _ = members(data,at)
    signature = re.compile("L([^;]+);")

    def translate(desc):
        return signature.sub(lambda m: "L"+mappings.get(m[1],m[1])+";",desc).replace("org/lwjglx/", GL)

    return [mappings.get(x,x) for x in names], {
        (utf(pool,name).decode(),translate(utf(pool,desc).decode())) for _,name,desc in fields+methods
    }


def contracts(files, prefixes, mappings=None):
    types = {"java/lang/Enum": ([],{("ordinal","()I"), ("name","()Ljava/lang/String;")})}
    for file in files:
        with ZipFile(file) as archive:
            for name in archive.namelist():
                if not name.endswith(".class") or not name.startswith(prefixes):
                    continue
                owner = name[:-6].replace("org/lwjglx/", GL)
                parents, signatures = declarations(archive.read(name),mappings or {})
                if owner in types:
                    # Older Cleanroom attaches the missing lwjglx methods to org.lwjgl at load time.
                    types[owner][1].update(signatures)
                else:
                    types[owner] = parents,signatures
    return types


def defines(types, owner, name, desc):
    parents, symbols = types.get(owner, ((),set()))
    return (name,desc) in symbols or any(defines(types,p,name,desc) for p in parents)


def calls(jar):
    with ZipFile(jar) as archive:
        return {n.removeprefix(PACKAGE): set(references(archive.read(n)))
                for n in archive.namelist() if n.endswith(".class")}


def verify(label, sites, api, prefixes, exclude=()):
    required = {ref for name, symbols in sites.items() if not name.startswith(exclude)
                for ref in symbols if ref[0].startswith(prefixes)}
    unresolved = sorted(r for r in required if not defines(api,*r))
    require(required and not unresolved, f"{label} missing {len(unresolved)} symbols {unresolved[:12]}")
    print(f"PASS {label} ({len(required)} symbols)")


def graphics(label, sites, files, classic=False, lwjglx=False):
    schema = contracts(files, (GL,"org/lwjglx/") if lwjglx else GL)
    if classic:
        exclude = ("gpu/Lwjgl3Worker","gpu/WglWorker","RenderGl.class")
    else:
        exclude = ("gpu/Lwjgl2Worker","ClassicGl")
        for name, result, args in [("GetCurrentContext","J",""),("MakeCurrent","Z","JJ"),
                                   ("CreateContext","J","J"),("DeleteContext","Z","J"),("ShareLists","Z","JJ")]:
            require(any(defines(schema,GL+"opengl/WGL","wgl"+name,f"({out}{args}){result}")
                        for out in ("","Ljava/nio/IntBuffer;")),f"{label} incompatible wgl{name}")
    verify(label, sites, schema, GL, exclude)


def loader_matrix(releases, cache, libraries, home, frozen=False):
    color = calls(releases / f"epoch_nexus-1.12.2-{VERSION}.jar")
    fg = home / "caches/forge_gradle/minecraft_user_repo"
    mapped = fg / "net/minecraftforge/forge/1.12.2-14.23.5.2860/forge-1.12.2-14.23.5.2860-srg.jar"
    game = contracts([mapped], MC)
    forge = contracts([mapped,libraries/"net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar"], FML)
    verify("Forge 2860 game and FML",color,game|forge,(MC,*FML))
    gl2 = "2.9.4-nightly-20150209"
    graphics("Forge 2860 LWJGL 2",color,
             [libraries/"org/lwjgl/lwjgl"/module/gl2/f"{module}-{gl2}.jar" for module in ("lwjgl","lwjgl_util")],True)

    if not frozen:
        return
    old = calls(releases / f"epoch_nexus-1.7.10-{VERSION}.jar")
    tsrg = fg / "de/oceanlabs/mcp/mcp_config/1.12.2-20200226.224830/obf_to_srg.tsrg"
    names = dict(row.split()[:2] for row in tsrg.read_text().splitlines() if not row.startswith("\t"))
    for version,wrapper,window,gl in (
        ("0.4.4","0.18.5","lwjglxx-1.1.17","3.3.6"),
        ("0.6.11","0.19.11","lwjglxx-1.1.22","3.4.1"),
        ("0.7.20","0.22.2","lwjgly-2.8.0","3.4.3"),
    ):
        label = "Cleanroom "+version
        loader = contracts([cache/f"cleanroom-{version}-alpha-universal.jar", cache/f"foundation-{wrapper}.jar"],FML,names)
        verify(label+" FML and LaunchWrapper",color,game|loader,FML)
        suffix = "-unsafe" if gl=="3.4.1" else ""
        graphics(label+" LWJGL "+gl,color,[cache/f"lwjgl-{gl}{suffix}.jar",cache/f"lwjgl-opengl-{gl}.jar",cache/f"{window}.jar"],
                 lwjglx=window.startswith("lwjglxx-"))

    srg = next((home/"caches/minecraft/net/minecraftforge/forge").glob("1.7.10-10.13.4.1614*/unpacked/srgs/notch-srg.srg"))
    names = dict(row.split()[1:3] for row in srg.read_text().splitlines() if row.startswith("CL: "))
    rfg = ROOT/"forge1710/build/rfg"
    classic = contracts([rfg/"srg_merged_minecraft.jar"],MC)
    # The vanilla SRG binary lacks the extra Forge patch methods. Accept only symbols from
    # the patched classes that are absent from the MCP rename table.
    renamed = {}
    for table in ("fields.csv","methods.csv"):
        with (srg.parent.parent/"conf"/table).open(encoding="utf-8") as stream:
            renamed.update((row["searge"], row["name"]) for row in csv.DictReader(stream))
    for owner, (_, added) in contracts([rfg/"recompiled_minecraft-1.7.10.jar"],MC).items():
        if owner in classic:
            current = classic[owner][1]
            vanilla = {(renamed.get(key,key),desc) for key, desc in current}
            current.update(added - vanilla)
    loader = contracts([cache/"forge-1.7.10-10.13.4.1614-1.7.10-universal.jar",
                        cache/"lwjgl3ify-3.1.0-forgePatches.jar"],FML,names)
    verify("Forge 1614 game, FML and RetroFuturaBootstrap",old,classic|loader,(MC,*FML))
    binding = cache/"lwjgl3ify-3.1.0.jar"
    graphics("LWJGL3ify 3.1.0",old,[cache/"lwjgl-3.4.3.jar",cache/"lwjgl-opengl-3.4.3.jar",binding])
    require((PACKAGE + "gpu/AngelicaWorker", "<init>", "()V") in old["LegacyBindings.class"],
            "1.7.10 frame transport must open its own Angelica GL state")
    # The wrapper in org.lwjgl.input can resolve a second mouse queue in the parent loader.
    # Resolve the exact classes used by the game's event pump, without the Cleanroom alias.
    with ZipFile(binding) as archive:
        events = {owner for owner, _, _ in references(archive.read("org/lwjglx/Lwjgl3ifyEventLoop.class"))
                  if owner in ("org/lwjglx/input/Mouse", "org/lwjglx/input/Keyboard")}
        require(len(events) == 2, "Unexpected LWJGL3ify event pump")
        devices = {owner: declarations(archive.read(owner + ".class"), {}) for owner in events}
        # The unprefixed Display has matching signatures but throws UnsupportedOperationException.
        display = "org/lwjglx/opengl/Display"
        display_api = {display: declarations(archive.read(display + ".class"), {})}
    verify("LWJGL3ify game input owners", old, devices, ("org/lwjgl/input/", "org/lwjglx/input/"))
    verify("LWJGL3ify game display owner", old, display_api, ("org/lwjgl/opengl/Display", display))


def renderers(java, cache, home, mods):
    audit = ROOT/"src/audit/legacy-loaders/RenderAnchorAudit.java"
    cp = os.pathsep.join(str(cache/(name+"-9.10.1.jar")) for name in ("asm","asm-tree"))
    game = home/"caches/forge_gradle/minecraft_user_repo/net/minecraftforge/forge/1.12.2-14.23.5.2860/forge-1.12.2-14.23.5.2860-srg.jar"
    inputs = []
    for name in ("*celeritas-forge-mc12.2-*","Nothirium-1.12.2-*","naughthirium-*","RenderLib-1.12.2-*",
                 "*Fugue-*","vintagefix-*","foamfix-*"):
        jars = [jar for jar in mods.glob(name+".jar") if not jar.name.endswith(("-sources.jar","-javadoc.jar","-dev-sources.jar"))]
        require(len(jars) == 1, f"Expected one artifact for {name} in {mods}")
        inputs.extend(jars)
    subprocess.run([java/"bin/java.exe","-cp",cp,audit,game,*inputs],check=True)


def gtnh_jars(cache):
    names = ("angelica-2.2.54","lwjgl3ify-3.1.0","lwjgl3ify-3.1.0-forgePatches","gtnhlib-0.12.16",
             "asm-9.10.1","asm-tree-9.10.1","asm-commons-9.10.1","asm-util-9.10.1","asm-analysis-9.10.1",
             "log4j-api-2.26.0","log4j-core-2.26.0","guava-33.6.0-jre","lwjgl-3.4.3","lwjgl-opengl-3.4.3")
    return [(cache/(name+".jar")).resolve(strict=True) for name in names]


def gtnh_redirects(java, releases, cache):
    audit = ROOT/"src/audit/legacy-loaders"
    cp = os.pathsep.join(map(str, gtnh_jars(cache)))
    subprocess.run([java/"bin/java.exe",f"-Dlog4j2.configurationFile={(audit/'log4j2.xml').as_uri()}",
                    "-cp",cp,audit/"GtnhBindingAudit.java",releases/f"epoch_nexus-1.7.10-{VERSION}.jar"],check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--releases",type=Path,default=ROOT/"build/releases")
    parser.add_argument("--cache",type=Path,default=ROOT/"build/legacy-runtime/files")
    parser.add_argument("--libraries",type=Path,default=ROOT/".minecraft/libraries")
    parser.add_argument("--gradle-home",type=Path,default=ROOT/"build/gradle-home")
    parser.add_argument("--renderer-mods",type=Path,help="Optional directory of separate 1.12.2 renderer fixtures")
    parser.add_argument("--java21",type=Path,help="Run the GTNH OpenGL redirectors with this JDK")
    parser.add_argument("--frozen", action="store_true", help="Explicitly include archived 1.7.10 and Cleanroom audits")
    args = parser.parse_args()
    loader_matrix(args.releases,args.cache,args.libraries,args.gradle_home,args.frozen)
    if args.frozen and args.java21:
        gtnh_redirects(args.java21,args.releases,args.cache)
    if args.renderer_mods:
        require(args.java21, "Renderer fixture scan requires --java21")
        renderers(args.java21,args.cache,args.gradle_home,args.renderer_mods)
