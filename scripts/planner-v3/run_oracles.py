"""Run the independent Java oracles with the stress runner's layered javac cache."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import contextlib
import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
PACKAGE = "com.moakiee.thunderbolt.core.crafting.planner."
ORACLES = {"execution": "ExecutionOracle", "tag": "TagOracle", "quantity": "QuantityOracle"}


def launch(java, env, cp, suite, flags, arguments):
    jvm = ["-Xmx512m"]
    if suite == "quantity":
        jvm.append("-XX:ActiveProcessorCount=1")
    command = [java, *jvm, *flags, "-cp", cp, PACKAGE + ORACLES[suite], *arguments]
    try:
        return subprocess.run(command, env=env, check=True, stdout=subprocess.PIPE).stdout
    except subprocess.CalledProcessError as error:
        if error.stdout:
            sys.stderr.buffer.write(error.stdout)
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home")
    parser.add_argument("--cache-dir", type=Path, default=ROOT / "build/planner-stress-cache")
    parser.add_argument("--jvm-arg", action="append", default=[])
    parser.add_argument("--output", type=Path, help="new file for oracle output, including quantity TSV data")
    parser.add_argument("suite", nargs="?", choices=["both", *ORACLES], default="both",
                        help="both runs the execution and tag checks in separate JVMs")
    parser.add_argument("arguments", nargs="*")
    args = parser.parse_args()
    if args.suite == "both" and args.arguments:
        parser.error("select one suite to pass oracle arguments")
    if args.output and args.output.exists():
        parser.error("--output must be a new file")
    spec = importlib.util.spec_from_file_location("oracle_awr_adapter", HERE.parent / "awr-benchmark/run.py")
    adapter = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(adapter)
    java, javac, env = adapter.java_environment(args.java_home)
    version = subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT, text=True).strip()
    sources = tuple(HERE / f"{name}.java" for name in ORACLES.values())
    with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(sys.stderr):
        cp = adapter.build_cached_classpath(Path(tmp), args.cache_dir.resolve(), javac, version, env, sources)

    if args.suite == "both":
        with ThreadPoolExecutor(max_workers=2) as pool:
            runs = [pool.submit(launch, java, env, cp, suite, args.jvm_arg, []) for suite in ("execution", "tag")]
            data = b"".join(task.result() for task in runs)
    else:
        data = launch(java, env, cp, args.suite, args.jvm_arg, args.arguments)
    if args.output:
        with args.output.open("xb") as stream:
            stream.write(data)
    else:
        sys.stdout.buffer.write(data)


if __name__ == "__main__":
    main()
