#!/usr/bin/env python3
"""Run a clean local NeoForge data project against a fresh Thunderbolt build, offline."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

from verify import compare, inspect_weave

HERE = Path(__file__).resolve().parent
CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")).resolve()
MODULES = CACHE / "caches/modules-2/files-2.1"
ASSETS = CACHE / "caches/neoformruntime/assets"


def one(directory, pattern):
    files = list(directory.glob(pattern))
    if len(files) != 1:
        raise SystemExit(f"Expected one cached {pattern} in {directory}, found {files}")
    return files[0]


def snapshot(repo, dest):
    for file in ("settings.gradle", "build.gradle", "gradle.properties"):
        shutil.copy2(repo / file, dest)
    shutil.copytree(repo / "src/main", dest / "src/main")
    digest = hashlib.sha256()
    for path in sorted(dest.rglob("*")):
        if path.is_file():
            digest.update(path.relative_to(dest).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkout", type=Path, default=Path.cwd())
    parser.add_argument("--work-dir", type=Path, help="parent of a fresh output directory for each run")
    parser.add_argument("--gradle", type=Path, help="installed Gradle 8.14 executable")
    parser.add_argument("--wide", action="store_true", help="11 joint output ratios, requests up to 32")
    parser.add_argument("--slots", action="store_true", help="200 two-slot CPU orders per route")
    parser.add_argument("--mixed", action="store_true", help="native and extended CPU routing controls")
    parser.add_argument("--shared", action="store_true", help="204 orders with competing tasks per route")
    parser.add_argument("--gates", action="store_true", help="136 fixed-intermediate orders per route")
    args = parser.parse_args()
    repo = args.checkout.resolve()
    base = (args.work_dir or repo / "build/planner-v3-neoforge").resolve()
    base.mkdir(parents=True, exist_ok=True)
    run = Path(tempfile.mkdtemp(prefix="run-", dir=base))
    print("Output", run, flush=True)
    executable = "gradle.bat" if os.name == "nt" else "gradle"
    gradle = args.gradle or one(CACHE / "wrapper/dists/gradle-8.14-bin", f"*/gradle-8.14/bin/{executable}")
    if not (ASSETS / "indexes/17.json").is_file():
        raise SystemExit(f"Missing Minecraft 1.21.1 cached asset index in {ASSETS}")
    jdk = Path(os.environ["JAVA_HOME"]).resolve()
    tb, probe, artifacts = run / "tb", run / "probe", run / "artifacts"
    for directory in (tb, artifacts, run / "tmp", run / "home", probe / "src/main/java/local/tbprobe",
                      probe / "src/main/resources/META-INF", probe / "run/tmp", probe / "run/config",
                      probe / "build/moddev"):
        directory.mkdir(parents=True)

    def build(name, folder, *tasks):
        log = run / (name + ".log")
        print("Gradle", name, flush=True)
        command = [gradle.resolve(), "--offline", "--no-daemon", "--max-workers=1", "--no-configuration-cache",
                   "--console=plain", "-Dorg.gradle.java.installations.auto-download=false",
                   f"-Dorg.gradle.java.home={jdk}", "-Dorg.gradle.jvmargs=-Xmx1200m -XX:ActiveProcessorCount=2",
                   *tasks]
        with log.open("wb") as output:
            result = subprocess.run(command, cwd=folder, stdout=output, stderr=subprocess.STDOUT,
                                    env=dict(os.environ, TMPDIR=str(run / "tmp"), TAG=""))
        if result.returncode:
            raise SystemExit(f"{name} failed, see {log}")
        return log

    source = snapshot(repo, tb)
    build("jar", tb, "jar")
    for path in (one(tb / "build/libs", "thunderbolt-*.jar"),
                 one(MODULES / "curse.maven/applied-energistics-2-223794/7027323", "*/applied-energistics-2-223794-7027323.jar"),
                 one(MODULES / "org.appliedenergistics/guideme/21.1.15", "*/guideme-21.1.15.jar")):
        shutil.copy2(path, artifacts)
    hashes = [f"{source}  build inputs"]
    for jar in sorted(artifacts.glob("*.jar")):
        hashes.append(f"{hashlib.sha256(jar.read_bytes()).hexdigest()}  {jar.name}")
    (run / "inputs.sha256").write_text("\n".join(hashes) + "\n")
    print(*hashes, sep="\n", flush=True)

    for java in ("Probe.java", "ProbeLevel.java", "CpuProbe.java", "SlotOrder.java", "MixedPool.java", "SharedOrder.java"):
        shutil.copy2(HERE / java, probe / "src/main/java/local/tbprobe")
    shutil.copy2(HERE / "neoforge.mods.toml", probe / "src/main/resources/META-INF")
    if args.mixed:
        mixin = probe / "src/main/java/local/tbprobe/mixin"
        mixin.mkdir()
        shutil.copy2(HERE / "ForeignCpuMixin.java", mixin)
        shutil.copy2(HERE / "tbprobe.mixins.json", probe / "src/main/resources")
        with (probe / "src/main/resources/META-INF/neoforge.mods.toml").open("a") as metadata:
            metadata.write('\n[[mixins]]\nconfig = "tbprobe.mixins.json"\n')
    shutil.copy2(HERE / "build.gradle", probe)
    shutil.copy2(tb / "settings.gradle", probe)
    (probe / "run/config/fml.toml").write_text("versionCheck = false\nearlyWindowControl = false\n")
    (probe / "build/moddev/minecraft_assets.properties").write_text(f"asset_index=17\nassets_root={ASSETS.as_posix()}\n")
    userdev = one(MODULES / "net.neoforged/neoforge/21.1.219", "*/neoforge-21.1.219-userdev.jar")
    with zipfile.ZipFile(userdev) as bundle:
        (probe / "neoforge-21.1.219-moddev-config.json").write_bytes(bundle.read("config.json"))

    for version in ("false", "true"):
        build("matrix-" + version, probe, "runProbe", "-PprobeV3=" + version,
              "-PprobeWide=" + str(args.wide).lower(), "-PprobeSlots=" + str(args.slots).lower(),
              "-PprobeMixed=" + str(args.mixed).lower(), "-PprobeShared=" + str(args.shared).lower(),
              "-PprobeGates=" + str(args.gates).lower())
        inspect_weave(probe)
    compare(run, args.wide, args.slots, args.mixed, args.shared, args.gates)


if __name__ == "__main__":
    main()
